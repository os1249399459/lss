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

        binding.moreButton.setOnClickListener {
            val open = binding.advancedPanel.visibility != android.view.View.VISIBLE
            binding.advancedPanel.visibility =
                if (open) android.view.View.VISIBLE else android.view.View.GONE
            binding.moreButton.setText(
                if (open) R.string.less_options else R.string.more_options
            )
        }

        binding.enableButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.singleButton.setOnClickListener {
            withService { it.captureOnce { bmp ->
                show(bmp, getString(R.string.captured_single))
            } }
        }

        binding.scrollingButton.setOnClickListener {
            withService { svc ->
                toast(R.string.capturing)
                svc.captureScrolling(maxFrames = MAX_FRAMES) { bmp ->
                    show(bmp, getString(R.string.captured_stitched))
                }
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
        binding.resultInfo.text = getString(R.string.result_info, bmp.width, bmp.height)
        binding.resultCard.visibility = android.view.View.VISIBLE
        toast(getString(R.string.captured_what, what, bmp.width, bmp.height))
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
        updateStatus()
    }

    private fun updateStatus() {
        val on = ScrollCaptureService.isRunning
        binding.status.setText(if (on) R.string.status_on else R.string.status_off)
        binding.status.setCompoundDrawablesWithIntrinsicBounds(
            if (on) android.R.drawable.ic_dialog_info else android.R.drawable.ic_dialog_alert,
            0, 0, 0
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
