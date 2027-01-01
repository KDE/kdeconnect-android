/*
 * SPDX-FileCopyrightText: 2027 Albert Vaca Cintora <albertvaka@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.backends.lan

import android.content.Context
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.DeviceInfo
import org.kde.kdeconnect.DeviceType
import org.kde.kdeconnect.backends.BaseLink
import org.kde.kdeconnect.backends.BaseLinkProvider.ConnectionReceiver
import org.kde.kdeconnect.helpers.ThreadHelper
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.security.cert.Certificate
import javax.net.ssl.SSLSocket

@RunWith(RobolectricTestRunner::class)
class LanLinkProviderTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val deviceId = "27456E3C_fE5C_4208_96A7_c0CAEEC5E5A0"

    @Before
    fun setUp() {
        // Don't start the threads that read from the sockets
        mockkObject(ThreadHelper)
        every { ThreadHelper.runOnNewThread(any()) } just runs
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    private fun deviceInfo(certificate: Certificate) =
        DeviceInfo(deviceId, certificate, "Test", DeviceType.PHONE, 8, null, null)

    private fun socket(): SSLSocket = mockk(relaxed = true)

    @Test
    fun reconnectingWithDifferentCertificateIsRejected() {
        var device: Device? = null
        lateinit var lastLink: BaseLink
        val provider = LanLinkProvider(context)
        provider.addConnectionReceiver(object : ConnectionReceiver {
            override fun onConnectionReceived(link: BaseLink) {
                lastLink = link
                device?.addLink(link) ?: run { device = Device(context, link) }
            }

            override fun onDeviceInfoUpdated(deviceInfo: DeviceInfo) {}

            override fun onConnectionLost(link: BaseLink) {
                device!!.removeLink(link)
            }
        })
        val goodInfo = deviceInfo(mockk(relaxed = true))
        val badInfo = deviceInfo(mockk(relaxed = true))

        provider.addOrUpdateLink(socket(), 0, goodInfo)
        assertTrue(device!!.isReachable)
        provider.onConnectionLost(lastLink)
        assertFalse(device!!.isReachable)

        // A new link with a different certificate is not added to the device
        val badSocket = socket()
        provider.addOrUpdateLink(badSocket, 0, badInfo)
        assertFalse(device!!.isReachable)
        assertFalse(provider.hasDevice(deviceId))
        verify { badSocket.close() }

        // A new link with the same certificate is added
        provider.addOrUpdateLink(socket(), 0, goodInfo)
        assertTrue(device!!.isReachable)
        assertTrue(provider.hasDevice(deviceId))
    }
}
