/*
 * SPDX-FileCopyrightText: 2014 Albert Vaca Cintora <albertvaka@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.mpris

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.helpers.NotificationHelper
import org.kde.kdeconnect.helpers.ThreadHelper
import org.kde.kdeconnect.helpers.VideoUrlsHelper
import org.kde.kdeconnect.plugins.Plugin
import org.kde.kdeconnect.plugins.PluginFactory.LoadablePlugin
import org.kde.kdeconnect.plugins.mpris.AlbumArtCache.deregisterPlugin
import org.kde.kdeconnect.plugins.mpris.AlbumArtCache.getAlbumArt
import org.kde.kdeconnect.plugins.mpris.AlbumArtCache.initializeDiskCache
import org.kde.kdeconnect.plugins.mpris.AlbumArtCache.payloadToDiskCache
import org.kde.kdeconnect.plugins.mpris.AlbumArtCache.registerPlugin
import org.kde.kdeconnect.ui.PluginSettingsFragment
import org.kde.kdeconnect_tp.R
import java.net.MalformedURLException
import java.util.concurrent.ConcurrentHashMap

@LoadablePlugin
class MprisPlugin : Plugin() {
    inner class MprisPlayer internal constructor() {
        var playerName: String = ""
            internal set
        var isPlaying: Boolean = false
            internal set(value) {
                if (value && !field) {
                    playStartTime = SystemClock.elapsedRealtime()
                }
                field = value
            }
        var playStartTime: Long = 0L
            internal set
        var title: String = ""
            internal set
        var artist: String = ""
            internal set
        var album: String = ""
            internal set
        internal var albumArtUrl: String = ""
            set(value) {
                if (value != field) {
                    fetchedAlbumArt = null
                }
                field = value
            }
        /**
         * The album art delivered by [AlbumArtCache], together with the url it was fetched from
         */
        internal var fetchedAlbumArt: Pair<String, Bitmap>? = null
        internal var url: String = ""
        var loopStatus: String = ""
            internal set
        var isLoopStatusAllowed: Boolean = false
            internal set
        var shuffle: Boolean = false
            internal set
        var isShuffleAllowed: Boolean = false
            internal set
        var volume: Int = 50
            internal set
        var length: Long = -1
            internal set
        var lastPosition: Long = 0
            internal set
        var lastPositionTime: Long
            internal set
        var isPlayAllowed: Boolean = true
            internal set
        var isPauseAllowed: Boolean = true
            internal set
        var isStopAllowed: Boolean = true
            internal set
        var isGoNextAllowed: Boolean = true
            internal set
        var isGoPreviousAllowed: Boolean = true
            internal set
        var seekAllowed: Boolean = true
            internal set

        init {
            lastPositionTime = SystemClock.elapsedRealtime()
        }

        val isSpotify: Boolean
            get() = playerName.equals("spotify", ignoreCase = true)

        val isSeekAllowed: Boolean
            get() = seekAllowed && length >= 0 && position >= 0

        /**
         * Returns the album art (if available). Note that this can return null even if albumArtUrl is set
         *
         * @return The album art, or null if not available
         */
        fun getAlbumArt(): Bitmap? {
            fetchedAlbumArt?.let { (url, bitmap) ->
                if (url == albumArtUrl) return bitmap
            }
            return getAlbumArt(albumArtUrl, this@MprisPlugin, playerName)
        }

        fun getHttpUrl(): String? {
            return url.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        }

        val isSetVolumeAllowed: Boolean
            get() = volume > -1

        var playbackRate: Double = 1.0
            internal set

        val position: Long
            get() = if (isPlaying) {
                lastPosition + ((SystemClock.elapsedRealtime() - lastPositionTime) * playbackRate).toLong()
            } else {
                lastPosition
            }

        fun sendPlayPause() {
            if (isPauseAllowed || isPlayAllowed) {
                sendCommand(playerName, "action", "PlayPause")
            }
        }

        fun sendPlay() {
            if (isPlayAllowed) {
                sendCommand(playerName, "action", "Play")
            }
        }

        fun sendPause() {
            if (isPauseAllowed) {
                sendCommand(playerName, "action", "Pause")
            }
        }

        fun sendStop() {
            sendCommand(playerName, "action", "Stop")
        }

        fun sendPrevious() {
            if (isGoPreviousAllowed) {
                sendCommand(playerName, "action", "Previous")
            }
        }

        fun sendNext() {
            if (isGoNextAllowed) {
                sendCommand(playerName, "action", "Next")
            }
        }

        fun sendSetLoopStatus(loopStatus: String) {
            sendCommand(playerName, "setLoopStatus", loopStatus)
        }

        fun sendSetShuffle(shuffle: Boolean) {
            sendCommand(playerName, "setShuffle", shuffle)
        }

        fun sendSetVolume(volume: Int) {
            if (isSetVolumeAllowed) {
                sendCommand(playerName, "setVolume", volume)
            }
        }

        fun sendSetPosition(position: Int) {
            if (isSeekAllowed) {
                sendCommand(playerName, "SetPosition", position)

                lastPosition = position.toLong()
                lastPositionTime = SystemClock.elapsedRealtime()
            }
        }

        fun sendSeek(offset: Int) {
            if (isSeekAllowed) {
                sendCommand(playerName, "Seek", offset)
            }
        }

        val device : Device
            get() = this@MprisPlugin.device
    }

    private val players = ConcurrentHashMap<String, MprisPlayer>()
    private var fallbackPlayer: String? = null
    private var supportAlbumArtPayload = false
    private val playerStatusUpdated = ConcurrentHashMap<String, () -> Unit>()
    private val playerListUpdated = ConcurrentHashMap<String, () -> Unit>()
    @Volatile
    var isControlActivityVisible = false

    override val displayName: String
        get() = context.resources.getString(R.string.pref_plugin_mpris)

    override val description: String
        get() = context.resources.getString(R.string.pref_plugin_mpris_desc)

    override fun getUiButtons(): List<PluginUiButton> = listOf(
        PluginUiButton(
            context.getString(R.string.open_mpris_controls),
            R.drawable.mpris_plugin_action_24dp
        ) { parentActivity ->
            val intent = Intent(parentActivity, MprisActivity::class.java).apply {
                putExtra(MprisActivity.EXTRA_DEVICE_ID, device.deviceId)
            }
            parentActivity.startActivity(intent)
        }
    )

    override val hasSettings: Boolean = true

    override val keepAliveWhenUnreachable: Boolean = true

    override val settingsScope = SettingsScope.APP_WIDE

    override fun getSettingsFragment(activity: Activity): PluginSettingsFragment {
        return PluginSettingsFragment.newInstance(pluginKey, device.deviceId, R.xml.mprisplugin_preferences)
    }

    override fun onCreate() {
        MprisMediaSession.instance.addDevice(context.applicationContext, this, device.deviceId)

        // Always request the player list so the data is up-to-date
        requestPlayerList()

        initializeDiskCache(context)
        registerPlugin(this)
    }

    override fun onDestroy() {
        players.clear()
        notifyPlayerListUpdated() // The player list will be sent again on reconnection
        deregisterPlugin(this)
        MprisMediaSession.instance.removeDevice(this, device.deviceId)
    }

    private fun sendCommand(player: String, method: String, value: String) {
        val np = NetworkPacket(PACKET_TYPE_MPRIS_REQUEST).apply {
            this["player"] = player
            this[method] = value
        }
        device.sendPacket(np)
    }

    private fun sendCommand(player: String, method: String, value: Boolean) {
        val np = NetworkPacket(PACKET_TYPE_MPRIS_REQUEST).apply {
            this["player"] = player
            this[method] = value
        }
        device.sendPacket(np)
    }

    private fun sendCommand(player: String, method: String, value: Int) {
        val np = NetworkPacket(PACKET_TYPE_MPRIS_REQUEST).apply {
            this["player"] = player
            this[method] = value
        }
        device.sendPacket(np)
    }

    override fun onPacketReceived(np: NetworkPacket): Boolean {
        if (np.getBoolean("transferringAlbumArt", false)) {
            payloadToDiskCache(np.getString("albumArtUrl"), np.payload)
            return true
        }

        if (np.has("player")) {
            val playerStatus = players[np.getString("player")]
            if (playerStatus != null) {
                val wasPlaying = playerStatus.isPlaying
                //Note: title, artist and album will not be available for all desktop clients
                playerStatus.title = np.getString("title", playerStatus.title)
                playerStatus.artist = np.getString("artist", playerStatus.artist)
                playerStatus.album = np.getString("album", playerStatus.album)
                playerStatus.url = np.getString("url", playerStatus.url)
                if (isInvalidPlayerUrl(playerStatus.url)) {
                    playerStatus.url = ""
                }
                if (np.has("loopStatus")) {
                    playerStatus.loopStatus = np.getString("loopStatus", playerStatus.loopStatus)
                    playerStatus.isLoopStatusAllowed = true
                }
                if (np.has("shuffle")) {
                    playerStatus.shuffle = np.getBoolean("shuffle", playerStatus.shuffle)
                    playerStatus.isShuffleAllowed = true
                }
                playerStatus.volume = np.getInt("volume", playerStatus.volume)
                playerStatus.length = np.getLong("length", playerStatus.length)
                if (np.has("pos")) {
                    playerStatus.lastPosition = np.getLong("pos", playerStatus.lastPosition)
                    playerStatus.lastPositionTime = SystemClock.elapsedRealtime()
                }
                if (np.has("rate")) {
                    playerStatus.playbackRate = np.getDouble("rate", playerStatus.playbackRate)
                }
                playerStatus.isPlaying = np.getBoolean("isPlaying", playerStatus.isPlaying)
                playerStatus.isPlayAllowed = np.getBoolean("canPlay", playerStatus.isPlayAllowed)
                playerStatus.isPauseAllowed = np.getBoolean("canPause", playerStatus.isPauseAllowed)
                playerStatus.isStopAllowed = np.getBoolean("canStop", playerStatus.isStopAllowed)
                playerStatus.isGoNextAllowed = np.getBoolean("canGoNext", playerStatus.isGoNextAllowed)
                playerStatus.isGoPreviousAllowed = np.getBoolean("canGoPrevious", playerStatus.isGoPreviousAllowed)
                playerStatus.seekAllowed = np.getBoolean("canSeek", playerStatus.seekAllowed)
                val newAlbumArtUrlString = np.getString("albumArtUrl", playerStatus.albumArtUrl)
                val newAlbumArtUrl = newAlbumArtUrlString.toUri()
                if (newAlbumArtUrl.scheme in AlbumArtCache.ALLOWED_SCHEMES) {
                    playerStatus.albumArtUrl = newAlbumArtUrl.toString()
                } else {
                    Log.w(TAG, "Invalid album art URL: $newAlbumArtUrlString")
                    playerStatus.albumArtUrl = ""
                }

                notifyPlayerStatusUpdated()

                // Check to see if a stream has stopped playing and we should deliver a notification
                if (np.has("isPlaying") && !playerStatus.isPlaying && wasPlaying && !isControlActivityVisible) {
                    showContinueWatchingNotification(playerStatus)
                }
            }
        }

        // Remember if the connected device support album art payloads
        supportAlbumArtPayload = np.getBoolean("supportAlbumArtPayload", supportAlbumArtPayload)

        val newPlayerList = np.getStringList("playerList")
        if (newPlayerList != null) {
            fallbackPlayer = np.getStringOrNull("fallbackPlayer")
            var equals = true
            newPlayerList.filter { !players.containsKey(it) }.forEach { newPlayer ->
                equals = false
                val player = MprisPlayer().apply {
                    playerName = newPlayer
                }
                players[newPlayer] = player
                // Immediately ask for the data of this player
                requestPlayerStatus(newPlayer)
            }
            val iter = players.entries.iterator()
            iter.forEach {
                val oldPlayer = it.key
                val found = newPlayerList.any { newPlayer -> newPlayer == oldPlayer }
                if (!found) {
                    // Player got removed
                    equals = false
                    iter.remove()
                    val playerStatus = it.value
                    if (playerStatus.isPlaying) {
                        showContinueWatchingNotification(playerStatus)
                    }
                }
            }
            if (!equals) {
                notifyPlayerListUpdated()
            }
        }

        return true
    }

    private fun isInvalidPlayerUrl(url: String): Boolean {
        // Not a valid video URL. Can happen when an on-hover preview is playing.
        return url == "https://www.youtube.com/" || url == "https://www.youtube.com/tv#/"
    }

    private fun showContinueWatchingNotification(playerStatus: MprisPlayer) {
        if (playerStatus.playStartTime + 5000 > SystemClock.elapsedRealtime()) {
            // Playback was too short
            return
        }
        ThreadHelper.runOnNewThread {
            Thread.sleep(500)
            if (playerStatus.isPlaying) {
                // Pause was too short. Probably just the gap between songs
                return@runOnNewThread
            }
            val httpUrl = playerStatus.getHttpUrl()
            if (preferences.getBoolean(context.getString(R.string.mpris_keepwatching_key), true) && httpUrl != null) {
                try {
                    val transformedUrl = httpUrl
                        .let { VideoUrlsHelper.convertToAndFromYoutubeTvLinks(it) }
                        .let { VideoUrlsHelper.formatUriWithSeek(it, playerStatus.position) }
                        .toUri()
                    val browserIntent = Intent(Intent.ACTION_VIEW, transformedUrl)
                    val pendingIntent = PendingIntent.getActivity(context, 0, browserIntent, PendingIntent.FLAG_IMMUTABLE)

                    Handler(Looper.getMainLooper()).post {
                        val notificationManager = context.getSystemService<NotificationManager>()!!
                        val builder = NotificationCompat.Builder(context, NotificationHelper.Channels.CONTINUEWATCHING)
                            .setContentTitle(context.resources.getString(R.string.kde_connect))
                            .setSmallIcon(R.drawable.ic_play_white)
                            .setTimeoutAfter(3000)
                            .setContentIntent(pendingIntent)
                            .setContentText(context.resources.getString(R.string.mpris_keepwatching) + " " + playerStatus.title)
                        try {
                            notificationManager.notify(CONTINUE_WATCHING_NOTIFICATION_ID, builder.build())
                        } catch (e: IllegalStateException) {
                            Log.e(TAG, "Failed to post continue watching notification", e)
                        }
                    }
                } catch (e: MalformedURLException) {
                    e.printStackTrace()
                }
            }
        }
    }

    override val supportedPacketTypes: Array<String> = arrayOf(PACKET_TYPE_MPRIS)

    override val outgoingPacketTypes: Array<String> = arrayOf(PACKET_TYPE_MPRIS_REQUEST)

    fun setPlayerStatusUpdatedHandler(id: String, callback: () -> Unit) {
        playerStatusUpdated[id] = callback
        callback()
    }

    fun removePlayerStatusUpdatedHandler(id: String) {
        playerStatusUpdated.remove(id)
    }

    fun notifyPlayerStatusUpdated() {
        for ((key, callback) in playerStatusUpdated) {
            try {
                callback()
            } catch(e: Exception) {
                Log.e(TAG, "Exception", e)
                playerStatusUpdated.remove(key)
            }
        }
    }

    fun setPlayerListUpdatedHandler(id: String, callback: () -> Unit) {
        playerListUpdated[id] = callback
        callback()
    }

    fun removePlayerListUpdatedHandler(id: String) {
        playerListUpdated.remove(id)
    }

    fun notifyPlayerListUpdated() {
        for ((key, callback) in playerListUpdated) {
            try {
                callback()
            } catch(e: Exception) {
                Log.e(TAG, "Exception", e)
                playerListUpdated.remove(key)
            }
        }
    }

    val playerList: List<String>
        get() = players.keys.sortedWith(compareBy({ it == fallbackPlayer }, { it }))

    fun getPlayerStatus(player: String?): MprisPlayer? = player?.let { players[it] }

    fun getEmptyPlayer(): MprisPlayer = MprisPlayer()

    val playingPlayer: MprisPlayer?
        /**
         * Returns a playing mpris player if any exist
         *
         * @return null if no players are playing, a playing player otherwise
         */
        get() = players.values.filter(MprisPlayer::isPlaying).minByOrNull { it.playerName == fallbackPlayer }

    fun hasPlayer(player: MprisPlayer): Boolean = players.containsValue(player)

    private fun requestPlayerList() {
        val np = NetworkPacket(PACKET_TYPE_MPRIS_REQUEST).apply {
            this["requestPlayerList"] = true
        }
        device.sendPacket(np)
    }

    private fun requestPlayerStatus(player: String) {
        val np = NetworkPacket(PACKET_TYPE_MPRIS_REQUEST).apply {
            this["player"] = player
            this["requestNowPlaying"] = true
            this["requestVolume"] = true
        }
        device.sendPacket(np)
    }

    fun fetchedAlbumArt(url: String, albumArt: Bitmap) {
        val matchingPlayers = players.values.filter { player -> url == player.albumArtUrl }
        if (matchingPlayers.isNotEmpty()) {
            for (player in matchingPlayers) {
                player.fetchedAlbumArt = url to albumArt
            }
            notifyPlayerStatusUpdated()
        }
    }

    fun askTransferAlbumArt(url: String, playerName: String?): Boolean {
        // First check if the remote supports transferring album art
        if (!supportAlbumArtPayload) return false
        if (url.isEmpty()) return false

        val player = getPlayerStatus(playerName) ?: return false

        if (player.albumArtUrl == url) {
            val np = NetworkPacket(PACKET_TYPE_MPRIS_REQUEST)
            np["player"] = player.playerName
            np["albumArtUrl"] = url
            device.sendPacket(np)
            return true
        }
        return false
    }

    override val optionalPermissions: Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        arrayOf(Manifest.permission.POST_NOTIFICATIONS)
    } else {
        arrayOf()
    }

    override val optionalPermissionExplanation: Int = R.string.mpris_notifications_explanation

    companion object {
        private const val TAG = "MprisPlugin"
        private const val PACKET_TYPE_MPRIS = "kdeconnect.mpris"
        private const val PACKET_TYPE_MPRIS_REQUEST = "kdeconnect.mpris.request"
        private const val CONTINUE_WATCHING_NOTIFICATION_ID =
            0xea94d2f7.toInt() // echo MprisContinueWatching | md5sum | head -c 8
    }
}
