/*
 * SPDX-FileCopyrightText: 2023 Albert Vaca Cintora <albertvaka@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.mpris

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.SeekBar.OnSeekBarChangeListener
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.net.toUri
import androidx.core.view.MenuProvider
import androidx.lifecycle.Lifecycle
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.base.BaseFragment
import org.kde.kdeconnect.helpers.DEFAULT_MAX_VOLUME
import org.kde.kdeconnect.helpers.DEFAULT_VOLUME_STEP
import org.kde.kdeconnect.helpers.VideoUrlsHelper
import org.kde.kdeconnect.helpers.calculateNewVolume
import org.kde.kdeconnect.plugins.mpris.MprisActivity.Companion.MENU_OPEN_URL
import org.kde.kdeconnect.plugins.mpris.MprisPlugin.MprisPlayer
import org.kde.kdeconnect_tp.R
import org.kde.kdeconnect_tp.databinding.MprisControlBinding
import org.kde.kdeconnect_tp.databinding.MprisNowPlayingBinding
import java.net.MalformedURLException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private typealias MprisPlayerCallback = (MprisPlayer) -> Unit

class MprisNowPlayingFragment : BaseFragment<MprisNowPlayingBinding>(), VolumeKeyListener {
    private val mprisControlBinding: MprisControlBinding get() = binding.mprisControl
    private lateinit var plugin: MprisPlugin

    private val positionSeekUpdateHandler = Handler(Looper.getMainLooper())
    private val positionSeekUpdateRunnable = object : Runnable {
        override fun run() {
            if (!hasBinding) return // View was already destroyed

            targetPlayer?.let {
                mprisControlBinding.positionSeek.progress = it.position.toInt()
            }
            positionSeekUpdateHandler.removeCallbacks(this)
            positionSeekUpdateHandler.postDelayed(this, 1000)
        }
    }

    private var targetPlayerName = ""
    private var targetPlayer: MprisPlayer? = null
    private var showRemainingTime = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showRemainingTime = savedInstanceState?.getBoolean("showRemainingTime") ?: false
    }

    override fun onInflateBinding(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): MprisNowPlayingBinding {
        return MprisNowPlayingBinding.inflate(inflater, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val activityIntent = requireActivity().intent

        val stringExtra = activityIntent.getStringExtra(MprisActivity.EXTRA_PLAYER)
        if (stringExtra != null) {
            activityIntent.removeExtra("player")
        }
        targetPlayerName = stringExtra
            ?: savedInstanceState?.getString("targetPlayer")
            ?: "".also {
                Log.i("MprisNowPlayingFragment", "No `targetPlayer` specified in savedInstanceState")
            }

        val deviceId = requireArguments().getString(EXTRA_DEVICE_ID)!!
        val device = KdeConnect.getInstance().getDevice(deviceId)
        setActionBarText(getString(R.string.open_mpris_controls), device?.name)
        plugin = device?.getPlugin<MprisPlugin>() ?: run {
            requireActivity().finish()
            return
        }
        targetPlayer = plugin.getPlayerStatus(targetPlayerName)
        registerPluginHandlers()

        // Despite being a number, mpris_time_key is a ListPreference, which are always stored as String
        val intervalTimeStr = plugin.preferences.getString(getString(R.string.mpris_time_key), null)
            ?: getString(R.string.mpris_time_default)
        val intervalTime = intervalTimeStr.toInt()

        performActionOnClick(mprisControlBinding.loopButton) { p: MprisPlayer ->
            when (p.loopStatus) {
                "None" -> p.sendSetLoopStatus("Track")
                "Track" -> p.sendSetLoopStatus("Playlist")
                "Playlist" -> p.sendSetLoopStatus("None")
            }
        }

        performActionOnClick(mprisControlBinding.playButton, MprisPlayer::sendPlayPause)

        performActionOnClick(
            mprisControlBinding.shuffleButton
        ) { p -> p.sendSetShuffle(!p.shuffle) }

        performActionOnClick(mprisControlBinding.prevButton, MprisPlayer::sendPrevious)

        performActionOnClick(
            mprisControlBinding.rewButton
        ) { p -> p.sendSeek(intervalTime * -1) }

        performActionOnClick(
            mprisControlBinding.ffButton
        ) { p -> p.sendSeek(intervalTime) }

        performActionOnClick(mprisControlBinding.nextButton, MprisPlayer::sendNext)

        performActionOnClick(mprisControlBinding.stopButton, MprisPlayer::sendStop)

        mprisControlBinding.volumeSeek.setOnSeekBarChangeListener(object : OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, isFromUser: Boolean) {
                if (isFromUser) targetPlayer?.sendSetVolume(seekBar.progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {}

            override fun onStopTrackingTouch(seekBar: SeekBar) {}
        })

        positionSeekUpdateHandler.postDelayed(positionSeekUpdateRunnable, 200)

        mprisControlBinding.timeTextview.setOnClickListener {
            showRemainingTime = !showRemainingTime
            updateTimeViews()
        }

        mprisControlBinding.positionSeek.setOnSeekBarChangeListener(object : OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, byUser: Boolean) {
                mprisControlBinding.progressTextview.text = durationToProgress(progress.milliseconds)
                if (showRemainingTime) {
                    val remaining = ((targetPlayer?.length ?: 0) - progress).coerceAtLeast(0)
                    mprisControlBinding.timeTextview.text = remainingToProgress(remaining.milliseconds)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                positionSeekUpdateHandler.removeCallbacks(positionSeekUpdateRunnable)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                targetPlayer?.sendSetPosition(seekBar.progress)
                positionSeekUpdateHandler.postDelayed(positionSeekUpdateRunnable, 200)
            }
        })

        mprisControlBinding.nowPlayingTextview.isSelected = true

        addOpenUrlMenuProvider()
    }

    override fun onResume() {
        super.onResume()
        if (::plugin.isInitialized) {
            plugin.isControlActivityVisible = true
        }
    }

    override fun onPause() {
        if (::plugin.isInitialized) {
            plugin.isControlActivityVisible = false
        }
        super.onPause()
    }

    override fun onDestroyView() {
        positionSeekUpdateHandler.removeCallbacks(positionSeekUpdateRunnable)
        unregisterPluginHandlers()
        mprisControlBinding.playerSpinner.adapter = null
        super.onDestroyView()
    }

    private fun unregisterPluginHandlers() {
        if (::plugin.isInitialized) {
            plugin.removePlayerListUpdatedHandler("activity")
            plugin.removePlayerStatusUpdatedHandler("activity")
        }
    }

    private fun registerPluginHandlers() {
        plugin.setPlayerStatusUpdatedHandler("activity") {
            val activity = activity ?: return@setPlayerStatusUpdatedHandler
            activity.runOnUiThread {
                updatePlayerStatus(plugin)
            }
        }
        plugin.setPlayerListUpdatedHandler("activity") {
            val activity = activity ?: return@setPlayerListUpdatedHandler
            activity.runOnUiThread {
                if (!hasBinding) return@runOnUiThread
                val playerList = plugin.playerList
                val adapter = ArrayAdapter(
                    activity,
                    android.R.layout.simple_spinner_item,
                    playerList.toTypedArray()
                )

                adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)

                mprisControlBinding.playerSpinner.adapter = adapter

                if (playerList.isEmpty()) {
                    mprisControlBinding.noPlayers.visibility = View.VISIBLE
                    mprisControlBinding.playerSpinner.visibility = View.GONE
                    mprisControlBinding.nowPlayingTextview.text = ""
                } else {
                    mprisControlBinding.noPlayers.visibility = View.GONE
                    mprisControlBinding.playerSpinner.visibility = View.VISIBLE
                }

                mprisControlBinding.playerSpinner.onItemSelectedListener =
                    object : AdapterView.OnItemSelectedListener {
                        override fun onItemSelected(arg0: AdapterView<*>?, arg1: View?, pos: Int, id: Long) {

                            if (pos >= playerList.size) return

                            val player = playerList[pos]
                            if (player == targetPlayer?.playerName) {
                                return  //Player hasn't actually changed
                            }
                            targetPlayer = plugin.getPlayerStatus(player)?.also {
                                targetPlayerName = it.playerName
                            }

                            updatePlayerStatus(plugin)

                            if (targetPlayer?.isPlaying == true) {
                                MprisMediaSession.instance.playerSelected(targetPlayer)
                            }
                        }

                        override fun onNothingSelected(arg0: AdapterView<*>?) {
                            targetPlayer = null
                        }
                    }

                if (targetPlayer == null) {
                    //If no player is selected, try to select a playing player
                    targetPlayer = plugin.playingPlayer
                }
                //Try to select the specified player
                targetPlayer?.let {
                    val targetIndex = adapter.getPosition(it.playerName)
                    if (targetIndex >= 0) {
                        mprisControlBinding.playerSpinner.setSelection(targetIndex)
                    } else {
                        targetPlayer = null
                    }
                }
                //If no player selected, select the first one (if any)
                if (targetPlayer == null && playerList.isNotEmpty()) {
                    targetPlayer = plugin.getPlayerStatus(playerList[0])
                    mprisControlBinding.playerSpinner.setSelection(0)
                }
                updatePlayerStatus(plugin)
            }
        }
    }

    private inline fun performActionOnClick(v: View, crossinline l: MprisPlayerCallback) {
        v.setOnClickListener {
            val targetPlayer = targetPlayer ?: return@setOnClickListener
            l(targetPlayer)
        }
    }

    private fun updatePlayerStatus(plugin: MprisPlugin) {
        if (!hasBinding) {
            // View was already destroyed (or not created yet). We will crash if we try to do anything here.
            return
        }
        val activity = requireActivity()

        var playerStatus = targetPlayer
        if (playerStatus == null) {
            //No player with that name found, just display "empty" data
            playerStatus = plugin.getEmptyPlayer()
        }

        val song = if (playerStatus.artist.isEmpty()) {
            playerStatus.title
        } else {
            "${playerStatus.title} - ${playerStatus.artist}"
        }
        if (mprisControlBinding.nowPlayingTextview.text.toString() != song) {
            mprisControlBinding.nowPlayingTextview.text = song
        }

        val albumArt = playerStatus.getAlbumArt()
        if (albumArt == null) {
            val drawable = ContextCompat.getDrawable(activity, R.drawable.ic_album_art_placeholder)!!
            binding.albumArt.setImageDrawable(DrawableCompat.wrap(drawable))
        } else {
            binding.albumArt.setImageBitmap(albumArt)
        }

        if (playerStatus.isSeekAllowed) {
            mprisControlBinding.positionSeek.max = playerStatus.length.toInt()
            mprisControlBinding.positionSeek.progress = playerStatus.position.toInt()
            updateTimeViews()
            mprisControlBinding.progressSlider.visibility = View.VISIBLE
        } else {
            mprisControlBinding.progressSlider.visibility = View.GONE
        }

        val volume = playerStatus.volume
        mprisControlBinding.volumeSeek.progress = volume
        if (!playerStatus.isSetVolumeAllowed) {
            mprisControlBinding.volumeSeek.isEnabled = false
        }
        val isPlaying = playerStatus.isPlaying
        if (isPlaying) {
            mprisControlBinding.playButton.setIconResource(R.drawable.ic_pause_black)
            mprisControlBinding.playButton.isEnabled = playerStatus.isPauseAllowed
        } else {
            mprisControlBinding.playButton.setIconResource(R.drawable.ic_play_black)
            mprisControlBinding.playButton.isEnabled = playerStatus.isPlayAllowed
        }

        mprisControlBinding.stopButton.visibility = if (playerStatus.isStopAllowed) {
            View.VISIBLE
        } else {
            View.GONE
        }

        val loopStatus = playerStatus.loopStatus
        when (loopStatus) {
            "None" -> mprisControlBinding.loopButton.setIconResource(R.drawable.ic_loop_none_black)
            "Track" -> mprisControlBinding.loopButton.setIconResource(R.drawable.ic_loop_track_black)
            "Playlist" -> mprisControlBinding.loopButton.setIconResource(R.drawable.ic_loop_playlist_black)
        }
        val shuffle = playerStatus.shuffle
        if (shuffle) {
            mprisControlBinding.shuffleButton.setIconResource(R.drawable.ic_shuffle_on_black)
        } else {
            mprisControlBinding.shuffleButton.setIconResource(R.drawable.ic_shuffle_off_black)
        }

        mprisControlBinding.loopButton.visibility = if (playerStatus.isLoopStatusAllowed) View.VISIBLE else View.GONE
        mprisControlBinding.shuffleButton.visibility = if (playerStatus.isShuffleAllowed) View.VISIBLE else View.GONE
        mprisControlBinding.volumeLayout.visibility =
            if (playerStatus.isSetVolumeAllowed) View.VISIBLE else View.GONE
        mprisControlBinding.rewButton.visibility = if (playerStatus.isSeekAllowed) View.VISIBLE else View.GONE
        mprisControlBinding.ffButton.visibility =
            if (playerStatus.isSeekAllowed) View.VISIBLE else View.GONE

        activity.invalidateOptionsMenu()

        //Show and hide previous/next buttons simultaneously
        if (playerStatus.isGoPreviousAllowed || playerStatus.isGoNextAllowed) {
            mprisControlBinding.prevButton.visibility = View.VISIBLE
            mprisControlBinding.prevButton.isEnabled = playerStatus.isGoPreviousAllowed
            mprisControlBinding.nextButton.visibility = View.VISIBLE
            mprisControlBinding.nextButton.isEnabled = playerStatus.isGoNextAllowed
        } else {
            mprisControlBinding.prevButton.visibility = View.GONE
            mprisControlBinding.nextButton.visibility = View.GONE
        }
    }

    private fun updateTimeViews() {
        val player = targetPlayer ?: return
        val currentPosition = mprisControlBinding.positionSeek.progress.toLong()
        mprisControlBinding.progressTextview.text = durationToProgress(currentPosition.milliseconds)
        if (showRemainingTime) {
            val remaining = (player.length - currentPosition).coerceAtLeast(0)
            mprisControlBinding.timeTextview.text = remainingToProgress(remaining.milliseconds)
        } else {
            mprisControlBinding.timeTextview.text = durationToProgress(player.length.milliseconds)
        }
    }

    /**
     * Change current volume with provided step.
     *
     * @param step step size volume change
     */
    private fun updateVolume(step: Int) {
        val targetPlayer = targetPlayer ?: return

        val newVolume = calculateNewVolume(targetPlayer.volume, DEFAULT_MAX_VOLUME, step)

        if (targetPlayer.volume != newVolume) {
            targetPlayer.sendSetVolume(newVolume)
        }
    }

    private fun addOpenUrlMenuProvider() {
        activity?.addMenuProvider(object : MenuProvider {
            override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                menu.add(0, MENU_OPEN_URL, Menu.NONE, R.string.mpris_open_url)
            }

            override fun onPrepareMenu(menu: Menu) {
                menu.findItem(MENU_OPEN_URL).isVisible = !targetPlayer?.getHttpUrl().isNullOrEmpty()
            }

            override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
                val targetPlayer = targetPlayer
                if (targetPlayer != null && menuItem.itemId == MENU_OPEN_URL) {
                    try {
                        val httpUrl = targetPlayer.getHttpUrl() ?: return false
                        val transformedUrl = httpUrl
                            .let { VideoUrlsHelper.convertToAndFromYoutubeTvLinks(it) }
                            .let { VideoUrlsHelper.formatUriWithSeek(it, targetPlayer.position) }
                            .toUri()
                        val browserIntent = Intent(Intent.ACTION_VIEW, transformedUrl)
                        startActivity(browserIntent)
                        targetPlayer.sendPause()
                        return true
                    } catch (e: MalformedURLException) {
                        e.printStackTrace()
                        Toast.makeText(requireContext(), getString(R.string.cant_open_url), Toast.LENGTH_LONG).show()
                    } catch (e: ActivityNotFoundException) {
                        e.printStackTrace()
                        Toast.makeText(requireContext(), getString(R.string.cant_open_url), Toast.LENGTH_LONG).show()
                    }
                }
                return false
            }
        }, viewLifecycleOwner, Lifecycle.State.RESUMED)
    }

    override fun onVolumeUp() {
        updateVolume(DEFAULT_VOLUME_STEP)
    }

    override fun onVolumeDown() {
        updateVolume(-DEFAULT_VOLUME_STEP)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("showRemainingTime", showRemainingTime)
        if (targetPlayer != null) {
            outState.putString("targetPlayer", targetPlayerName)
        }
    }

    companion object {
        const val EXTRA_DEVICE_ID: String = "deviceId"

        fun newInstance(deviceId: String): MprisNowPlayingFragment {
            return MprisNowPlayingFragment().apply {
                arguments = Bundle().apply {
                    putString(EXTRA_DEVICE_ID, deviceId)
                }
            }
        }

        private fun remainingToProgress(remaining: Duration): String = "-" + durationToProgress(remaining)

        private fun durationToProgress(duration: Duration): String = buildString {
            val length = duration.inWholeSeconds
            var minutes = length / 60
            if (minutes >= 60) {
                val hours = minutes / 60
                minutes %= 60
                append(hours)
                append(':')
                if (minutes < 10) append('0')
            }
            append(minutes)
            append(':')
            val seconds = (length % 60)
            if (seconds < 10) append('0') // needed to show length properly (eg 4:05 instead of 4:5)

            append(seconds)
        }
    }
}
