package com.lyon.rhythmictouch.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.lyon.rhythmictouch.R
import com.lyon.rhythmictouch.RhythmicConstants
import com.lyon.rhythmictouch.config.ConfigStore
import com.lyon.rhythmictouch.config.ProfileStore

/**
 * Quick-settings tile: shows/toggles the module, and while the panel is open shows the currently
 * playing app plus the active vibration profile. Long-press is handled by the system through
 * MainActivity's `QS_TILE_PREFERENCES` intent-filter.
 */
class RhythmicTileService : TileService() {

    private val configStore by lazy { ConfigStore(applicationContext) }
    private val profileStore by lazy { ProfileStore(applicationContext) }

    @Volatile
    private var currentAppPkg: String? = null

    private var receiver: BroadcastReceiver? = null

    override fun onStartListening() {
        super.onStartListening()
        registerStatusReceiver()
        // Ask the SystemUI engine to keep us informed while the panel is open, without
        // interfering with the monitor screen's observing state.
        sendBroadcast(Intent(RhythmicConstants.ACTION_OBSERVE_START_TILE))
        updateTile()
    }

    override fun onStopListening() {
        unregisterStatusReceiver()
        sendBroadcast(Intent(RhythmicConstants.ACTION_OBSERVE_STOP_TILE))
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val config = configStore.read()
        val next = !config.enabled
        configStore.write(config.copy(enabled = next))
        // Let the SystemUI engine pick up the new value from the ContentProvider.
        sendBroadcast(Intent(RhythmicConstants.ACTION_REFRESH_CONFIG))
        updateTile()
    }

    private fun registerStatusReceiver() {
        if (receiver != null) return
        val filter = IntentFilter().apply {
            addAction(RhythmicConstants.ACTION_LIVE_STATUS)
            addAction(RhythmicConstants.ACTION_REFRESH_CONFIG)
        }
        val recv = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    RhythmicConstants.ACTION_LIVE_STATUS -> {
                        // Read the app directly from the broadcast instead of LiveState, because
                        // two manifest/runtime receivers may be notified in any order.
                        val pkg = intent.getStringExtra(RhythmicConstants.EXTRA_ACTIVE_APP)
                        currentAppPkg = pkg
                        updateTile(pkg)
                    }
                    RhythmicConstants.ACTION_REFRESH_CONFIG -> updateTile()
                }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(recv, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(recv, filter)
            }
            receiver = recv
        } catch (_: Throwable) {}
    }

    private fun unregisterStatusReceiver() {
        try {
            receiver?.let { unregisterReceiver(it) }
        } catch (_: Throwable) {}
        receiver = null
    }

    private fun updateTile(appPkg: String? = currentAppPkg) {
        val tile = qsTile ?: return
        val enabled = configStore.read().enabled

        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.icon = Icon.createWithResource(
            this,
            if (enabled) R.drawable.ic_qs_rhythmic_on else R.drawable.ic_qs_rhythmic_off,
        )
        tile.label = getString(R.string.tile_label)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = buildSubtitle(enabled, appPkg)
        }

        tile.updateTile()
    }

    private fun buildSubtitle(enabled: Boolean, appPkg: String?): String {
        if (!enabled) return getString(R.string.tile_status_off)
        val profileName = try {
            profileStore.getActive().name
        } catch (_: Throwable) {
            getString(R.string.tile_default_profile)
        }
        val appLabel = appPkg?.let { resolveLabel(it) }
        return if (appLabel != null) {
            getString(R.string.tile_subtitle_playing, appLabel, profileName)
        } else {
            getString(R.string.tile_subtitle_idle, profileName)
        }
    }

    private fun resolveLabel(pkg: String): String? = try {
        val pm = packageManager
        val info = pm.getApplicationInfo(pkg, 0)
        pm.getApplicationLabel(info).toString()
    } catch (_: Throwable) {
        null
    }
}
