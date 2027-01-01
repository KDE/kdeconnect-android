/*
 * SPDX-FileCopyrightText: 2026 Albert Vaca Cintora <albertvaka@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.backends.lan

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import android.content.pm.PackageManager
import android.net.Network
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import org.kde.kdeconnect.DeviceInfo
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.backends.BaseLink
import org.kde.kdeconnect.backends.BaseLinkProvider
import org.kde.kdeconnect.extensions.closeSafe
import org.kde.kdeconnect.helpers.DeviceHelper
import org.kde.kdeconnect.helpers.ThreadHelper
import org.kde.kdeconnect.helpers.TrustedDevices
import org.kde.kdeconnect.helpers.TrustedNetworkHelper
import org.kde.kdeconnect.helpers.isPrivateAddress
import org.kde.kdeconnect.helpers.readLineBounded
import org.kde.kdeconnect.helpers.security.SslHelper
import org.kde.kdeconnect.ui.CustomDevicesActivity
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.cert.CertificateException
import java.util.concurrent.ConcurrentHashMap
import javax.net.SocketFactory
import javax.net.ssl.HandshakeCompletedEvent
import javax.net.ssl.SSLSocket

/**
 * This LanLinkProvider creates [LanLink]s to other devices on the same network.
 */
class LanLinkProvider(private val context: Context) : BaseLinkProvider() {

    private val visibleDevices = ConcurrentHashMap<String, LanLink>() // Links by device id

    private val mdnsDiscovery = MdnsDiscovery(context, this)

    private val lastConnectionTimeByDeviceId = ConcurrentHashMap<String, Long>()
    private val lastUdpTimeByIp = ConcurrentHashMap<InetAddress, Long>()
    private val lastTcpTimeByIp = ConcurrentHashMap<InetAddress, Long>()

    private val customDevicePreferences: SharedPreferences =
        context.getSharedPreferences(context.packageName + "_preferences", Context.MODE_PRIVATE)

    @Volatile
    private var customDeviceAddresses = emptyList<InetAddress>()

    private val customDeviceListener = OnSharedPreferenceChangeListener { _, key ->
        if (key == CustomDevicesActivity.KEY_CUSTOM_DEVICE_LIST_PREFERENCE) {
            updateCustomDevicesList()
        }
    }

    fun updateCustomDevicesList() {
        customDeviceAddresses = CustomDevicesActivity.getCustomDeviceList(context).flatMap {
            runCatching {
                InetAddress.getAllByName(it.host).toList()
            }.getOrDefault(emptyList())
        }
    }

    @Volatile
    private var tcpServer: ServerSocket? = null
    @Volatile
    private var udpServer: DatagramSocket? = null

    private val networkChangeScope = CoroutineScope(Dispatchers.IO)
    private var networkChangeJob: Job? = null
    @Volatile
    private var isStopped = true

    fun hasDevice(id: String): Boolean {
        return visibleDevices.containsKey(id)
    }

    override fun onConnectionLost(link: BaseLink) {
        val deviceId = link.deviceId
        // Do not let an old connection remove its replacement.
        if (visibleDevices.remove(deviceId, link)) {
            super.onConnectionLost(link)
        }
    }

    fun unserializeReceivedIdentityPacket(message: String): Pair<NetworkPacket, Boolean>? {
        val identityPacket: NetworkPacket?
        try {
            identityPacket = NetworkPacket.unserialize(message)
        } catch (e: SerializationException) {
            Log.w("KDE/LanLinkProvider", "Invalid identity packet received: ${e.message}")
            return null
        }

        if (!DeviceInfo.isValidIdentityPacket(identityPacket)) {
            Log.w("KDE/LanLinkProvider", "Invalid identity packet received.")
            return null
        }

        val deviceId = identityPacket.getString("deviceId")
        val myId = DeviceHelper.getDeviceId(context)
        if (deviceId == myId) {
            //Ignore my own broadcast
            return null
        }

        val deviceTrusted = TrustedDevices.isTrustedDevice(context, deviceId)
        if (!deviceTrusted && !TrustedNetworkHelper.isTrustedNetwork(context)) {
            Log.i("KDE/LanLinkProvider", "Ignoring identity packet because the device is not trusted and I'm not on a trusted network.")
            return null
        }

        return Pair(identityPacket, deviceTrusted)
    }

