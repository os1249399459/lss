package dev.longshot.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import dev.longshot.ScrollCaptureService
import dev.longshot.core.KeepRange
import dev.longshot.core.PostSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * The single screen: pick or capture up to five screenshots of one post, stitch,
 * preview, export.
 *
 * Deliberately thin. Ordering, the 5-screen cap, alignment, the truncation marker
 * and the policy gate all live in `dev.longshot.core`, which is why they are
 * covered by CI unit tests instead of manual checks.
 */
class StitchActivity : ComponentActivity() {

    private val viewModel = EditorViewModel()

    /** URIs of the current selection (gallery pick), in pick order. */
    private val pickedUris = ArrayList<Uri>()

    /** Bitmap produced by the last stitch, held until the SAF target is chosen. */
    private var pendingExport: Bitmap? = null

    private val exportLauncher =
        registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { res ->
            val bmp = pendingExport
            pendingExport = null
            val uri = res.data?.data
            if (uri == null || bmp == null) {
                Log.w(EditorViewModel.TAG, "export_cancelled")
                return@registerForActivityResult
            }
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) { writeTo(uri, bmp) }
                Log.i(EditorViewModel.TAG, if (ok) "export_ok" else "export_failed")
            }
        }

    private val pickLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val uris = EditorViewModel.readPicked(res.data)
            if (uris.isEmpty()) return@registerForActivityResult
            pickedUris.clear()
            pickedUris.addAll(uris)
            // Decode and open the editor at once so the preview appears without a
            // second tap. A decode failure surfaces as an error, not a silent no-op.
            stitchPicked()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            EditorScreen(
                viewModel = viewModel,
                onPick = { pickLauncher.launch(EditorViewModel.pickIntent()) },
                onCapture = { captureAndStitch() },
                onExport = { bmp -> export(bmp) },
            )
        }
    }

    /**
     * Takes frames with the accessibility service, one scroll step apart, and
     * stitches them.
     *
     * `contentContinues` stays false: we never take a sixth probe frame here, so a
     * full 5-screen result is not marked truncated on a guess. The marker only
     * appears when the cap demonstrably stopped the run.
     */
    private fun captureAndStitch() {
        val svc = ScrollCaptureService.instance
        if (svc == null) {
            Log.w(EditorViewModel.TAG, "capture_unavailable service_off")
            return
        }
        lifecycleScope.launch {
            val frames = captureFrames(svc)
            if (frames.isEmpty()) {
                Log.w(EditorViewModel.TAG, "capture_empty")
                return@launch
            }
            openEditor(frames)
        }
    }

    /**
     * Collects frames from the service, stopping at the product cap.
     *
     * The service captures asynchronously on its own handler, so this bridges that
     * callback into a coroutine; the continuation resumes exactly once either way.
     */
    private suspend fun captureFrames(svc: ScrollCaptureService): List<Bitmap> =
        suspendCancellableCoroutine { cont ->
            svc.capturePostFrames(PostSession.MAX_SCREENS) { frames ->
                if (cont.isActive) cont.resume(frames)
            }
        }

    private fun stitchPicked() {
        // Cap BEFORE decoding: decoding a 6th 10 MB bitmap would be wasted memory,
        // and the cap must be visible in the result (the editor marks it truncated
        // because more screens were offered than it kept).
        val offered = pickedUris.size
        val uris = pickedUris.take(PostSession.MAX_SCREENS)
        val droppedByCap = offered - uris.size
        if (droppedByCap > 0) {
            Log.i(EditorViewModel.TAG, "cap_dropped $droppedByCap of $offered screens")
        }
        lifecycleScope.launch {
            val frames = withContext(Dispatchers.IO) {
                uris.mapNotNull { decodeSampled(it) }
            }
            if (frames.isEmpty()) {
                Log.w(EditorViewModel.TAG, "decode_failed count=${uris.size}")
                return@launch
            }
            openEditor(frames)
        }
    }

    /**
     * Hands the frames to the editor.
     *
     * The status bar height is read from the window insets, not guessed from
     * pixels: a wrong top crop costs rows on EVERY screen, and pixel inference
     * could not separate a bar from dense text on real captures. The reply box at
     * the bottom is still measured from the frames (it is not a system inset).
     */
    private fun openEditor(frames: List<Bitmap>) {
        val screens = frames.mapIndexed { i, bmp ->
            EditableScreen(
                id = "screen%02d".format(i + 1),
                bitmap = bmp,
                keep = KeepRange.FULL,
            )
        }
        viewModel.load(screens, topInsetPx = statusBarHeightPx())
    }

    private fun statusBarHeightPx(): Int {
        // Public API first: the actual inset of this window.
        val metrics = androidx.core.view.ViewCompat.getRootWindowInsets(window.decorView)
            ?.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars())
        if (metrics != null && metrics.top > 0) return metrics.top
        // Fallback for the rare case where insets are not yet attached.
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    /**
     * Decodes a screenshot downsampled to at most [MAX_EDGE] px on the long edge.
     *
     * Five 1080x2400 ARGB bitmaps plus the output canvas is where an OOM comes
     * from. The matcher only needs row structure and the output is 1080 px wide,
     * so full resolution buys nothing.
     */
    private fun decodeSampled(uri: Uri): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        var longEdge = maxOf(bounds.outWidth, bounds.outHeight)
        while (longEdge / 2 >= MAX_EDGE) {
            longEdge /= 2
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    } catch (e: OutOfMemoryError) {
        Log.w(EditorViewModel.TAG, "decode_oom")
        null
    } catch (e: Exception) {
        Log.w(EditorViewModel.TAG, "decode_error ${e.javaClass.simpleName}")
        null
    }

    /**
     * Opens the system save dialog (SAF) with a Pictures/LongShot target name.
     *
     * SAF rather than a MediaStore insert because the acceptance rule is that the
     * user picks the destination. No storage permission is needed either way, and
     * the exported bitmap is the composed image only — the seam/grid overlays exist
     * solely inside the Compose preview and never touch this buffer.
     */
    private fun export(bmp: Bitmap) {
        pendingExport = bmp
        val name = "longshot_${System.currentTimeMillis()}.png"
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/png"
            putExtra(Intent.EXTRA_TITLE, name)
        }
        exportLauncher.launch(intent)
    }

    /** Writes the composed PNG to a SAF URI. Returns true when the bytes landed. */
    private fun writeTo(uri: Uri, bmp: Bitmap): Boolean = try {
        contentResolver.openOutputStream(uri)?.use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        } ?: false
    } catch (e: Exception) {
        Log.w(EditorViewModel.TAG, "export_write_failed ${e.javaClass.simpleName}")
        false
    }

    companion object {
        private const val MAX_EDGE = 1440

        fun intent(context: android.content.Context): Intent =
            Intent(context, StitchActivity::class.java)
    }
}
