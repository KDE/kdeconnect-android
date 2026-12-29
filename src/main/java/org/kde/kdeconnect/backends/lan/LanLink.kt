/*
 * SPDX-FileCopyrightText: 2014 Albert Vaca Cintora <albertvaka@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.backends.lan

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.DeviceInfo
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.backends.BaseLink
import org.kde.kdeconnect.backends.BaseLinkProvider
import org.kde.kdeconnect.backends.lan.LanLinkProvider.Companion.openServerSocketOnFreePort
import org.kde.kdeconnect.extensions.closeSafe
import org.kde.kdeconnect.helpers.LineTooLongException
import org.kde.kdeconnect.helpers.ThreadHelper
import org.kde.kdeconnect.helpers.TrustedDevices
import org.kde.kdeconnect.helpers.readLineBounded
import org.kde.kdeconnect.helpers.security.SslHelper.convertToSslSocket
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import kotlin.concurrent.Volatile
import kotlin.random.Random

class LanLink(
    context: Context,
    linkProvider: BaseLinkProvider,
    override var deviceInfo: DeviceInfo,
    @Volatile private var socket: SSLSocket,
    connectionNumber: Long
) : BaseLink(context, linkProvider) {

    override val name = "LanLink"

    private val writeLock = Any()
    private val receiveLock = Any()

    /** Connections we don't send packets to anymore, but that the other device might still be using. See [closeWhenUnused] */
    private val oldSockets = mutableListOf<SSLSocket>()

    /** The number of the connection we are using, see [shouldKeepCurrentConnection] */
    @Volatile
    var connectionNumber: Long = connectionNumber
        private set

    override fun disconnect() {
        Log.i(TAG, "Disconnect socket: ${socket.hashCode()}")
        try {
            socket.close()
        } catch (e: IOException) {
            Log.e(TAG, "Disconnect error", e)
        }
        closeOldSockets()
    }

    fun reset(newSocket: SSLSocket, newConnectionNumber: Long, newDeviceInfo: DeviceInfo) {
        deviceInfo = newDeviceInfo
        val oldSocket = socket
        val bothHaveNumber = connectionNumber != 0L && newConnectionNumber != 0L
        socket = newSocket
        connectionNumber = newConnectionNumber
        if (bothHaveNumber) {
            closeWhenUnused(oldSocket) // Its read thread is still running
        } else {
            oldSocket.closeSafe() // This should cancel the readThread
        }
        startListening()
    }

    /** Call this instead of [reset] if [shouldKeepCurrentConnection] returned true for the new connection */
    fun rejectConnection(newSocket: SSLSocket) {
        closeWhenUnused(newSocket)
        startListening(newSocket)
    }

    /**
     * The other device can choose a different connection until it finishes both handshakes, and send packets through it meanwhile.
     * To not lose them, we keep reading from the connection we don't use until the other device closes it. Since it could be
     * waiting for us to do the same, we close it anyway after a while.
     */
    private fun closeWhenUnused(oldSocket: SSLSocket) {
        val excess = synchronized(oldSockets) {
            oldSockets.add(oldSocket)
            if (oldSockets.size > MAX_OLD_SOCKETS) oldSockets.removeAt(0) else null
        }
        excess?.closeSafe()
        Handler(Looper.getMainLooper()).postDelayed({
            ThreadHelper.runOnNewThread { closeOldSocket(oldSocket) } // Closing it uses the network
        }, OLD_SOCKET_TIMEOUT_MILLIS)
    }

    private fun closeOldSocket(oldSocket: SSLSocket) {
        synchronized(oldSockets) { oldSockets.remove(oldSocket) }
        oldSocket.closeSafe()
    }

    private fun closeOldSockets() {
        val sockets = synchronized(oldSockets) { oldSockets.toList().also { oldSockets.clear() } }
        sockets.forEach { it.closeSafe() }
    }

    /** Returns true if the new connection has to be closed instead of replacing our current one */
    fun shouldKeepCurrentConnection(newNumber: Long): Boolean {
        return !socket.isClosed && shouldKeepCurrentConnection(connectionNumber, newNumber)
    }

    fun startListening() = startListening(socket)

    private fun startListening(currentSocket: SSLSocket) {
        // Create a thread to take care of incoming data for the socket
        ThreadHelper.runOnNewThread {
            try {
                val stream = BufferedInputStream(currentSocket.inputStream)
                while (true) {
                    val isTrusted = TrustedDevices.isTrustedDevice(context, deviceId)
                    val maxSize = if (isTrusted) MAX_PACKET_SIZE else MAX_UNPAIRED_PACKET_SIZE
                    val packet: String = try {
                        readLineBounded(stream, maxSize)
                    } catch (e: LineTooLongException) {
                        if (!isTrusted) {
                            throw e
                        }
                        continue
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    if (packet.isEmpty()) {
                        continue
                    }
                    val np = NetworkPacket.unserialize(packet)
                    receivedNetworkPacket(np, currentSocket)
                }
            } catch (e: Exception) {
                Log.i(TAG, "Socket closed: ${currentSocket.hashCode()}. Reason: ${e.message}")
                closeOldSocket(currentSocket)

                // Wait a bit because we might receive a new socket meanwhile
                try { Thread.sleep(300) } catch (_: InterruptedException) { }

                val thereIsaANewSocket = (currentSocket !== socket)
                if (!thereIsaANewSocket) {
                    Log.i(TAG, "Socket closed and there's no new socket, disconnecting device")
                    closeOldSockets()
                    linkProvider.onConnectionLost(this@LanLink)
                }
            }
        }
    }

    @WorkerThread
    override fun sendPacket(
        np: NetworkPacket,
        callback: Device.SendPacketStatusCallback,
        sendPayloadFromSameThread: Boolean
    ): Boolean {
        var payloadTransferStarted = false
        try {
            // Prepare socket for the payload
            val server: ServerSocket? = if (np.hasPayload()) {
                openServerSocketOnFreePort(LanLinkProvider.PAYLOAD_TRANSFER_MIN_PORT).also {
                    np.payloadTransferInfo = buildJsonObject {
                        put("port", JsonPrimitive(it.localPort))
                    }
                }
            } else {
                null
            }

            // Send body of the network packet
            // Lock so packets sent from different threads don't interleave
            synchronized(writeLock) {
                val currentSocket = socket
                try {
                    np.serializeTo(currentSocket.outputStream)
                } catch (e: Exception) {
                    currentSocket.closeSafe() // It's broken. Don't use disconnect(), since we might have a new socket already
                    server?.closeSafe()
                    throw e
                }
            }

            // Send payload
            if (server != null) {
                if (sendPayloadFromSameThread) {
                    payloadTransferStarted = true
                    sendPayload(np, callback, server)
                } else {
                    ThreadHelper.runOnNewThread {
                        try {
                            sendPayload(np, callback, server)
                        } catch (e: IOException) {
                            e.printStackTrace()
                            Log.e(TAG, "Async sendPayload failed for packet of type ${np.type}. The Plugin was NOT notified.")
                        }
                    }
                    payloadTransferStarted = true
                }
            }

            if (!np.isCanceled) {
                callback.onSuccess()
            }
            return true
        } catch (e: Exception) {
            callback.onFailure(e)
            return false
        } finally {
            // Close the payload if we never called sendPayload(). Otherwise it will close it.
            if (!payloadTransferStarted) {
                np.payload?.close()
            }
        }
    }

    @Throws(IOException::class)
    private fun sendPayload(
        np: NetworkPacket,
        callback: Device.SendPacketStatusCallback,
        server: ServerSocket
    ) {
        val payload = np.payload!!
        var payloadSocket: Socket? = null
        try {
            if (np.isCanceled) {
                return
            }

            val inputStream = payload.inputStream
                ?: throw IOException("Payload for packet ${np.type} has no InputStream")

            // Wait a maximum of 10 seconds for the other end to establish a connection with our socket, close it afterwards
            server.soTimeout = 10 * 1000

            payloadSocket = server.accept()
            LanLinkProvider.enableKeepAlive(payloadSocket)

            // Convert to SSL if needed
            payloadSocket = convertToSslSocket(context, payloadSocket, deviceId,
                isDeviceTrusted = true,
                clientMode = false
            )

            // Doesn't need closing since closing payloadSocket also closes its stream
            val outputStream = payloadSocket.outputStream

            Log.i(TAG, "Beginning to send payload for ${np.type})")
            val buffer = ByteArray(PAYLOAD_BUFFER_SIZE)
            val size = np.payloadSize
            var bytesRead = 0
            var progress: Long = 0
            var timeSinceLastUpdate: Long = -1
            while (!np.isCanceled && (inputStream.read(buffer).also { bytesRead = it }) != -1) {
                progress += bytesRead
                outputStream.write(buffer, 0, bytesRead)
                if (size > 0) {
                    if (timeSinceLastUpdate + 500 < SystemClock.elapsedRealtime()) { //Report progress every half a second
                        val percent = ((100 * progress) / size)
                        callback.onPayloadProgressChanged(percent.toInt())
                        timeSinceLastUpdate = SystemClock.elapsedRealtime()
                    }
                }
            }
            outputStream.flush()
            Log.i(TAG, "Finished sending payload ($progress bytes written)")
        } catch (e: SocketTimeoutException) {
            Log.e(TAG, "Socket for payload in packet ${np.type} timed out. The other end didn't fetch the payload.")
            throw e
        } catch (e: CertificateException) {
            // The exception can be due to several causes. "Connection closed by peer" seems to be a common one.
            // If we could distinguish different cases we could react differently for some of them, but I haven't found how.
            Log.e(TAG, "Payload SSLSocket failed", e)
            throw IOException("Payload SSL socket failed", e)
        } catch (e: SSLHandshakeException) {
            Log.e(TAG, "Payload SSLSocket failed", e)
            throw IOException("Payload SSL socket failed", e)
        } finally {
            server.closeSafe()
            payloadSocket?.closeSafe()
            payload.close()
        }
    }

    private fun receivedNetworkPacket(np: NetworkPacket, fromSocket: SSLSocket) {
        if (np.hasPayloadTransferInfo()) {
            var payloadSocket = Socket()
            try {
                val tcpPort = np.payloadTransferInfo.getValue("port").jsonPrimitive.int
                val deviceAddress = fromSocket.remoteSocketAddress as InetSocketAddress
                payloadSocket.connect(InetSocketAddress(deviceAddress.address, tcpPort), 10 * 1000)
                LanLinkProvider.enableKeepAlive(payloadSocket)
                payloadSocket = convertToSslSocket(context, payloadSocket, deviceId,
                    isDeviceTrusted = true,
                    clientMode = true
                )
                np.payload = NetworkPacket.Payload(payloadSocket, np.payloadSize)
            } catch (e: Exception) {
                payloadSocket.closeSafe()
                Log.e(TAG, "Exception connecting to payload remote socket", e)
            }
        }

        // We can be reading from more than one socket, but the receivers expect one packet at a time
        synchronized(receiveLock) {
            packetReceived(np)
        }
    }

    companion object {
        private const val TAG = "LanLink"
        private const val MAX_PACKET_SIZE: Int = 32 * 1024 * 1024
        private const val MAX_UNPAIRED_PACKET_SIZE: Int = 64 * 1024

        // Same as the timeout for the reads during the handshake, after which the other device has either finished it or failed
        @VisibleForTesting
        internal const val OLD_SOCKET_TIMEOUT_MILLIS: Long = 10 * 1000
        private const val MAX_OLD_SOCKETS: Int = 2

        private const val PAYLOAD_BUFFER_SIZE: Int = 256 * 1024

        internal const val MAX_CONNECTION_NUMBER: Long = (1L shl 53) - 1 // Larger integers aren't exact in JSON
        internal const val MAX_CONNECTION_NUMBER_STEP: Long = 1L shl 31

        /** Returns a random number higher than [currentNumber], or 0 if it would be too large */
        internal fun generateConnectionNumber(currentNumber: Long): Long {
            val number = currentNumber + Random.nextLong(1, MAX_CONNECTION_NUMBER_STEP + 1)
            return if (number <= MAX_CONNECTION_NUMBER) number else 0
        }

        /** Returns the number of a connection given the ones sent by each device, or 0 if any of them isn't valid */
        internal fun combineConnectionNumbers(sent: Long, received: Long): Long {
            if (sent <= 0 || received !in 1..MAX_CONNECTION_NUMBER) {
                return 0
            }
            return maxOf(sent, received)
        }

        /**
         * When two devices connect to each other at the same time, each can see a different socket as the newest and close the other.
         * To avoid it, both keep the connection with the highest number. In each connection, both devices send a random number higher
         * than the number of the connection they are using, if any, and the highest of the two is the number of the new connection.
         * This way a connection started later always has a higher number. The desktop and iOS apps must follow the same rules.
         *
         * Connections have no number (0) if the other device doesn't support this. In that case we use the newest.
         */
        @VisibleForTesting
        internal fun shouldKeepCurrentConnection(currentNumber: Long, newNumber: Long): Boolean {
            return newNumber != 0L && currentNumber > newNumber
        }
    }
}
