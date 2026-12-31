/*
 * SPDX-FileCopyrightText: 2023 Dmitry Yudin <dgyudin@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.presenter

import android.content.SharedPreferences
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.format.DateUtils
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import androidx.media.VolumeProviderCompat
import kotlinx.coroutines.delay
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.ui.compose.KdeButton
import org.kde.kdeconnect.ui.compose.KdeDropdownMenuItem
import org.kde.kdeconnect.ui.compose.KdeOverflowMenu
import org.kde.kdeconnect.ui.compose.KdeTheme
import org.kde.kdeconnect.ui.compose.KdeTopAppBar
import org.kde.kdeconnect.ui.compose.components.DeviceDisconnectedOverlay
import org.kde.kdeconnect_tp.R
import kotlin.time.Duration.Companion.milliseconds

private const val VOLUME_UP = 1
private const val VOLUME_DOWN = -1

class PresenterActivity : AppCompatActivity(), SensorEventListener, OnSharedPreferenceChangeListener {

    private val offScreenControlsSupported = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA
    private val mediaSession by lazy {
        if (offScreenControlsSupported) MediaSessionCompat(this, "kdeconnect") else null
    }
    private lateinit var plugin : PresenterPlugin
    private var prefsApplied = false
    private var volumeKeys = false
    private lateinit var prefs: SharedPreferences
    private var sensitivity = 0.03f
    private var zoomControlsVisible by mutableStateOf(false)
    private var timerVisible by mutableStateOf(false)
    private var pointerActive = false

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type == Sensor.TYPE_GYROSCOPE) {
            val xPos = -event.values[2] * sensitivity
            val yPos = -event.values[0] * sensitivity

            plugin.sendPointer(xPos, yPos)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // ignored
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        plugin = KdeConnect.getInstance().getDevicePlugin<PresenterPlugin>(intent.getStringExtra(EXTRA_DEVICE_ID))
            ?: return finish()

        prefs = plugin.preferences
        prefs.registerOnSharedPreferenceChangeListener(this)
        applyPrefs()

        setContent {
            val deviceName by plugin.device.nameFlow.collectAsStateWithLifecycle()
            val isReachable by plugin.device.isReachableFlow.collectAsStateWithLifecycle()
            PresenterScreen(deviceName, isReachable)
        }
        createMediaSession()
    }

    override fun onPause() {
        // The button can still be held when we leave the activity
        stopPointer()
        super.onPause()
    }

    override fun onDestroy() {
        if (::prefs.isInitialized) {
            prefs.unregisterOnSharedPreferenceChangeListener(this)
        }
        mediaSession?.release()
        super.onDestroy()
    }

    private fun startPointer() {
        val sensorManager = getSystemService<SensorManager>() ?: return
        pointerActive = sensorManager.registerListener(
            this,
            sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE),
            SensorManager.SENSOR_DELAY_GAME
        )
    }

    private fun stopPointer() {
        if (!pointerActive) return
        pointerActive = false
        getSystemService<SensorManager>()?.unregisterListener(this)
        plugin.stopPointer()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Only override dispatchKeyEvent if offScreenControls is not supported
        if (offScreenControlsSupported){
            return super.dispatchKeyEvent(event)
        }

        val keyCode = event.keyCode
        val action = event.action
        if (volumeKeys) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && action == KeyEvent.ACTION_UP) {
                plugin.sendPrevious()
            } else if (keyCode == KeyEvent.KEYCODE_VOLUME_UP && action == KeyEvent.ACTION_UP) {
                plugin.sendNext()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun createMediaSession() {
        if (volumeKeys){
            mediaSession?.setPlaybackState(
                PlaybackStateCompat.Builder().setState(PlaybackStateCompat.STATE_PLAYING, 0, 0f).build()
            )
            mediaSession?.setPlaybackToRemote(volumeProvider)
            mediaSession?.setActive(true)
        }
    }

    private val volumeProvider = object : VolumeProviderCompat(VOLUME_CONTROL_RELATIVE, 0, 0) {
        override fun onAdjustVolume(direction: Int) {
            if (direction == VOLUME_UP) {
                plugin.sendNext()
            } else if (direction == VOLUME_DOWN) {
                plugin.sendPrevious()
            }
        }
    }

    override fun onSharedPreferenceChanged(
        sharedPreferences: SharedPreferences?,
        key: String?
    ) {
        if (prefsApplied) prefsApplied = false
    }

    private fun applyPrefs() {
        if (prefsApplied) return

        var scrollSensitivity = prefs.getInt(getString(R.string.pref_presenter_sensitivity), 50)
        scrollSensitivity += 10 // Do not allow near-zero sensitivity
        sensitivity = ((scrollSensitivity / 100f)/10f)*(6f/10f)

        volumeKeys = prefs.getBoolean(getString(R.string.pref_presenter_enable_volume_keys), true)

        prefsApplied = true
    }

    @Preview
    @Composable
    private fun PresenterScreenPreview() {
        PresenterScreen("TestDevice", isReachable = true)
    }

    @Composable
    private fun PresenterScreen(deviceName: String, isReachable: Boolean) {

        val sensorManager = LocalContext.current.getSystemService<SensorManager>()
        val haptics = LocalHapticFeedback.current

        KdeTheme(this) {
            Scaffold(
                modifier = Modifier.safeDrawingPadding(),
                topBar = { PresenterAppBar(deviceName) }
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(it)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    if (volumeKeys) Text(
                        text = stringResource(if (offScreenControlsSupported) R.string.presenter_volume_keys_tip else R.string.presenter_volume_keys_foreground_tip),
                        modifier = Modifier
                            .padding(bottom = 8.dp)
                            .padding(horizontal = 16.dp),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    if (timerVisible) PresentationTimer(onClose = { timerVisible = false })
                    if (zoomControlsVisible) ZoomControls(onClose = { zoomControlsVisible = false })
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .weight(3f),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        KdeButton(
                            onClick = {
                                plugin.sendPrevious()
                                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                            },
                            modifier = Modifier
                                .fillMaxSize()
                                .weight(1f),
                            contentDescription = getString(R.string.mpris_previous),
                            icon = Icons.AutoMirrored.Filled.ArrowBack,
                        )
                        KdeButton(
                            onClick = {
                                plugin.sendNext()
                                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                            },
                            contentDescription = getString(R.string.mpris_next),
                            modifier = Modifier
                                .fillMaxSize()
                                .weight(1f),
                            icon = Icons.AutoMirrored.Filled.ArrowForward,
                        )
                    }
                    if (sensorManager != null) KdeButton(
                        onClick = {},
                        colors = ButtonDefaults.filledTonalButtonColors(),
                        modifier = Modifier
                            .fillMaxSize()
                            .weight(1f)
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false)
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    startPointer()
                                    try {
                                        // Only includes touches that started on this button
                                        do {
                                            val event = awaitPointerEvent()
                                        } while (event.changes.any { it.pressed })
                                        haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                    } finally {
                                        stopPointer()
                                    }
                                }
                            },
                        text = stringResource(R.string.presenter_pointer),
                    )
                }

                DeviceDisconnectedOverlay(isReachable, Modifier.padding(it))
            }
        }
    }

    @Composable
    private fun PresenterAppBar(subTitle: String) {
        KdeTopAppBar(
            title = stringResource(R.string.pref_plugin_presenter),
            subTitle = subTitle,
            navIconOnClick = { onBackPressedDispatcher.onBackPressed() },
            navIconDescription = getString(androidx.appcompat.R.string.abc_action_bar_up_description),
            actions = {
                KdeOverflowMenu { dismiss ->
                    KdeDropdownMenuItem(stringResource(R.string.presenter_fullscreen)) {
                        dismiss()
                        plugin.sendFullscreen()
                    }
                    KdeDropdownMenuItem(stringResource(R.string.presenter_exit)) {
                        dismiss()
                        plugin.sendEsc()
                    }
                    KdeDropdownMenuItem(stringResource(R.string.presenter_show_timer)) {
                        dismiss()
                        timerVisible = true
                    }
                    KdeDropdownMenuItem(stringResource(R.string.presenter_change_zoom)) {
                        dismiss()
                        zoomControlsVisible = true
                    }
                }
            }
        )
    }

    @Composable
    private fun PresentationTimer(onClose: () -> Unit) {
        var elapsedMillis by rememberSaveable { mutableLongStateOf(0L) }
        var running by rememberSaveable { mutableStateOf(false) }

        LaunchedEffect(running) {
            // Count from the clock instead of adding up delays, so the time doesn't drift
            val startedAt = SystemClock.elapsedRealtime() - elapsedMillis
            while (running) {
                elapsedMillis = SystemClock.elapsedRealtime() - startedAt
                delay(200.milliseconds)
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = DateUtils.formatElapsedTime(elapsedMillis / 1000),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.displaySmall,
            )
            IconButton(onClick = { running = !running }) {
                if (running) {
                    Icon(painterResource(R.drawable.ic_pause_black), stringResource(R.string.mpris_pause))
                } else {
                    Icon(Icons.Default.PlayArrow, stringResource(R.string.mpris_play))
                }
            }
            IconButton(onClick = {
                running = false
                elapsedMillis = 0
            }) {
                Icon(Icons.Default.Refresh, stringResource(R.string.presenter_reset_timer))
            }
            IconButton(onClick = onClose) {
                Icon(Icons.Default.Close, stringResource(R.string.close))
            }
        }
    }

    @Composable
    private fun ZoomControls(onClose: () -> Unit) {
        val haptics = LocalHapticFeedback.current
        val zoomOutDescription = stringResource(R.string.presenter_zoom_out)
        val zoomInDescription = stringResource(R.string.presenter_zoom_in)

        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.presenter_zoom),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                )
                IconButton(onClick = onClose) {
                    Icon(Icons.Default.Close, stringResource(R.string.close))
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Button(
                    onClick = {
                        plugin.sendZoomOut()
                        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(72.dp)
                        .semantics { contentDescription = zoomOutDescription },
                    shape = RoundedCornerShape(24.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(),
                ) {
                    Text("−", style = MaterialTheme.typography.displaySmall)
                }
                Button(
                    onClick = {
                        plugin.sendZoomIn()
                        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(72.dp)
                        .semantics { contentDescription = zoomInDescription },
                    shape = RoundedCornerShape(24.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(),
                ) {
                    Text("+", style = MaterialTheme.typography.displaySmall)
                }
            }
        }
    }

    companion object {
        const val EXTRA_DEVICE_ID = "deviceId"
    }
}
