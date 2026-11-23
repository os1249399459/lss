package dev.longshot

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import dev.longshot.databinding.ActivityMainBinding

/**
 * Small harness around [ScrollCaptureService]. Derived from the MIT reference
 * (dev.garregusev.scrollcapture, Copyright (c) 2026 Igor), with the addition of
 * saving the stitched result to the gallery.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var result: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.demoText.text = buildString {
            for (i in 1..60) appendLine("Line %02d — scrollable demo content".format(i))
        }

        binding.enableButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.singleButton.setOnClickListener {
            withService { it.captureOnce { bmp -> show(bmp, "single frame") } }
        }

        binding.scrollingButton.setOnClickListener {
            withService { svc ->
                toast(R.string.capturing)
                svc.captureScrolling(maxFrames = MAX_FRAMES) { bmp -> show(bmp, "stitched") }
            }
        }

        // Leave the app within 5 s; the service then captures the foreground
        // content and saves it to the gallery, reporting via Toast.
        binding.delayedButton.setOnClickListener {
            withService { it.captureScrollingAndSave(DELAY_MS, MAX_FRAMES) }
            toast(getString(R.string.delayed_hint, DELAY_MS / 1000))
        }

        binding.saveButton.setOnClickListener {
            val bmp = result ?: return@setOnClickListener toast(R.string.no_result)
            save(bmp)
        }

        askNotificationPermission()
    }

    private fun askNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    private fun withService(use: (ScrollCaptureService) -> Unit) {
        val svc = ScrollCaptureService.instance
        if (svc == null) toast(R.string.status_off) else use(svc)
    }

    private fun show(bmp: Bitmap?, what: String) {
        if (bmp == null) return toast(R.string.capture_failed)
        result?.recycle()
        result = bmp
        binding.preview.setImageBitmap(bmp)
        toast("$what: ${bmp.width}×${bmp.height}")
    }

    private fun save(bmp: Bitmap) {
        val uri = GallerySaver.save(this, bmp)
        if (uri != null) {
            toast(R.string.saved)
            CaptureNotifier.done(this, bmp.width, bmp.height, uri)
        } else {
            toast(R.string.save_failed)
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    private fun toast(resId: Int) = Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()

    override fun onResume() {
        super.onResume()
        binding.status.setText(
            if (ScrollCaptureService.isRunning) R.string.status_on else R.string.status_off
        )
    }

    override fun onDestroy() {
        result?.recycle()
        result = null
        super.onDestroy()
    }

    companion object {
        private const val MAX_FRAMES = 30
        private const val DELAY_MS = 5000L
    }
}
