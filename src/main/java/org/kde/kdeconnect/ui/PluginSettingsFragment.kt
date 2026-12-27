/*
 * SPDX-FileCopyrightText: 2018 Erik Duisters <e.duisters1@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.ui

import android.content.Context
import android.os.Bundle
import androidx.preference.PreferenceFragmentCompat
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.plugins.Plugin
import org.kde.kdeconnect.plugins.PluginFactory
import org.kde.kdeconnect_tp.R

open class PluginSettingsFragment : PreferenceFragmentCompat() {
    lateinit var pluginKey: String
        private set
    private lateinit var layouts: IntArray

    protected lateinit var device: Device

    protected lateinit var plugin: Plugin

    protected fun setArguments(pluginKey: String, deviceId: String, vararg settingsLayouts: Int): Bundle {
        val args = Bundle()
        args.putString(ARG_PLUGIN_KEY, pluginKey)
        args.putString(ARG_DEVICE_ID, deviceId)
        args.putIntArray(ARG_LAYOUT, settingsLayouts)
        setArguments(args)
        return args
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val arguments = requireArguments()
        if (!arguments.containsKey(ARG_PLUGIN_KEY)) {
            throw RuntimeException("You must provide a pluginKey by calling setArguments()")
        }
        this.pluginKey = arguments.getString(ARG_PLUGIN_KEY)!!
        this.layouts = arguments.getIntArray(ARG_LAYOUT)!!
        val deviceId = requireArguments().getString(ARG_DEVICE_ID)!!
        // PluginSettingsActivity only creates or restores this fragment when the device and plugin are available
        this.device = KdeConnect.getInstance().getDevice(deviceId)!!
        this.plugin = device.getPluginIncludingWithoutPermissions(pluginKey)!!
        super.onCreate(savedInstanceState)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        // A null name means the app-wide default SharedPreferences, which PreferenceManager uses already
        plugin.sharedPreferencesName?.let { name ->
            val prefsManager = preferenceManager
            prefsManager.setSharedPreferencesName(name)
            prefsManager.setSharedPreferencesMode(Context.MODE_PRIVATE)
        }

        for (layout in layouts) {
            addPreferencesFromResource(layout)
        }
    }

    override fun onResume() {
        super.onResume()

        val info = PluginFactory.getPluginInfo(pluginKey)
        requireActivity().title = getString(R.string.plugin_settings_with_name, info.displayName)
    }

    companion object {
        private const val ARG_PLUGIN_KEY = "plugin_key"
        private const val ARG_LAYOUT = "layout"
        private const val ARG_DEVICE_ID = "device_id"

        fun newInstance(pluginKey: String, deviceId: String, vararg settingsLayout: Int): PluginSettingsFragment {
            val fragment = PluginSettingsFragment()
            fragment.setArguments(pluginKey, deviceId, *settingsLayout)
            return fragment
        }
    }
}
