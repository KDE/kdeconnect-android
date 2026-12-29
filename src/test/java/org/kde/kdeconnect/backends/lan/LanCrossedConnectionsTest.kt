/*
 * SPDX-FileCopyrightText: 2026 Albert Vaca Cintora <albertvaka@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.backends.lan

import android.net.nsd.NsdManager
import android.net.wifi.WifiManager
import androidx.core.content.getSystemService
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.kde.kdeconnect.DeviceInfo
import org.kde.kdeconnect.DeviceType
import org.kde.kdeconnect.MockContext
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.backends.BaseLink
import org.kde.kdeconnect.backends.BaseLinkProvider.ConnectionReceiver
import org.kde.kdeconnect.backends.lan.LanLinkProvider.ConnectionStarted
import org.kde.kdeconnect.helpers.DeviceHelper
import org.kde.kdeconnect.helpers.ThreadHelper
import org.kde.kdeconnect.helpers.TrustedDevices
import org.kde.kdeconnect.helpers.TrustedNetworkHelper
import org.kde.kdeconnect.helpers.security.SslHelper
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.security.cert.Certificate
import java.time.Duration
import javax.net.SocketFactory
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLSocket

// The provider is never started and the sockets are fake, so nothing reaches the network
@RunWith(RobolectricTestRunner::class)
class LanCrossedConnectionsTest {
    private val ourId = "5".repeat(32)
    private val peerId = "z".repeat(32)

    private val threads = mutableListOf<Runnable>()
    private val certificate = mockk<Certificate>()
    private val receiver = mockk<ConnectionReceiver>(relaxed = true)
    private lateinit var provider: LanLinkProvider

    @Before
    fun setup() {
        mockkObject(ThreadHelper)
        every { ThreadHelper.runOnNewThread(any()) } answers { threads.add(firstArg()) } // Don't read from the fake sockets
        mockkObject(DeviceHelper)
        every { DeviceHelper.getDeviceId(any()) } returns ourId

        provider = LanLinkProvider(MockContext.create {
            every { getSystemService<NsdManager>() } returns mockk(relaxed = true)
            every { getSystemService<WifiManager>() } returns mockk(relaxed = true)
        })
        provider.addConnectionReceiver(receiver)
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun createSocket(): SSLSocket {
        var closed = false
        return mockk {
            every { isClosed } answers { closed }
            every { close() } answers { closed = true }
        }
    }

    private fun addLink(socket: SSLSocket, connectionNumber: Long) {
        val deviceInfo = DeviceInfo(peerId, certificate, "Fake peer", DeviceType.DESKTOP, DeviceHelper.PROTOCOL_VERSION)
        provider.addOrUpdateLink(socket, connectionNumber, deviceInfo)
    }

    private fun getLink(): BaseLink {
        val link = slot<BaseLink>()
        verify { receiver.onConnectionReceived(capture(link)) }
        return link.captured
    }

    private fun waitForOldSocketTimeout() {
        threads.clear() // Don't run the read threads
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(LanLink.OLD_SOCKET_TIMEOUT_MILLIS))
        threads.forEach { it.run() }
    }

    private fun assertKept(kept: SSLSocket, closed: SSLSocket) {
        assertFalse(kept.isClosed)
        assertTrue(closed.isClosed)
        verify(exactly = 1) { receiver.onConnectionReceived(any()) }
        verify(exactly = 0) { receiver.onConnectionLost(any()) }
    }

    // Regardless of the order, we keep the connection with the highest number
    @Test
    fun highestConnectionIsKeptWhenItIsFirst() {
        val higher = createSocket()
        val lower = createSocket()
        addLink(higher, 2)
        addLink(lower, 1)
        assertFalse(lower.isClosed) // The other device could be using it
        waitForOldSocketTimeout()
        assertKept(higher, closed = lower)
    }

    @Test
    fun highestConnectionIsKeptWhenItIsLast() {
        val higher = createSocket()
        val lower = createSocket()
        addLink(lower, 1)
        addLink(higher, 2)
        assertFalse(lower.isClosed) // The other device could be using it
        waitForOldSocketTimeout()
        assertKept(higher, closed = lower)
    }

    @Test
    fun replacedConnectionWithoutNumberIsClosedImmediately() {
        for ((oldNumber, newNumber) in listOf(0L to 0L, 0L to 1L, 1L to 0L)) {
            val old = createSocket()
            addLink(createSocket(), 0) // So the one from the previous iteration doesn't matter
            addLink(old, oldNumber)
            addLink(createSocket(), newNumber)
            assertTrue("$oldNumber $newNumber", old.isClosed)
        }
    }

    /** Adds two connections, and checks that we get a packet sent through the one we don't use */
    private fun assertPacketIsReceivedFromUnused(unusedNumber: Long, isUnusedFirst: Boolean) {
        mockkObject(TrustedDevices)
        every { TrustedDevices.isTrustedDevice(any(), any()) } returns true
        val used = createSocket()
        val unused = createSocket()
        every { unused.inputStream } returns NetworkPacket("kdeconnect.ping").serialize().byteInputStream()

        val sockets = listOf(unused to unusedNumber, used to 2L)
        for ((socket, number) in if (isUnusedFirst) sockets else sockets.reversed()) {
            addLink(socket, number)
        }
        val received = mutableListOf<String>()
        getLink().addPacketReceiver { received.add(it.type) }

        assertEquals(2, threads.size)
        threads[if (isUnusedFirst) 0 else 1].run() // Reads the packet and then finds that the other device closed it
        assertEquals(listOf("kdeconnect.ping"), received)
        assertKept(used, closed = unused)
    }

    @Test
    fun packetsFromReplacedConnectionAreReceived() = assertPacketIsReceivedFromUnused(1, isUnusedFirst = true)

    @Test
    fun packetsFromRejectedConnectionAreReceived() = assertPacketIsReceivedFromUnused(1, isUnusedFirst = false)

    @Test
    fun disconnectClosesTheOldConnections() {
        val sockets = List(3) { createSocket() }
        addLink(sockets[0], 1)
        addLink(sockets[1], 3)
        addLink(sockets[2], 2)
        assertTrue(sockets.none { it.isClosed })
        getLink().disconnect()
        assertTrue(sockets.all { it.isClosed })
    }

    @Test
    fun losingTheConnectionClosesTheOldOnes() {
        val old = createSocket()
        val current = createSocket()
        every { current.inputStream } returns "".byteInputStream()
        mockkObject(TrustedDevices)
        every { TrustedDevices.isTrustedDevice(any(), any()) } returns true
        addLink(old, 1)
        addLink(current, 2)
        threads[1].run()
        assertTrue(old.isClosed)
        verify(exactly = 1) { receiver.onConnectionLost(any()) }
    }

    @Test
    fun oldConnectionsAreLimited() {
        val sockets = List(4) { createSocket() }
        sockets.forEachIndexed { i, socket -> addLink(socket, i + 1L) }
        assertEquals(listOf(true, false, false, false), sockets.map { it.isClosed })
    }

    @Test
    fun closedConnectionIsReplaced() {
        val higher = createSocket()
        val lower = createSocket()
        addLink(higher, 2)
        higher.close()
        addLink(lower, 1)
        assertKept(lower, closed = higher)
    }

    // The write fails because the socket is replaced meanwhile, which must not close the new one
    @Test
    fun failedWriteDoesNotCloseTheNewConnection() {
        val old = createSocket()
        val new = createSocket()
        every { old.outputStream } returns object : OutputStream() {
            override fun write(b: Int) {
                addLink(new, 2)
                throw IOException("Socket closed")
            }
        }
        addLink(old, 1)
        assertFalse(getLink().sendPacket(NetworkPacket("kdeconnect.ping"), mockk(relaxed = true), true))
        assertKept(new, closed = old)
    }

    @Test
    fun failedWriteClosesTheConnection() {
        val socket = createSocket()
        every { socket.outputStream } throws IOException("Broken pipe")
        addLink(socket, 1)
        assertFalse(getLink().sendPacket(NetworkPacket("kdeconnect.ping"), mockk(relaxed = true), true))
        assertTrue(socket.isClosed)
    }

    // The newest connection is used if any of them has no number, or if they are equal
    @Test
    fun newestConnectionIsKeptWithoutNumbers() {
        assertFalse(LanLink.shouldKeepCurrentConnection(0, 0))
        assertFalse(LanLink.shouldKeepCurrentConnection(0, 1))
        assertFalse(LanLink.shouldKeepCurrentConnection(1, 0))
        assertFalse(LanLink.shouldKeepCurrentConnection(1, 1))
    }

    // It's enough that one of the devices was using the current connection for the new one to replace it
    @Test
    fun laterConnectionReplacesCurrent() {
        val current = 1000L
        repeat(1000) {
            val sent = LanLink.generateConnectionNumber(current)
            assertTrue(sent in current + 1..current + LanLink.MAX_CONNECTION_NUMBER_STEP)
            assertFalse(LanLink.shouldKeepCurrentConnection(current, LanLink.combineConnectionNumbers(sent, 1)))
            assertFalse(LanLink.shouldKeepCurrentConnection(current, LanLink.combineConnectionNumbers(1, sent)))
        }
    }

    @Test
    fun numbersAreCombined() {
        val max = LanLink.MAX_CONNECTION_NUMBER
        assertEquals(2, LanLink.combineConnectionNumbers(2, 1))
        assertEquals(2, LanLink.combineConnectionNumbers(1, 2))
        assertEquals(max, LanLink.combineConnectionNumbers(1, max))
        assertEquals(0, LanLink.combineConnectionNumbers(1, max + 1))
        assertEquals(0, LanLink.combineConnectionNumbers(1, -1))
        assertEquals(0, LanLink.combineConnectionNumbers(1, 0))
        assertEquals(0, LanLink.combineConnectionNumbers(0, 1))
    }

    @Test
    fun numberIsNotGeneratedWhenTooLarge() {
        val max = LanLink.MAX_CONNECTION_NUMBER
        assertEquals(0, LanLink.generateConnectionNumber(max))
        assertTrue(LanLink.generateConnectionNumber(max - LanLink.MAX_CONNECTION_NUMBER_STEP) != 0L)
    }

    // Either [device] sends its identity in [connection], or it receives the peer's and sets the socket
    private data class Step(val isSend: Boolean, val device: Int, val connection: Int)

    private fun allOrderings(done: List<Step> = emptyList()): List<List<Step>> {
        val next = listOf(0, 1).flatMap { connection ->
            listOf(0, 1).flatMap { device -> listOf(Step(true, device, connection), Step(false, device, connection)) }
        }.filter {
            it !in done && (it.isSend || (Step(true, 0, it.connection) in done && Step(true, 1, it.connection) in done))
        }
        return if (next.isEmpty()) listOf(done) else next.flatMap { allOrderings(done + it) }
    }

    // Both devices choose the same connection, whatever the order in which each of them handles the two handshakes
    @Test
    fun bothDevicesChooseTheSameConnectionInAnyOrder() {
        val randomSteps = listOf(listOf(4L, 1L), listOf(2L, 3L)) // What each device adds to its current number in each connection
        val orderings = allOrderings()
        assertEquals(1120, orderings.size)
        for (initial in listOf(listOf(0L, 0L), listOf(100L, 100L), listOf(100L, 0L))) {
            for (steps in orderings) {
                val current = initial.toMutableList()
                val sent = List(2) { mutableListOf(0L, 0L) }
                for ((isSend, device, connection) in steps) {
                    if (isSend) {
                        sent[connection][device] = current[device] + randomSteps[connection][device]
                        continue
                    }
                    val number = LanLink.combineConnectionNumbers(sent[connection][device], sent[connection][1 - device])
                    if (!LanLink.shouldKeepCurrentConnection(current[device], number)) {
                        current[device] = number
                    }
                }
                assertEquals("$initial $steps", current[0], current[1])
            }
        }
    }

    private var handshakes = 0

    private fun mockHandshakes() {
        mockkObject(TrustedNetworkHelper.Companion)
        every { TrustedNetworkHelper.isTrustedNetwork(any()) } returns true
        mockkObject(TrustedDevices)
        every { TrustedDevices.isTrustedDevice(any(), any()) } returns false
        mockkObject(SslHelper)
        every { SslHelper.convertToSslSocket(any(), any(), any(), any(), any()) } answers {
            handshakes++
            mockk(relaxed = true)
        }
    }

    private fun createIdentity(id: String) =
        DeviceInfo(id, certificate, "Fake peer", DeviceType.DESKTOP, DeviceHelper.PROTOCOL_VERSION, emptySet(), emptySet()).toIdentityPacket()

    private fun receiveTcp(address: String, supportsTieBreak: Boolean) {
        val identity = createIdentity(peerId)
        if (supportsTieBreak) {
            identity["supportsTieBreak"] = true
        }
        provider.tcpPacketReceived(mockk(relaxed = true) {
            every { inetAddress } returns InetAddress.getByName(address)
            every { getInputStream() } returns identity.serialize().byteInputStream()
        })
    }

    // By default, use another id to only be rate limited by IP, and an invalid port so we don't try to connect to it
    private fun receiveUdp(address: String, id: String = "0".repeat(32), tcpPort: Int = 1) {
        val identity = createIdentity(id)
        identity["tcpPort"] = tcpPort
        val data = identity.serialize().toByteArray()
        provider.udpPacketReceived(DatagramPacket(data, data.size, InetAddress.getByName(address), 1716))
    }

    @Test
    fun incomingConnectionsAreNotRateLimitedByDeviceIdWithTieBreak() {
        mockHandshakes()
        receiveTcp("192.168.0.2", supportsTieBreak = true)
        receiveTcp("192.168.0.3", supportsTieBreak = true)
        assertEquals(2, handshakes)
    }

    @Test
    fun incomingConnectionsAreRateLimitedByDeviceIdWithoutTieBreak() {
        mockHandshakes()
        receiveTcp("192.168.0.2", supportsTieBreak = false)
        receiveTcp("192.168.0.3", supportsTieBreak = false)
        assertEquals(1, handshakes)
    }

    @Test
    fun incomingConnectionsAreRateLimitedByIp() {
        mockHandshakes()
        receiveTcp("192.168.0.2", supportsTieBreak = true)
        receiveTcp("192.168.0.2", supportsTieBreak = true)
        assertEquals(1, handshakes)
    }

    @Test
    fun connectionAfterUdpPacketIsAcceptedWithTieBreak() {
        mockHandshakes()
        receiveUdp("192.168.0.2")
        receiveTcp("192.168.0.2", supportsTieBreak = true)
        assertEquals(1, handshakes)
    }

    @Test
    fun connectionAfterUdpPacketIsRejectedWithoutTieBreak() {
        mockHandshakes()
        receiveUdp("192.168.0.2")
        receiveTcp("192.168.0.2", supportsTieBreak = false)
        assertEquals(0, handshakes)
    }

    // A device with two addresses can connect to us from one of them and send us a UDP packet from the other
    @Test
    fun udpPacketAfterConnectionFromTheSameDeviceIsIgnored() {
        mockOurIdentity()
        val factory = mockk<SocketFactory> {
            every { createSocket(any<InetAddress>(), any<Int>()) } returns mockk(relaxed = true)
        }
        mockkStatic(SocketFactory::class)
        every { SocketFactory.getDefault() } returns factory

        receiveTcp("192.168.0.2", supportsTieBreak = true)
        receiveUdp("192.168.0.3", peerId, 1716)
        verify(exactly = 0) { factory.createSocket(any<InetAddress>(), any<Int>()) }

        receiveUdp("192.168.0.4", "0".repeat(32), 1716) // We do connect to another device
        verify(exactly = 1) { factory.createSocket(any<InetAddress>(), any<Int>()) }
    }

    /** Does the handshake of a connection, and returns our encrypted identity packet */
    private fun exchangeIdentities(started: ConnectionStarted, protocolVersion: Int = 8, peerFields: NetworkPacket.() -> Unit): NetworkPacket? {
        val identity = createIdentity(peerId)
        identity["protocolVersion"] = protocolVersion
        identity.peerFields()

        val sent = ByteArrayOutputStream()
        val listener = slot<HandshakeCompletedListener>()
        every { SslHelper.convertToSslSocket(any(), any(), any(), any(), any()) } returns mockk(relaxed = true) {
            every { addHandshakeCompletedListener(capture(listener)) } returns Unit
            every { outputStream } returns sent
            every { inputStream } returns identity.serialize().byteInputStream()
        }
        provider.identityPacketReceived(identity, mockk(relaxed = true), started, false)

        threads.clear()
        listener.captured.handshakeCompleted(mockk(relaxed = true) {
            every { peerCertificates } returns arrayOf(certificate)
        })
        threads.first().run()
        return if (sent.size() == 0) null else NetworkPacket.unserialize(sent.toString("UTF-8"))
    }

    private fun mockOurIdentity() {
        mockHandshakes()
        every { DeviceHelper.getDeviceInfo(any()) } returns
            DeviceInfo(ourId, certificate, "Us", DeviceType.PHONE, DeviceHelper.PROTOCOL_VERSION, emptySet(), emptySet())
    }

    private fun NetworkPacket.connectionNumber() = getLong("connectionNumber", 0)

    @Test
    fun connectionNumbersAreExchanged() {
        mockOurIdentity()
        val high = 1L shl 40 // Doesn't fit in 32 bits

        val first = exchangeIdentities(ConnectionStarted.Locally) { set("connectionNumber", high) }!!
        assertTrue(first.connectionNumber() in 1..LanLink.MAX_CONNECTION_NUMBER_STEP)

        // It's higher than the one of the current connection, no matter who sent it
        val second = exchangeIdentities(ConnectionStarted.Remotely) { set("connectionNumber", 1) }!!
        assertTrue(second.connectionNumber() > high)
        val third = exchangeIdentities(ConnectionStarted.Remotely) { set("connectionNumber", 1) }!!
        assertTrue(third.connectionNumber() > second.connectionNumber())
    }

    @Test
    fun connectionsWithoutValidNumberHaveNoNumber() {
        mockOurIdentity()
        val high = 1L shl 40
        fun assertNoNumberAfter(protocolVersion: Int = 8, peerFields: NetworkPacket.() -> Unit) {
            exchangeIdentities(ConnectionStarted.Locally) { set("connectionNumber", high) }
            exchangeIdentities(ConnectionStarted.Locally, protocolVersion, peerFields)
            // We start again from a low number because the current connection has none
            val next = exchangeIdentities(ConnectionStarted.Locally) {}!!
            assertTrue(next.connectionNumber() in 1..LanLink.MAX_CONNECTION_NUMBER_STEP)
        }
        assertNoNumberAfter {}
        assertNoNumberAfter { set("connectionNumber", 0) }
        assertNoNumberAfter { set("connectionNumber", -1) }
        assertNoNumberAfter { set("connectionNumber", LanLink.MAX_CONNECTION_NUMBER + 1) }
        assertNoNumberAfter { set("connectionNumber", 1e300) }
        assertNoNumberAfter { set("connectionNumber", "a") }
        assertNoNumberAfter { set("connectionNumber", true) }
        assertNoNumberAfter(protocolVersion = 7) { set("connectionNumber", high) }
    }

    // The peer can't force us to keep a connection by sending the highest possible number
    @Test
    fun connectionWithMaximumNumberIsReplaced() {
        mockOurIdentity()
        exchangeIdentities(ConnectionStarted.Locally) { set("connectionNumber", LanLink.MAX_CONNECTION_NUMBER) }
        val second = exchangeIdentities(ConnectionStarted.Locally) { set("connectionNumber", 1) }!!
        assertFalse(second.has("connectionNumber"))
        val third = exchangeIdentities(ConnectionStarted.Locally) { set("connectionNumber", 1) }!!
        assertTrue(third.connectionNumber() in 1..LanLink.MAX_CONNECTION_NUMBER_STEP)
    }
}
