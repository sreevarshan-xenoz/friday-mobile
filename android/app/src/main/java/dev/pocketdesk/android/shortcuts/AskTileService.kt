package dev.pocketdesk.android.shortcuts

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.pocketdesk.android.HostStore
import dev.pocketdesk.android.R
import dev.pocketdesk.android.ask.AskFridayActivity

/**
 * Quick Settings tile: ask FRIDAY on the last computer from the shade, with
 * no app open. A tap opens the Ask FRIDAY chat, where the answer comes back. With no
 * computer saved, the subtitle says so and a tap opens the app to add one.
 */
class AskTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        val host = HostStore.lastHost(this)
        tile.label = getString(R.string.ask_friday_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = host?.let { HostStore.shownName(this, it.address) } ?: getString(R.string.tile_no_computer)
        }
        tile.state = Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val go = {
            val host = HostStore.lastHost(this)
            val intent = if (host == null) {
                Shortcuts.connectLast(this)
            } else {
                Intent(this, AskFridayActivity::class.java)
                    .putExtra(AskFridayActivity.EXTRA_ADDRESS, host.address)
                    .putExtra(AskFridayActivity.EXTRA_PORT, host.controlPort)
            }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startActivityAndCollapse(
                    PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT),
                )
            } else {
                @Suppress("DEPRECATION")
                @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
                startActivityAndCollapse(intent)
            }
        }
        // Behind the phone's lock, as the other tiles' actions are.
        if (isLocked) unlockAndRun(go) else go()
    }
}
