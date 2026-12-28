/*
 * SPDX-FileCopyrightText: 2026 Albert Vaca Cintora <wolff@julianwolff.de>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.notifications

import android.app.PendingIntent
import android.app.RemoteInput

internal data class RepliableNotification(
    var pendingIntent: PendingIntent,
    val remoteInputs: List<RemoteInput>,
    var packageName: String,
)