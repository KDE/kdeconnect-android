/*
 * SPDX-FileCopyrightText: 2014 Albert Vaca Cintora <albertvaka@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.backends

import android.content.Context
import android.util.Log
import androidx.annotation.WorkerThread
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.DeviceInfo
import org.kde.kdeconnect.NetworkPacket
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

abstract class BaseLink(
    protected val context: Context,
    val linkProvider: BaseLinkProvider
) {
    fun interface PacketReceiver {
        fun onPacketReceived(np: NetworkPacket)
    }

    private val receivers = CopyOnWriteArrayList<PacketReceiver>()

    /* To be implemented by each link for pairing handlers */
    abstract val name: String

    abstract val deviceInfo: DeviceInfo

    val deviceId: String
        get() = this.deviceInfo.id

    fun addPacketReceiver(pr: PacketReceiver) {
        receivers.add(pr)
    }

    fun removePacketReceiver(pr: PacketReceiver) {
        if (!receivers.remove(pr)) {
            Log.w("BaseLink", "Tried to remove a packet receiver that wasn't registered")
        }
    }

    // Should be called from a background thread listening for packets
    fun packetReceived(np: NetworkPacket) {
        for (pr in receivers) {
            pr.onPacketReceived(np)
        }
    }

    open fun disconnect() {
        linkProvider.onConnectionLost(this)
    }

    enum class SendResult {
        /** The packet was sent. If its payload is sent from another thread, that could still fail. */
        SENT,
        /** The packet couldn't be sent, so it can be sent using another link */
        NOT_SENT,
        /** The packet was sent, but sending its payload failed */
        PAYLOAD_FAILED,
    }

    // TO OVERRIDE, should be sync. If sendPayloadFromSameThread is false, it should only block to send the packet but start a separate thread to send the payload.
    // Implementations should close the payload, except when returning NOT_SENT, so Device can try using another link.
    @WorkerThread
    @Throws(IOException::class)
    abstract fun sendPacket(np: NetworkPacket, callback: Device.SendPacketStatusCallback, sendPayloadFromSameThread: Boolean): SendResult
}
