package dev.longshot

import dev.longshot.R
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat

/**
 * Progress + result notifications. This is what makes a 20-second capture
 * feel controlled instead of blind: the user always knows which frame it is,
 * can cancel, and can open the saved image with one tap.
 */
object CaptureNotifier {
    private const val CHANNEL = "longshot.capture"
    private const val ID = 1001

    fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = ctx.getSystemService(NotificationManager::class.java) ?: return
            if (mgr.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel(
                    CHANNEL,
                    ctx.getString(R.string.notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                )
                    .apply {
                        description = ctx.getString(R.string.notif_channel_desc)
                        setSound(null, null)
                        enableVibration(false)
                    }
                    .let { mgr.createNotificationChannel(it) }
            }
        }
    }

    fun progress(ctx: Context, frame: Int, max: Int) {
        ensureChannel(ctx)
        val cancel = PendingIntent.getService(
            ctx, 2,
            Intent(ctx, ScrollCaptureService::class.java).setAction(ScrollCaptureService.ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        notify(
            ctx,
            NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(ctx.getString(R.string.notif_capturing_title))
                .setContentText(ctx.getString(R.string.notif_capturing_text, frame, max))
                .setOngoing(true)
                .setProgress(max, frame, false)
                .addAction(android.R.drawable.ic_delete, ctx.getString(R.string.notif_cancel), cancel)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
        )
    }

    fun done(ctx: Context, width: Int, height: Int, uri: Uri?) {
        ensureChannel(ctx)
        val open: PendingIntent? = if (uri != null) {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "image/png")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            PendingIntent.getActivity(
                ctx, 3, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        } else null
        notify(
            ctx,
            NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(ctx.getString(R.string.notif_saved_title))
                .setContentText("${width}×${height} · tap to open")
                .setAutoCancel(true)
                .apply { if (open != null) setContentIntent(open) }
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()
        )
    }

    fun failed(ctx: Context, reason: String) {
        ensureChannel(ctx)
        notify(
            ctx,
            NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(ctx.getString(R.string.notif_failed_title))
                .setContentText(reason)
                .setAutoCancel(true)
                .build()
        )
    }

    fun clear(ctx: Context) {
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancel(ID)
    }

    private fun notify(ctx: Context, n: android.app.Notification) {
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.notify(ID, n)
    }
}
