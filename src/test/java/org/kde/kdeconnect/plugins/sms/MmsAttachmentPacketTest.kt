/*
 * SPDX-FileCopyrightText: 2027 Albert Vaca Cintora <albertvaka@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.sms

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.os.ParcelFileDescriptor
import androidx.core.net.toUri
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
class MmsAttachmentPacketTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val context: Context = mockk()
    private val contentResolver: ContentResolver = mockk()

    @Before
    fun setUp() {
        every { context.contentResolver } returns contentResolver
    }

    private fun createPacket() = SmsMmsUtils.partIdToMessageAttachmentPacket(context, 42, "photo.jpg", "test")

    @Test
    fun payloadHasTheContentsAndSizeOfTheAttachment() {
        val data = ByteArray(100_000) { it.toByte() }
        val file = tempFolder.newFile().apply { writeBytes(data) }
        val fileDescriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        every { contentResolver.openAssetFileDescriptor("content://mms/part/42".toUri(), "r") } returns
            AssetFileDescriptor(fileDescriptor, 0, AssetFileDescriptor.UNKNOWN_LENGTH)

        val np = createPacket()!!
        assertEquals("photo.jpg", np.getString("filename"))
        assertEquals(data.size.toLong(), np.payloadSize)
        assertArrayEquals(data, np.payload!!.inputStream!!.readBytes())
        np.payload!!.close()
    }

    @Test
    fun returnsNullIfTheAttachmentCannotBeOpened() {
        every { contentResolver.openAssetFileDescriptor(any(), any()) } throws FileNotFoundException()
        assertNull(createPacket())
    }
}