    // They received my UDP broadcast and are connecting to me. The first thing they send should be their identity packet.
    @WorkerThread
    @Throws(IOException::class, CertificateException::class)
    @VisibleForTesting
    internal fun tcpPacketReceived(socket: Socket) {
        val address = socket.inetAddress

        if (rateLimit(lastTcpTimeByIp, address)) {
            Log.i("LanLinkProvider", "Discarding second TCP packet from the same ip $address received too quickly" )
            socket.closeSafe()
            return
        }

        if (!isAllowedAddress(address)) {
            Log.i("LanLinkProvider", "Discarding TCP packet from a non-local IP: $address")
            socket.closeSafe()
            return
        }

        val message = try {
            // We don't use a BufferedInputStream on purpose, since BufferedReader reads ahead and would require
            // us to keep a single BufferedInputStream instance and pass it around to make sure we don't lose data.
            // This means we are readying byte by byte directly from the OS, which is slow, but only for the handshake.
            readLineBounded(socket.getInputStream(), MAX_IDENTITY_PACKET_SIZE)
            //Log.e("TcpListener", "Received TCP packet: $message");
        } catch (e: Exception) {
            Log.e("KDE/LanLinkProvider", "Exception while receiving TCP packet", e)
            socket.closeSafe()
            return
        }

        val (identityPacket, deviceTrusted)  = unserializeReceivedIdentityPacket(message) ?: run {
            socket.closeSafe()
            return
        }

        // Always update the time, so we don't connect to them if we also receive their UDP packet from another address
        val deviceId = identityPacket.getString("deviceId")
        val isSameDeviceTooQuickly = rateLimit(lastConnectionTimeByDeviceId, deviceId)

        // We might be connecting to them already because of their UDP packet, and only the tie-break can handle simultaneous connections
        if (!identityPacket.getBoolean("supportsTieBreak", false) && (isRecent(lastUdpTimeByIp, address) || isSameDeviceTooQuickly)) {
            Log.i("LanLinkProvider", "Discarding second connection from the same device $deviceId received too quickly")
            socket.closeSafe()
            return
        }

        Log.i("KDE/LanLinkProvider", "identity packet received from a TCP connection from ${identityPacket.getString("deviceName")}")

        val targetDeviceId = identityPacket.getStringOrNull("targetDeviceId")
        val targetProtocolVersion = identityPacket.getIntOrNull("targetProtocolVersion")
        if (targetDeviceId != null && targetDeviceId != DeviceHelper.getDeviceId(context)) {
            Log.e("KDE/LanLinkProvider", "Received a connection request for a device that isn't me: $targetDeviceId")
            socket.closeSafe()
            return
        }
        if (targetProtocolVersion != null && targetProtocolVersion != DeviceHelper.PROTOCOL_VERSION) {
            Log.e("KDE/LanLinkProvider", "Received a connection request for a protocol version that isn't mine: $targetProtocolVersion")
            socket.closeSafe()
            return
        }

        identityPacketReceived(identityPacket, socket, ConnectionStarted.Locally, deviceTrusted)
    }

    private fun isAllowedAddress(address: InetAddress): Boolean {
        return isPrivateAddress(address) || customDeviceAddresses.contains(address)
    }

    private fun <K : Any> isRecent(lastTimes: ConcurrentHashMap<K, Long>, key: K): Boolean {
        val last = lastTimes[key]
        return last != null && (last + MILLIS_DELAY_BETWEEN_CONNECTIONS_TO_SAME_DEVICE > SystemClock.elapsedRealtime())
    }

    private fun <K : Any> rateLimit(lastTimes: ConcurrentHashMap<K, Long>, key: K): Boolean {
        if (isRecent(lastTimes, key)) {
            return true
        }
        val now = SystemClock.elapsedRealtime()
        lastTimes[key] = now
        if (lastTimes.size > MAX_RATE_LIMIT_ENTRIES) {
            lastTimes.entries.removeIf { it.value + MILLIS_DELAY_BETWEEN_CONNECTIONS_TO_SAME_DEVICE < now }
        }
        return false
    }

