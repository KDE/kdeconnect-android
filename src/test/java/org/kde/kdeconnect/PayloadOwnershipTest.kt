/*
 * SPDX-FileCopyrightText: 2027 Albert Vaca Cintora <albertvaka@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.kde.kdeconnect.backends.BaseLink
import org.kde.kdeconnect.backends.BaseLink.SendResult
import org.kde.kdeconnect.backends.bluetooth.BluetoothLink
import org.kde.kdeconnect.backends.lan.LanLink
import org.kde.kdeconnect.backends.lan.LanLinkProvider
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

@RunWith(RobolectricTestRunner::class)
class PayloadOwnershipTest {
    /** Like a file, and unlike ByteArrayInputStream, it can't be read after closing it */
    private class FakeFileStream(data: ByteArray) : InputStream() {
        private val stream = data.inputStream()
        private val closedLatch = CountDownLatch(1)
        val closed: Boolean
            get() = closedLatch.count == 0L

        fun awaitClosed(): Boolean = closedLatch.await(10, TimeUnit.SECONDS)

        override fun read(): Int = if (closed) throw IOException("Stream closed") else stream.read()

        override fun close() {
            closedLatch.countDown()
        }
    }

    private class BrokenOutputStream : OutputStream() {
        override fun write(b: Int) = throw IOException("Broken pipe")
    }

    private val context: Context = RuntimeEnvironment.getApplication()
    private val data = ByteArray(5000) { it.toByte() }
    private val stream = FakeFileStream(data)
    private val packet = NetworkPacket(NetworkPacket.PACKET_TYPE_PAIR).apply {
        payload = NetworkPacket.Payload(stream, data.size.toLong())
    }
    private val received = ByteArrayOutputStream()
    private var failures = 0
    private val callback = object : Device.SendPacketStatusCallback() {
        override fun onSuccess() {}
        override fun onFailure(e: Throwable) {
            failures++
        }
    }

    private lateinit var device: Device

    @Before
    fun setUp() {
        device = Device(context, mockLink())
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private val certificate = mockk<Certificate>(relaxed = true)

    private fun deviceInfo() = DeviceInfo(
        "27456E3C_fE5C_4208_96A7_c0CAEEC5E5A0", certificate, "Test", DeviceType.PHONE, 8, null, null
    )

    /** A link that never sends anything */
    private fun mockLink(): BaseLink = mockk(relaxed = true) {
        every { deviceInfo } returns deviceInfo()
        every { linkProvider.priority } returns 30
        every { sendPacket(any(), any(), any()) } returns SendResult.NOT_SENT
    }

    private fun lanLink(out: OutputStream): LanLink {
        val socket = mockk<SSLSocket>(relaxed = true) { every { outputStream } returns out }
        return LanLink(context, mockk(relaxed = true) { every { priority } returns 20 }, deviceInfo(), socket, 0)
    }

    private fun bluetoothLink(out: OutputStream) = BluetoothLink(
        context,
        mockk(relaxed = true) { every { getChannelOutputStream(any()) } returns received },
        mockk(relaxed = true),
        out,
        mockk(relaxed = true),
        deviceInfo(),
        mockk(relaxed = true) { every { priority } returns 10 }
    )

    @Test
    fun packetIsSentUsingAnotherLinkIfTheFirstOneFails() {
        device.addLink(lanLink(BrokenOutputStream()))
        device.addLink(bluetoothLink(ByteArrayOutputStream()))

        assertTrue(device.sendPacketBlocking(packet, callback))
        assertArrayEquals(data, received.toByteArray())
        assertTrue(stream.closed)
    }

    /** Makes LanLink wait for the other end to fetch the payload, without success */
    private fun mockPayloadTimeout() {
        mockkObject(LanLinkProvider.Companion)
        every { LanLinkProvider.openServerSocketOnFreePort(any()) } returns mockk(relaxed = true) {
            every { accept() } throws SocketTimeoutException()
        }
    }

    @Test
    fun packetIsNotSentAgainIfOnlyThePayloadFails() {
        mockPayloadTimeout()
        val lanOutput = ByteArrayOutputStream()
        val bluetoothOutput = ByteArrayOutputStream()
        device.addLink(lanLink(lanOutput))
        device.addLink(bluetoothLink(bluetoothOutput))

        assertFalse(device.sendPacketBlocking(packet, callback, true))
        assertTrue(lanOutput.size() > 0)
        assertEquals(0, bluetoothOutput.size())
        assertTrue(stream.closed)
    }

    @Test
    fun payloadIsClosedIfItTimesOutInAnotherThread() {
        mockPayloadTimeout()
        assertEquals(SendResult.SENT, lanLink(ByteArrayOutputStream()).sendPacket(packet, callback, false))
        assertTrue(stream.awaitClosed())
    }

    @Test
    fun payloadIsClosedIfAllLinksFail() {
        device.addLink(lanLink(BrokenOutputStream()))
        device.addLink(bluetoothLink(BrokenOutputStream()))

        assertFalse(device.sendPacketBlocking(packet, callback))
        assertTrue(stream.closed)
    }

    @Test
    fun emptyPayloadIsClosed() {
        for (link in listOf(lanLink(ByteArrayOutputStream()), bluetoothLink(ByteArrayOutputStream()))) {
            val empty = FakeFileStream(ByteArray(0))
            val np = NetworkPacket("test").apply { payload = NetworkPacket.Payload(empty, 0) }
            assertEquals(SendResult.SENT, link.sendPacket(np, callback, false))
            assertTrue(link.name, empty.closed)
        }
    }

    @Test
    fun payloadIsClosedIfTheDeviceIsDisconnected() {
        val link = mockLink()
        val disconnected = Device(context, link)
        disconnected.removeLink(link)

        disconnected.sendPacket(packet, callback)
        assertTrue(stream.closed)
        assertEquals(1, failures)
    }
}
