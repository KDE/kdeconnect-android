/*
 * SPDX-FileCopyrightText: 2016 Saikrishna Arcot <saiarcot895@gmail.com>
 * SPDX-FileCopyrightText: 2024 Rob Emery <git@mintsoft.net>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.backends.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Network
import android.os.Parcelable
import android.util.Base64
import android.util.Log
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.DeviceInfo
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.backends.BaseLinkProvider
import org.kde.kdeconnect.extensions.closeSafe
import org.kde.kdeconnect.extensions.getParcelableArrayExtraCompat
import org.kde.kdeconnect.extensions.getParcelableExtraCompat
import org.kde.kdeconnect.helpers.DeviceHelper
import org.kde.kdeconnect.helpers.ThreadHelper
import org.kde.kdeconnect.helpers.TrustedDevices
import org.kde.kdeconnect.helpers.readLineBounded
import org.kde.kdeconnect.helpers.security.SslHelper
import org.kde.kdeconnect.ui.SettingsFragment
import java.io.Closeable
import java.io.IOException
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import kotlin.text.Charsets.UTF_8

class BluetoothLinkProvider(private val context: Context) : BaseLinkProvider() {
    private val visibleDevices: MutableMap<String, BluetoothLink> = HashMap()
    private val sockets: MutableMap<BluetoothDevice?, BluetoothSocket> = HashMap()
    private val bluetoothAdapter: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()
    private var serverRunnable: ServerRunnable? = null
    private var clientRunnable: ClientRunnable? = null

    @Throws(CertificateException::class)
    private fun addLink(link: BluetoothLink) {
        val deviceId = link.deviceId
        Log.i("BluetoothLinkProvider", "addLink to $deviceId")
        val oldLink: BluetoothLink?
        synchronized(visibleDevices) {
            oldLink = visibleDevices[deviceId]
            if (oldLink == link) {
                Log.e("BluetoothLinkProvider", "oldLink == link. This should not happen!")
                return
            }
            if (oldLink != null && oldLink.deviceInfo.certificate != link.deviceInfo.certificate) {
                throw CertificateException("The certificate of the new link doesn't match the one of the existing link to $deviceId")
            }
            visibleDevices.put(deviceId, link)
        }
        try {
            onConnectionReceived(link)
        } catch (e: CertificateException) {
            // Forget about the link, since it wasn't added to the device. The caller will close the connection
            synchronized(visibleDevices) { visibleDevices.remove(deviceId, link) }
            throw e
        }
        link.startListening()
        if (oldLink != null) {
            Log.i("BluetoothLinkProvider", "Removing old connection to same device")
            oldLink.disconnect()
        }
    }

    init {
        if (bluetoothAdapter == null) {
            Log.e("BluetoothLinkProvider", "No bluetooth adapter found.")
        }
    }

    @Synchronized
    override fun onStart() {
        if (clientRunnable != null || serverRunnable != null) {
            return // Already started
        }

        val preferences = PreferenceManager.getDefaultSharedPreferences(context)
        if (!preferences.getBoolean(SettingsFragment.KEY_BLUETOOTH_ENABLED, false)) {
            return
        }
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            return
        }
        Log.i("BluetoothLinkProvider", "onStart called")

        // This handles the case when I'm the existing device in the network and receive a hello package
        clientRunnable = ClientRunnable()
        ThreadHelper.runOnNewThread(clientRunnable!!)

        // I'm on a new network, let's be polite and introduce myself
        serverRunnable = ServerRunnable()
        ThreadHelper.runOnNewThread(serverRunnable!!)
    }

    @Synchronized
    override fun onNetworkChange(network: Network?) {
        Log.i("BluetoothLinkProvider", "onNetworkChange called")
        onStop()
        onStart()
    }

    @Synchronized
    override fun onStop() {
        if (clientRunnable == null && serverRunnable == null) {
            return
        }
        Log.i("BluetoothLinkProvider", "onStop called")
        clientRunnable?.stopProcessing()
        serverRunnable?.stopProcessing()
        clientRunnable = null
        serverRunnable = null
    }

    override val name: String = "BluetoothLinkProvider"

    override val priority: Int = 10

    fun disconnectedLink(link: BluetoothLink, remoteAddress: BluetoothDevice?) {
        Log.i("BluetoothLinkProvider", "disconnectedLink called")
        synchronized(sockets) { sockets.remove(remoteAddress) }
        synchronized(visibleDevices) { visibleDevices.remove(link.deviceId, link) } // Do not let an old link remove its replacement
        onConnectionLost(link)
    }

    private fun isCertificateValid(deviceInfo: DeviceInfo): Boolean {
        val certDeviceId = SslHelper.getCommonNameFromCertificate(deviceInfo.certificate as X509Certificate)
        if (certDeviceId != deviceInfo.id) {
            Log.w("BluetoothLinkProvider", "DeviceID in cert doesn't match deviceID in identity packet: ${deviceInfo.id} vs $certDeviceId")
            return false
        }
        if (TrustedDevices.isTrustedDevice(context, deviceInfo.id)
            && deviceInfo.certificate != TrustedDevices.getDeviceCertificate(context, deviceInfo.id)) {
            Log.w("BluetoothLinkProvider", "Certificate doesn't match the one stored for trusted device ${deviceInfo.id}")
            return false
        }
        return true
    }

    private fun rejectConnection(device: BluetoothDevice?, socket: BluetoothSocket, connection: Closeable) {
        connection.closeSafe()
        // Only remove the entry if it's still ours, so we don't drop the socket of an existing link
        synchronized(sockets) { sockets.remove(device, socket) }
    }

    private inner class ServerRunnable : Runnable {
        @Volatile
        private var continueProcessing = true
        private var serverSocket: BluetoothServerSocket? = null

        // Synchronized with the socket being stored in run()
        @Synchronized
        fun stopProcessing() {
            continueProcessing = false
            serverSocket?.closeSafe()
        }

        override fun run() {
            val socket = try {
                bluetoothAdapter!!.listenUsingRfcommWithServiceRecord("KDE Connect", SERVICE_UUID)
            } catch (e: IOException) {
                Log.e("KDEConnect", "Exception", e)
                return
            } catch (e: SecurityException) {
                Log.e("KDEConnect", "Security Exception for CONNECT", e)

                PreferenceManager.getDefaultSharedPreferences(context).edit {
                    putBoolean(SettingsFragment.KEY_BLUETOOTH_ENABLED, false)
                }

                return
            }
            synchronized(this) {
                if (!continueProcessing) {
                    socket.closeSafe()
                    return
                }
                serverSocket = socket
            }
            try {
                while (continueProcessing) {
                    val clientSocket = socket.accept()
                    try {
                        connect(clientSocket)
                    } catch (e: Exception) {
                        // connect() already logged and cleaned up, keep accepting other peers.
                    }
                }
            } catch (e: Exception) {
                Log.d("BTLinkProvider/Server", "Bluetooth Server error", e)
            } finally {
                socket.closeSafe()
            }
        }

        @Throws(Exception::class)
        private fun connect(socket: BluetoothSocket) {
            synchronized(sockets) {
                if (sockets.containsKey(socket.remoteDevice)) {
                    Log.i("BTLinkProvider/Server", "Received duplicate connection from ${socket.remoteDevice.address}")
                    socket.closeSafe()
                    return
                } else {
                    sockets.put(socket.remoteDevice, socket)
                }
            }
            Log.i("BTLinkProvider/Server", "Received connection from ${socket.remoteDevice.address}")

            //Delay to let bluetooth initialize stuff correctly
            try {
                Thread.sleep(500)
            } catch (e: Exception) {
                rejectConnection(socket.remoteDevice, socket, socket)
                throw e
            }
            var connection: ConnectionMultiplexer? = null
            try {
                connection = ConnectionMultiplexer(socket)
                val outputStream = connection.defaultOutputStream
                val inputStream = connection.defaultInputStream

                val myDeviceInfo = DeviceHelper.getDeviceInfo(context)
                val np = myDeviceInfo.toIdentityPacket()
                val myCertificate = Base64.encodeToString(SslHelper.certificate.encoded, 0)
                val pemEncodedCertificate = "-----BEGIN CERTIFICATE-----\n$myCertificate\n-----END CERTIFICATE-----\n"

                np["certificate"] = pemEncodedCertificate

                val message = np.serialize().toByteArray(UTF_8)
                outputStream.write(message)
                outputStream.flush()
                Log.i("BTLinkProvider/Server", "Sent identity packet")

                // Listen for the response
                val response = readLineBounded(inputStream, MAX_IDENTITY_PACKET_SIZE)
                val identityPacket = NetworkPacket.unserialize(response)
                if (!DeviceInfo.isValidIdentityPacket(identityPacket)) {
                    Log.w("BTLinkProvider/Server", "Invalid identity packet received.")
                    rejectConnection(socket.remoteDevice, socket, connection)
                    return
                }
                Log.i("BTLinkProvider/Server", "Received identity packet")
                val pemEncodedCertificateString = identityPacket.getString("certificate")
                val base64CertificateString = pemEncodedCertificateString
                        .replace("-----BEGIN CERTIFICATE-----\n", "")
                        .replace("-----END CERTIFICATE-----\n", "")
                val pemEncodedCertificateBytes = Base64.decode(base64CertificateString, 0)
                val certificate = SslHelper.parseCertificate(pemEncodedCertificateBytes)
                val deviceInfo = DeviceInfo.fromIdentityPacketAndCert(identityPacket, certificate)
                if (!isCertificateValid(deviceInfo)) {
                    rejectConnection(socket.remoteDevice, socket, connection)
                    return
                }
                Log.i("BTLinkProvider/Server", "About to create link")
                val link = BluetoothLink(context, connection,
                        inputStream, outputStream, socket.remoteDevice,
                        deviceInfo, this@BluetoothLinkProvider)
                Log.i("BTLinkProvider/Server", "About to addLink")
                addLink(link)
                Log.i("BTLinkProvider/Server", "Link Added")
            } catch (e: Exception) {
                Log.i("BTLinkProvider/Server", "Exception thrown, removing socket", e)
                rejectConnection(socket.remoteDevice, socket, connection ?: socket)
                throw e
            }
        }
    }

    object ClientRunnableSingleton {
        val connectionThreads: MutableMap<BluetoothDevice?, Thread> = HashMap()
    }

    private inner class ClientRunnable : BroadcastReceiver(), Runnable {
        private var continueProcessing = true
        fun stopProcessing() {
            continueProcessing = false
        }

        override fun run() {
            try {
                Log.i("ClientRunnable", "run called")
                val filter = IntentFilter(BluetoothDevice.ACTION_UUID)
                context.registerReceiver(this, filter)
                Log.i("ClientRunnable", "receiver registered")
                if (continueProcessing) {
                    Log.i("ClientRunnable", "before connectToDevices")
                    discoverDeviceServices()
                    Log.i("ClientRunnable", "after connectToDevices")
                    try {
                        Thread.sleep(15000)
                    } catch (_: InterruptedException) {
                    }
                }
                Log.i("ClientRunnable", "unregisteringReceiver")
                context.unregisterReceiver(this)
            } catch (se: SecurityException) {
                Log.w("BluetoothLinkProvider", se)
            } catch (ia: IllegalArgumentException) {
                Log.w("BluetoothLinkProvider", ia) // Happens sometimes in unregisterReceiver
            }
        }

        /**
         * Tell Android to use ServiceDiscoveryProtocol to update the
         * list of available UUIDs associated with Bluetooth devices
         * that are bluetooth-paired-but-not-yet-kde-paired
         */
        @SuppressLint("MissingPermission")
        private fun discoverDeviceServices() {
            Log.i("ClientRunnable", "connectToDevices called")
            val pairedDevices = bluetoothAdapter!!.bondedDevices
            if (pairedDevices == null) {
                Log.i("BluetoothLinkProvider", "Paired Devices is NULL")
                return
            }
            Log.i("BluetoothLinkProvider", "Bluetooth adapter paired devices: ${pairedDevices.size}")

            // Loop through Bluetooth paired devices
            for (device in pairedDevices) {
                // If a socket exists for this, then it has been paired in KDE
                if (sockets.containsKey(device)) {
                    continue
                }
                if (!canRunKdeConnect(device)) {
                    Log.i("ClientRunnable", "Skipping device that can't run KDE Connect: $device")
                    continue
                }
                Log.i("ClientRunnable", "Calling fetchUuidsWithSdp for device: $device")
                device.fetchUuidsWithSdp()
                val deviceUuids = device.uuids
                if (deviceUuids != null) {
                    for (thisUuid in deviceUuids) {
                        Log.i("ClientRunnable", "device $device uuid: $thisUuid")
                    }
                }
            }
        }

        /**
         * SDP has to page the remote device, so every bonded device that is out of range
         * keeps the radio busy until the page timeout (~5 s). Skip devices that can't run
         * KDE Connect: LE-only devices (no RFCOMM) and car kits, headsets, speakers, mice,
         * watches, etc.
         */
        @SuppressLint("MissingPermission")
        private fun canRunKdeConnect(device: BluetoothDevice): Boolean {
            if (device.type == BluetoothDevice.DEVICE_TYPE_LE) {
                return false
            }
            return when (device.bluetoothClass?.majorDeviceClass) {
                BluetoothClass.Device.Major.AUDIO_VIDEO,
                BluetoothClass.Device.Major.PERIPHERAL,
                BluetoothClass.Device.Major.IMAGING,
                BluetoothClass.Device.Major.WEARABLE,
                BluetoothClass.Device.Major.TOY,
                BluetoothClass.Device.Major.HEALTH -> false
                else -> true
            }
        }

        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action
            if (BluetoothDevice.ACTION_UUID == action) {
                Log.i("BluetoothLinkProvider", "Action matches")
                val device = intent.getParcelableExtraCompat<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                val activeUuids = intent.getParcelableArrayExtraCompat<Parcelable>(BluetoothDevice.EXTRA_UUID)
                if (sockets.containsKey(device)) {
                    Log.i("BluetoothLinkProvider", "sockets contains device")
                    return
                }
                if (activeUuids == null) {
                    Log.i("BluetoothLinkProvider", "activeUuids is null")
                    return
                }
                for (uuid in activeUuids) {
                    if (uuid.toString() == SERVICE_UUID.toString() || uuid.toString() == BYTE_REVERSED_SERVICE_UUID.toString()) {
                        Log.i("BluetoothLinkProvider", """calling connectToDevice for device: ${device?.address}""")
                        connectToDevice(device)
                        return
                    }
                }
            }
        }

        private fun connectToDevice(device: BluetoothDevice?) {
            synchronized(ClientRunnableSingleton.connectionThreads) {
                if (!ClientRunnableSingleton.connectionThreads.containsKey(device) || !ClientRunnableSingleton.connectionThreads[device]!!.isAlive) {
                    val connectionThread = Thread(ClientConnect(device))
                    connectionThread.start()
                    ClientRunnableSingleton.connectionThreads[device] = connectionThread
                }
            }
        }
    }

    private inner class ClientConnect(private val device: BluetoothDevice?) : Runnable {
        override fun run() {
            connectToDevice()
        }

        private fun connectToDevice() {
            if (synchronized(sockets) { sockets.containsKey(device) }) {
                Log.i("BTLinkProvider/Client", "Already connected to ${device?.address}")
                return
            }
            var socket: BluetoothSocket? = null
            try {
                Log.i("BTLinkProvider/Client", "Cancelling Discovery")
                bluetoothAdapter!!.cancelDiscovery()
                Log.i("BTLinkProvider/Client", "Creating RFCommSocket to Service Record")
                socket = device!!.createRfcommSocketToServiceRecord(SERVICE_UUID)
                Log.i("BTLinkProvider/Client", "Connecting to ServiceRecord Socket")
                socket.connect()
            } catch (e: IOException) {
                Log.e("BTLinkProvider/Client", "Could not connect to KDE Connect service on ${device?.address}", e)
                socket?.closeSafe()
                return
            } catch (e: SecurityException) {
                Log.e("BTLinkProvider/Client", "Security Exception connecting to ${device?.address}", e)
                socket?.closeSafe()
                return
            }
            synchronized(sockets) {
                // The server thread might have accepted a connection from this device while we were connecting
                if (sockets.containsKey(device)) {
                    Log.i("BTLinkProvider/Client", "Already connected to ${device.address}, dropping new connection")
                    socket.closeSafe()
                    return
                }
                sockets.put(device, socket)
            }
            Log.i("BTLinkProvider/Client", "Connected to ${device.address}")
            var connection: ConnectionMultiplexer? = null
            try {
                //Delay to let bluetooth initialize stuff correctly
                Thread.sleep(500)
                connection = ConnectionMultiplexer(socket)
                val outputStream = connection.defaultOutputStream
                val inputStream = connection.defaultInputStream
                Log.i("BTLinkProvider/Client","Device: ${device.address} Before reading the identity packet")
                val message = readLineBounded(inputStream, MAX_IDENTITY_PACKET_SIZE)
                Log.i("BTLinkProvider/Client", "Device: ${device.address} Before unserialize (message: '$message')")
                val identityPacket = NetworkPacket.unserialize(message)
                Log.i("BTLinkProvider/Client", "Device: ${device.address} After unserialize")

                if (!DeviceInfo.isValidIdentityPacket(identityPacket)) {
                    Log.w("BTLinkProvider/Client", "Invalid identity packet received.")
                    rejectConnection(device, socket, connection)
                    return
                }

                Log.i("BTLinkProvider/Client", "Received identity packet")
                val myId = DeviceHelper.getDeviceId(context)
                if (identityPacket.getString("deviceId") == myId) {
                    // Probably won't happen, but just to be safe
                    rejectConnection(device, socket, connection)
                    return
                }
                if (visibleDevices.containsKey(identityPacket.getString("deviceId"))) {
                    rejectConnection(device, socket, connection)
                    return
                }
                Log.i("BTLinkProvider/Client", "identity packet received, creating link")
                val pemEncodedCertificateString = identityPacket.getString("certificate")
                val base64CertificateString = pemEncodedCertificateString
                        .replace("-----BEGIN CERTIFICATE-----\n", "")
                        .replace("-----END CERTIFICATE-----\n", "")

                val pemEncodedCertificateBytes = Base64.decode(base64CertificateString, 0)
                val certificate = SslHelper.parseCertificate(pemEncodedCertificateBytes)
                val deviceInfo = DeviceInfo.fromIdentityPacketAndCert(identityPacket, certificate)
                if (!isCertificateValid(deviceInfo)) {
                    rejectConnection(device, socket, connection)
                    return
                }
                val link = BluetoothLink(context, connection, inputStream, outputStream,
                        socket.remoteDevice, deviceInfo, this@BluetoothLinkProvider)

                val myDeviceInfo = DeviceHelper.getDeviceInfo(context)
                val np2 = myDeviceInfo.toIdentityPacket()
                val myCertificate = Base64.encodeToString(SslHelper.certificate.encoded, 0)
                val pemEncodedCertificate = "-----BEGIN CERTIFICATE-----\n$myCertificate\n-----END CERTIFICATE-----\n"

                np2["certificate"] = pemEncodedCertificate
                Log.i("BTLinkProvider/Client", "about to send packet np2")
                link.sendPacket(np2, object : Device.SendPacketStatusCallback() {
                    override fun onSuccess() {
                        try {
                            addLink(link)
                        } catch (e: CertificateException) {
                            Log.e("BTLinkProvider/Client", "Link rejected, closing it", e)
                            rejectConnection(device, socket, connection)
                        }
                    }

                    override fun onFailure(e: Throwable) {}
                }, true)
            } catch (e: Exception) {
                Log.e("BTLinkProvider/Client", "Connection lost/disconnected on ${device.address}", e)
                rejectConnection(device, socket, connection ?: socket)
            }
        }
    }

    companion object {
        private const val MAX_IDENTITY_PACKET_SIZE = 512 * 1024
        private val SERVICE_UUID = UUID.fromString("185f3df4-3268-4e3f-9fca-d4d5059915bd")
        private val BYTE_REVERSED_SERVICE_UUID = UUID(java.lang.Long.reverseBytes(SERVICE_UUID.leastSignificantBits), java.lang.Long.reverseBytes(SERVICE_UUID.mostSignificantBits))
    }
}
