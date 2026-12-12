/*
 * SPDX-FileCopyrightText: 2015 Aleix Pol Gonzalez <aleixpol@kde.org>
 * SPDX-FileCopyrightText: 2015 Albert Vaca Cintora <albertvaka@gmail.com>
 * SPDX-FileCopyrightText: 2026 Johann Specht <sajeg.dev@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.runcommand

import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect_tp.R


class RunCommandActivity : AppCompatActivity() {

    val commandList = mutableStateListOf<CommandInfo>()

    private lateinit var plugin: RunCommandPlugin

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.d(TAG, "Launched")
        plugin = KdeConnect.getInstance().getDevicePlugin<RunCommandPlugin>(intent.getStringExtra(EXTRA_DEVICE_ID))
            ?: return finish()

        commandList.addAll(plugin.commandList)

        setContent {
            val clipboardManager = LocalClipboard.current
            val deviceName by plugin.device.nameFlow.collectAsStateWithLifecycle()
            val isReachable by plugin.device.isReachableFlow.collectAsStateWithLifecycle()

            RunCommandScreen(
                plugin = plugin,
                deviceName = deviceName,
                isReachable = isReachable,
                canShowOutput = plugin.device.canSendPacketType(RunCommandPlugin.PACKET_TYPE_RUNCOMMAND_OUTPUT),
                commandList = commandList,
                onBackPressedDispatcher = onBackPressedDispatcher,
                onCopyUrlToClipboard = {
                    copyCommandToClipboard(plugin.device, it, clipboardManager)
                },
                onAddToHomeScreen = if (ShortcutManagerCompat.isRequestPinShortcutSupported(this)) {
                    { addCommandToHomeScreen(plugin.device, it) }
                } else null,
                onUpdate = {
                    updateList()
                }
            )
        }
    }

    private fun copyCommandToClipboard(
        device: Device,
        command: CommandInfo,
        clipboardManager: Clipboard
    ) {
        val clipData = ClipData.newPlainText("Command", commandUrl(device, command))

        CoroutineScope(Dispatchers.IO).launch {
            clipboardManager.setClipEntry(clipData.toClipEntry())
        }
        val toast = Toast.makeText(
            this,
            R.string.clipboard_toast,
            Toast.LENGTH_SHORT
        )
        toast.show()
    }

    private fun addCommandToHomeScreen(device: Device, command: CommandInfo) {
        val intent = Intent(
            Intent.ACTION_VIEW,
            commandUrl(device, command).toUri(),
            this,
            RunCommandUrlActivity::class.java
        )
        val shortcut = ShortcutInfoCompat.Builder(this, "runcommand-${device.deviceId}-${command.key}")
            .setIntent(intent)
            .setIcon(IconCompat.createWithResource(this, device.deviceType.toShortcutDrawableId()))
            .setShortLabel(command.name)
            .build()
        ShortcutManagerCompat.requestPinShortcut(this, shortcut, null)
    }

    private fun commandUrl(device: Device, command: CommandInfo) =
        "kdeconnect://runcommand/${device.deviceId}/${command.key}"

    private fun updateList() {
        commandList.clear()
        commandList.addAll(plugin.commandList)
    }

    companion object {
        private const val TAG = "RunCommandActivity"
        const val EXTRA_DEVICE_ID = "deviceId"
    }
}


enum class RunCommandStatus {
    STDERR,
    STDOUT,
    COMMAND_RUNNING,
    COMMAND_SUCCESSFUL,
    COMMAND_FAILED,
}

data class RunCommandOutput(
    val commandStatus: RunCommandStatus,
    val string: String,
    val id: Int,
) {
    val isCommand: Boolean
        get() = commandStatus == RunCommandStatus.COMMAND_RUNNING || commandStatus == RunCommandStatus.COMMAND_SUCCESSFUL || commandStatus == RunCommandStatus.COMMAND_FAILED
}
