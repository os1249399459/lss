package dev.longshot

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import dev.longshot.databinding.ActivityMainBinding
import java.io.OutputStream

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
        val values = android.content.ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "longshot_${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/LongShot")
        }
        val uri: Uri? = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri == null) return toast(R.string.save_failed)
        var out: OutputStream? = null
        try {
            out = contentResolver.openOutputStream(uri)
            if (out == null) return toast(R.string.save_failed)
            if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) return toast(R.string.save_failed)
            toast(R.string.saved)
        } catch (e: Exception) {
            toast(R.string.save_failed)
        } finally {
            out?.close()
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