    //I've received their broadcast and should connect to their TCP socket and send my identity.
    @WorkerThread
    @VisibleForTesting
    internal fun udpPacketReceived(packet: DatagramPacket) {
        val address = packet.address

        // If they are already connecting to us, we don't need to connect to them
        if (isRecent(lastTcpTimeByIp, address) || rateLimit(lastUdpTimeByIp, address)) {
            Log.i("LanLinkProvider", "Discarding second UDP packet from the same ip $address received too quickly")
            return
        }

        if (!isAllowedAddress(address)) {
            Log.i("LanLinkProvider", "Discarding UDP packet from a non-local IP: $address")
            return
        }

        val message = String(packet.data, 0, packet.length, Charsets.UTF_8)

        val (identityPacket, deviceTrusted) = unserializeReceivedIdentityPacket(message)
            ?: return

        val deviceId = identityPacket.getString("deviceId")
        if (rateLimit(lastConnectionTimeByDeviceId, deviceId)) {
            Log.i("LanLinkProvider", "Discarding second UDP packet from the same device $deviceId received too quickly")
            return
        }

        Log.i("KDE/LanLinkProvider", "Broadcast identity packet received from ${identityPacket.getString("deviceName")}")

        val tcpPort = identityPacket.getInt("tcpPort", MIN_PORT)
        if (tcpPort !in MIN_PORT..MAX_PORT) {
            Log.e("LanLinkProvider", "TCP port outside of kdeconnect's range")
            return
        }

        var socket: Socket? = null
        try {
            socket = SocketFactory.getDefault().createSocket(address, tcpPort)
            configureSocket(socket)

            val myDeviceInfo = DeviceHelper.getDeviceInfo(context)
            val myIdentity = myDeviceInfo.toIdentityPacket()
            myIdentity["targetDeviceId"] = identityPacket.getString("deviceId")
            myIdentity["targetProtocolVersion"] = identityPacket.getString("protocolVersion")
            myIdentity["supportsTieBreak"] = true

            val out = socket.getOutputStream()
            out.write(myIdentity.serialize().toByteArray())
            out.flush()

            identityPacketReceived(identityPacket, socket, ConnectionStarted.Remotely, deviceTrusted)
            socket = null // The SSL socket now owns the underlying socket, or it was rejected and closed.
        } catch (e: Exception) {
            Log.e("LanLinkProvider", "Exception receiving incoming UDP connection", e)
        } finally {
            socket?.closeSafe()
        }
    }

