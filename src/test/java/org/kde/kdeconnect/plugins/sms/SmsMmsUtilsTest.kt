/*
 * SPDX-FileCopyrightText: 2026 Masum Ali <heymasum@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.sms

import android.content.Context
import android.telephony.TelephonyManager
import androidx.core.content.getSystemService
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert
import org.junit.Before
import org.junit.Test

class SmsMmsUtilsTest {
    private val context: Context = mockk()
    private val telephonyManager: TelephonyManager = mockk()

    @Before
    fun setUp() {
        every { context.getSystemService<TelephonyManager>() } returns telephonyManager
        every { telephonyManager.networkCountryIso } returns "US"
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun stripDuplicatePhoneNumbersRemovesDuplicatesAcrossFormats() {
        val phoneNumbers = "+1-202-555-0173, 2025550173, +12025550173, +1-202-555-0199"
        val result = SmsMmsUtils.stripDuplicatePhoneNumbers(context, phoneNumbers)

        Assert.assertEquals(2, result.size)
        Assert.assertEquals("+1-202-555-0173", result[0].address)
        Assert.assertEquals("+1-202-555-0199", result[1].address)
    }

    @Test
    fun calculateSampleSizeKeepsMinimumSize() {
        Assert.assertEquals(16, SmsMmsUtils.calculateSampleSize(4000, 3000, 100, 100))
        Assert.assertEquals(2, SmsMmsUtils.calculateSampleSize(200, 200, 100, 100))
        Assert.assertEquals(1, SmsMmsUtils.calculateSampleSize(199, 4000, 100, 100))
        Assert.assertEquals(1, SmsMmsUtils.calculateSampleSize(50, 50, 100, 100))
    }
}
