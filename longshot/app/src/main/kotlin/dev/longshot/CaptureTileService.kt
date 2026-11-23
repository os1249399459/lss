package dev.longshot

import android.annotation.TargetApi
import android.content.Intent
import android.os.Build
import android.service.quicksettings.TileService

/**
 * Quick Settings tile: tap to fire a scrolling capture after a short delay.
 * Tile taps collapse the panel and put the user back on the app underneath,
 * which is exactly the content we want to capture.
 */
@TargetApi(Build.VERSION_CODES.N)
class CaptureTileService : TileService() {
    override fun onClick() {
        super.onClick()
        val svc = ScrollCaptureService.instance
        if (svc != null) {
            svc.captureScrollingAndSave(TILE_DELAY_MS)
        } else {
            // Service not enabled — send the user to its settings.
            startActivity(
                Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    companion object {
        private const val TILE_DELAY_MS = 1200L
    }
}