    private fun configureSocket(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 10 * 1000
        } catch (e: SocketException) {
            Log.e("LanLink", "Exception", e)
        }
        enableKeepAlive(socket)
    }

    /**
     * Called when a new 'identity' packet is received. Those are passed here by
     * [.tcpPacketReceived] and [.udpPacketReceived].
     * Should be called on a new thread since it blocks until the handshake is completed.
     *
     * @param identityPacket    identity of a remote device
     * @param socket            a new Socket, which should be used to receive packets from the remote device
     * @param connectionStarted which side started this connection
     * @param deviceTrusted     whether the packet comes from a trusted device
     */
    @WorkerThread
    @Throws(IOException::class, CertificateException::class)
    @VisibleForTesting
    internal fun identityPacketReceived(
        identityPacket: NetworkPacket,
        socket: Socket,
        connectionStarted: ConnectionStarted,
        deviceTrusted: Boolean
    ) {
        val deviceId = identityPacket.getString("deviceId")
        val protocolVersion = identityPacket.getInt("protocolVersion")

        if (deviceTrusted && isProtocolDowngrade(deviceId, protocolVersion)) {
            Log.w("KDE/LanLinkProvider", "Refusing to connect to a device using an older protocol version:$protocolVersion")
            socket.closeSafe()
            return
        }

        if (deviceTrusted && !TrustedDevices.isCertificateStored(context, deviceId)) {
            Log.e("KDE/LanLinkProvider", "Device trusted but no cert stored. This should not happen.")
            socket.closeSafe()
            return
        }

        if (!deviceTrusted && visibleDevices.size >= MAX_UNPAIRED_CONNECTIONS) {
            Log.w("KDE/LanLinkProvider", "Too many devices on the network. Ignoring $deviceId")
            socket.closeSafe()
            return
        }

        Log.i("KDE/LanLinkProvider", "Starting SSL handshake with $deviceId trusted:$deviceTrusted")

        // If I'm the TCP server I will be the SSL client and vice-versa.
        val clientMode = (connectionStarted == ConnectionStarted.Locally)
        val sslSocket = SslHelper.convertToSslSocket(context, socket, deviceId, deviceTrusted, clientMode)
        sslSocket.addHandshakeCompletedListener { event: HandshakeCompletedEvent ->
            // Start a new thread because some Android versions don't allow calling sslSocket.getOutputStream() from the callback
            ThreadHelper.runOnNewThread {
                val mode = if (clientMode) "client" else "server"
                try {
                    val secureIdentityPacket: NetworkPacket?
                    var connectionNumber = 0L
                    if (protocolVersion >= 8) {
                        val myDeviceInfo = DeviceHelper.getDeviceInfo(context)
                        val myIdentity = myDeviceInfo.toIdentityPacket()
                        val sentNumber = LanLink.generateConnectionNumber(visibleDevices[deviceId]?.connectionNumber ?: 0)
                        if (sentNumber != 0L) {
                            myIdentity["connectionNumber"] = sentNumber
                        }

                        val writer = sslSocket.getOutputStream()
                        writer.write(myIdentity.serialize().toByteArray(Charsets.UTF_8))
                        writer.flush()
                        val line = readLineBounded(sslSocket.getInputStream(), MAX_IDENTITY_PACKET_SIZE)
                        // Do not trust the identity packet we received unencrypted
                        secureIdentityPacket = NetworkPacket.unserialize(line)
                        if (!DeviceInfo.isValidIdentityPacket(secureIdentityPacket)) {
                            Log.e("KDE/LanLinkProvider", "Identity packet isn't valid")
                            sslSocket.closeSafe()
                            return@runOnNewThread
                        }
                        val newProtocolVersion = secureIdentityPacket.getInt("protocolVersion")
                        if (newProtocolVersion != protocolVersion) {
                            Log.e("KDE/LanLinkProvider", "Protocol version changed half-way through the handshake: $protocolVersion -> $newProtocolVersion")
                            sslSocket.closeSafe()
                            return@runOnNewThread
                        }
                        val newDeviceId = secureIdentityPacket.getString("deviceId")
                        if (newDeviceId != deviceId) {
                            Log.e("KDE/LanLinkProvider", "Device ID changed half-way through the handshake: $deviceId -> $newDeviceId")
                            sslSocket.closeSafe()
                            return@runOnNewThread
                        }
                        connectionNumber = LanLink.combineConnectionNumbers(sentNumber, secureIdentityPacket.getLong("connectionNumber", 0))
                    } else {
                        secureIdentityPacket = identityPacket
                    }
                    val certificate = event.peerCertificates[0]
                    val deviceInfo = DeviceInfo.fromIdentityPacketAndCert(secureIdentityPacket, certificate)
                    Log.i("KDE/LanLinkProvider", "Handshake as $mode successful with ${deviceInfo.name} secured with ${event.cipherSuite}")
                    addOrUpdateLink(sslSocket, connectionNumber, deviceInfo)
                } catch (e: SerializationException) {
                    Log.e("KDE/LanLinkProvider", "Remote device doesn't correctly implement protocol version 8", e)
                    sslSocket.closeSafe()
                } catch (e: IOException) {
                    Log.e("KDE/LanLinkProvider", "Handshake as $mode failed with $deviceId", e)
                    sslSocket.closeSafe()
                }
            }
        }

        //Handshake is blocking, so do it on another thread and free this thread to keep receiving new connection
        Log.d("LanLinkProvider", "Starting handshake")
        sslSocket.startHandshake()
        Log.d("LanLinkProvider", "Handshake done")
    }

    private fun isProtocolDowngrade(deviceId: String, protocolVersion: Int): Boolean {
        val lastKnownProtocolVersion = DeviceInfo.loadProtocolVersionFromSettings(context, deviceId)
        return lastKnownProtocolVersion > protocolVersion
    }

    /**
     * Add or update a link in the [.visibleDevices] map.
     *
     * @param socket           a new Socket, which should be used to send and receive packets from the remote device
     * @param connectionNumber the number of that connection, see [LanLink.shouldKeepCurrentConnection]
     * @param deviceInfo       remote device info
     * @throws IOException if an exception is thrown by [LanLink.reset]
     */
    @VisibleForTesting
    @WorkerThread
    @Synchronized
    internal fun addOrUpdateLink(socket: SSLSocket, connectionNumber: Long, deviceInfo: DeviceInfo) {
        var linkCreated = false
        val link = visibleDevices.computeIfAbsent(deviceInfo.id) {
            linkCreated = true
            LanLink(context, this, deviceInfo, socket, connectionNumber)
        }

        if (linkCreated) {
            Log.d("KDE/LanLinkProvider", "Creating a new link for device ${deviceInfo.id}")
            try {
                onConnectionReceived(link)
            } catch (e: CertificateException) {
                Log.e("LanLinkProvider", "Link rejected, closing it", e)
                visibleDevices.remove(deviceInfo.id, link) // Forget about the link, since it wasn't added to the device
                socket.closeSafe()
                return
            }
            link.startListening()
        } else {
            if (link.deviceInfo.certificate != deviceInfo.certificate) {
                Log.e("LanLinkProvider", "LanLink was asked to replace a socket but the certificate doesn't match, aborting")
                socket.closeSafe()
                return
            }
            if (link.shouldKeepCurrentConnection(connectionNumber)) {
                Log.i("KDE/LanLinkProvider", "Both devices connected at the same time, keeping the current connection to ${deviceInfo.id}")
                socket.closeSafe()
                return
            }
            Log.d("KDE/LanLinkProvider", "Reusing same link for device ${deviceInfo.id}")
            link.reset(socket, connectionNumber, deviceInfo)
            onDeviceInfoUpdated(deviceInfo)
        }
    }

    @Synchronized
    private fun setupUdpListener() {
        if (udpServer != null) {
            return
        }
        var newUdpServer: DatagramSocket? = null
        try {
            newUdpServer = DatagramSocket(null)
            newUdpServer.reuseAddress = true
            newUdpServer.broadcast = true
            newUdpServer.bind(InetSocketAddress(UDP_PORT))
            udpServer = newUdpServer
        } catch (e: SocketException) {
            // We ignore this exception and continue without being able to receive broadcasts instead of crashing the app.
            Log.e("LanLinkProvider", "Error binding udp server. We can send udp broadcasts but not receive them", e)
            newUdpServer?.closeSafe()
            return
        }
        ThreadHelper.runOnNewThread {
            Log.i("UdpListener", "Starting UDP listener")
            while (!isStopped) {
                try {
                    val packet = DatagramPacket(ByteArray(MAX_UDP_PACKET_SIZE), MAX_UDP_PACKET_SIZE)
                    newUdpServer.receive(packet)
                    ThreadHelper.runOnNewThread {
                        try {
                            udpPacketReceived(packet)
                        } catch (e: Exception) {
                            Log.e(
                                "LanLinkProvider",
                                "Unhandled exception receiving incoming UDP connection",
                                e
                            )
                        }
                    }
                } catch (e: IOException) {
                    Log.e("LanLinkProvider", "UdpReceive exception", e)
                }
            }
            Log.w("UdpListener", "Stopping UDP listener")
        }
    }

    @Synchronized
    private fun setupTcpListener() {
        if (tcpServer != null) {
            return
        }
        val newTcpServer: ServerSocket
        try {
            newTcpServer = openServerSocketOnFreePort(MIN_PORT)
            tcpServer = newTcpServer
        } catch (e: IOException) {
            Log.e("LanLinkProvider", "Error opening tcp server", e)
            return
        }
        ThreadHelper.runOnNewThread {
            while (!isStopped) {
                try {
                    val socket = newTcpServer.accept()
                    configureSocket(socket)
                    ThreadHelper.runOnNewThread {
                        try {
                            tcpPacketReceived(socket)
                        } catch (e: Exception) {
                            socket.closeSafe()
                            Log.e("LanLinkProvider", "Exception receiving incoming TCP connection", e)
                        }
                    }
                } catch (e: Exception) {
                    Log.e("LanLinkProvider", "TcpReceive exception", e)
                }
            }
            Log.w("TcpListener", "Stopping TCP listener")
        }
    }

    private fun broadcastUdpIdentityPacket(network: Network?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
            Log.w("LanLinkProvider", "Will not UDP broadcast, missing ACCESS_LOCAL_NETWORK permission")
            return
        }
        ThreadHelper.runOnNewThread {
            val ipList = ArrayList<InetAddress>()
            if (TrustedNetworkHelper.isTrustedNetwork(context)) {
                ipList.add(InetAddress.getByName("255.255.255.255")) // Default: broadcast.
            } else {
                Log.i("LanLinkProvider", "Current network isn't trusted, not broadcasting")
            }
            updateCustomDevicesList()
            ipList.addAll(customDeviceAddresses)
            if (ipList.isNotEmpty()) {
                sendUdpIdentityPacket(ipList, network)
            }
        }
    }

    @WorkerThread
    fun sendUdpIdentityPacket(ipList: List<InetAddress>, network: Network?) {
        val tcpServer = tcpServer
        if (tcpServer?.isBound != true) {
            Log.i("LanLinkProvider", "Won't broadcast UDP packet if TCP socket is not ready yet")
            return
        }

        // TODO: In protocol version 8 this packet doesn't need to contain identity info
        //       since it will be exchanged after the socket is encrypted.
        val myDeviceInfo = DeviceHelper.getDeviceInfo(context)
        val identity = myDeviceInfo.toIdentityPacket()
        identity["tcpPort"] = tcpServer.localPort

        val bytes: ByteArray
        try {
            bytes = identity.serialize().toByteArray(Charsets.UTF_8)
        } catch (e: SerializationException) {
            Log.e("KDE/LanLinkProvider", "Failed to serialize identity packet", e)
            return
        }

        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            if (network != null) {
                try {
                    network.bindSocket(socket)
                } catch (e: IOException) {
                    Log.w("LanLinkProvider", "Couldn't bind socket to the network")
                    e.printStackTrace()
                }
            }
            socket.reuseAddress = true
            socket.broadcast = true
        } catch (e: SocketException) {
            Log.e("KDE/LanLinkProvider", "Failed to create DatagramSocket", e)
            socket?.closeSafe()
            return
        }

        for (ip in ipList) {
            try {
                socket.send(DatagramPacket(bytes, bytes.size, ip, MIN_PORT))
                //Log.i("KDE/LanLinkProvider","Udp identity packet sent to address "+client);
            } catch (e: IOException) {
                Log.e("KDE/LanLinkProvider", "Sending udp identity packet failed. Invalid address? ($ip)", e)
            }
        }

        socket.closeSafe()
    }

    override fun onStart() {
        //Log.i("KDE/LanLinkProvider", "onStart");
        isStopped = false

        updateCustomDevicesList()
        customDevicePreferences.registerOnSharedPreferenceChangeListener(customDeviceListener)

        setupUdpListener()
        setupTcpListener()

        synchronized(mdnsDiscovery) {
            mdnsDiscovery.startDiscovering()
            if (TrustedNetworkHelper.isTrustedNetwork(context)) {
                mdnsDiscovery.startAnnouncing()
            }
        }

        broadcastUdpIdentityPacket(null)
    }

    @Synchronized
    override fun onNetworkChange(network: Network?) {
        // Stop announcing right away, or we could announce ourselves on an untrusted network
        if (!TrustedNetworkHelper.isTrustedNetwork(context)) {
            synchronized(mdnsDiscovery) {
                mdnsDiscovery.stopAnnouncing() // noop if already stopped
            }
        }
        if (network != null) {
            handleNetworkChange(network)
        } else {
            // Debounce refreshes without a target network
            networkChangeJob?.cancel()
            networkChangeJob = networkChangeScope.launch {
                delay(timeMillis = NETWORK_CHANGE_DEBOUNCE_MS)
                handleNetworkChange(null)
            }
        }
    }

    private fun handleNetworkChange(network: Network?) {
        if (isStopped) return
        setupUdpListener()
        setupTcpListener()

        broadcastUdpIdentityPacket(network)
        synchronized(mdnsDiscovery) {
            if (TrustedNetworkHelper.isTrustedNetwork(context)) {
                mdnsDiscovery.startAnnouncing() // noop if already announcing
            } else {
                mdnsDiscovery.stopAnnouncing() // noop if already stopped
            }
            mdnsDiscovery.stopDiscovering()
            mdnsDiscovery.startDiscovering()
        }
    }

    override fun onStop() {
        //Log.i("KDE/LanLinkProvider", "onStop");
        isStopped = true
        customDevicePreferences.unregisterOnSharedPreferenceChangeListener(customDeviceListener)
        synchronized(mdnsDiscovery) {
            mdnsDiscovery.stopAnnouncing()
            mdnsDiscovery.stopDiscovering()
        }
        tcpServer?.closeSafe()
        udpServer?.closeSafe()
        tcpServer = null
        udpServer = null
    }

    override val name: String = "LanLinkProvider"

    override val priority: Int = 20

    val tcpPort: Int?
        get() = tcpServer?.localPort

    @VisibleForTesting
    internal enum class ConnectionStarted {
        Locally, Remotely
    }

    companion object {
        private const val UDP_PORT: Int = 1716
        private const val MIN_PORT: Int = 1716
        private const val MAX_PORT: Int = 1764
        const val PAYLOAD_TRANSFER_MIN_PORT: Int = 1739

        private const val MAX_IDENTITY_PACKET_SIZE: Int = 1024 * 512
        private const val MAX_UDP_PACKET_SIZE: Int = 1024 * 512

        const val MILLIS_DELAY_BETWEEN_CONNECTIONS_TO_SAME_DEVICE: Long = 1000L

        private const val MAX_RATE_LIMIT_ENTRIES: Int = 255
        private const val MAX_UNPAIRED_CONNECTIONS: Int = 42
        private const val NETWORK_CHANGE_DEBOUNCE_MS: Long = 200

        // Linux values, not all of them are exposed in OsConstants
        private const val TCP_KEEPIDLE = 4
        private const val TCP_KEEPINTVL = 5
        private const val TCP_KEEPCNT = 6
        private const val TCP_USER_TIMEOUT = 18

        /**
         * Detect dead connections in ~60s instead of the system default (~2h for
         * idle sockets, ~15 min for sockets with unacknowledged data), eg: when
         * the other device disappears because it was suspended or left the network.
         * Must be called on a connected socket.
         */
        fun enableKeepAlive(socket: Socket) {
            try {
                socket.keepAlive = true
                // Before Android 10, fromSocket() wraps the socket's own FileDescriptor
                // instead of dup'ing it: close() and the finalizer close the socket, and
                // detachFd() sets the socket's fd to -1. There's no safe way to use it.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    return
                }
                ParcelFileDescriptor.fromSocket(socket).use { pfd ->
                    val fd = pfd.fileDescriptor
                    Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPIDLE, 30) // seconds before first keepalive probe
                    Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPINTVL, 10) // seconds between probes
                    Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_KEEPCNT, 3) // failed probes before connection is dropped
                    // Abort if sent data is unacknowledged for 60s (matches idle + intvl * cnt)
                    Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_USER_TIMEOUT, 60 * 1000)
                }
            } catch (e: Exception) {
                Log.e("KDE/LanLink", "Failed to configure keepalive", e)
            }
        }

        @Throws(IOException::class)
        fun openServerSocketOnFreePort(minPort: Int): ServerSocket {
            var tcpPort = minPort
            while (true) {
                try {
                    val candidateServer = ServerSocket(tcpPort)
                    Log.i("KDE/LanLink", "Using port $tcpPort")
                    return candidateServer
                } catch (e: IOException) {
                    tcpPort++
                    if (tcpPort > MAX_PORT) {
                        Log.e("KDE/LanLink", "No ports available")
                        throw e //Propagate exception
                    }
                }
            }
        }
    }
}
