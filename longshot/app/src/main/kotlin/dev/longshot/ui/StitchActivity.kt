// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.ui

import android.content.Intent
import android.media.MediaScannerConnection
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import dev.longshot.R
import dev.longshot.core.DecodeBudget
import dev.longshot.core.KeepRange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
                toast(R.string.export_cancelled)
                return@registerForActivityResult
            }
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) { writeTo(uri, bmp) }
                if (!ok) {
                    Log.w(EditorViewModel.TAG, "export_failed")
                    toast(R.string.export_failed)
                    return@launch
                }
                // writeTo returned only after the OutputStream was closed, so the
                // bytes are on disk before the scanner is asked to index them.
                // The success prompt is emitted by the scanner's own callback, not
                // here: telling the user "saved to gallery" before the index exists
                // is exactly the lie this task is fixing.
                publishToGallery(uri)
            }
        }

    /**
     * P10.1: the AndroidX system photo picker, not a custom gallery.
     *
     * `PickMultipleVisualMedia` is backed by the platform photo picker (and the
     * Play-services backport on older devices), so it needs NO storage permission:
     * the user grants access to the specific images they tap and nothing else. The
     * min/max counts are declared on the contract so the picker owns the 2-5 rule
     * and the user cannot return a session that is already unusable.
     *
     * The previous implementation launched ACTION_OPEN_DOCUMENT, which is the
     * document browser ("Files"), not the photo picker, and on some devices is
     * redirected to a picker that returns no result at all.
     */
    private val pickLauncher =
        registerForActivityResult(
            ActivityResultContracts.PickMultipleVisualMedia(EditorViewModel.MAX_PICKS),
        ) { uris: List<Uri> ->
            if (uris.isEmpty()) return@registerForActivityResult
            if (uris.size < EditorViewModel.MIN_PICKS) {
                // The contract's max is exact but its min is a documented hint some
                // pickers ignore, so the floor is enforced here. Nothing was stitched,
                // so no session is left half-built.
                Log.w(
                    EditorViewModel.TAG,
                    "pick_too_few count=${uris.size} min=${EditorViewModel.MIN_PICKS}",
                )
                // P10.1.1: a real message, not the picker's own label. The old
                // `pick_screenshots` reuse told the user nothing about why nothing
                // happened; this states the minimum they must pick.
                toast(R.string.pick_too_few)
                return@registerForActivityResult
            }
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
                onPick = { pickLauncher.launch(pickVisualMediaImageOnly()) },
                onExport = { bmp -> export(bmp) },
                // Same picker, but the dialog has already cleared the dead session,
                // so cancelling the picker lands on an empty editor instead of the
                // five screens whose seam just failed.
                onReselect = {
                    pickedUris.clear()
                    pickLauncher.launch(pickVisualMediaImageOnly())
                },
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
    private fun stitchPicked() {
        // Read metadata for EVERY pick before anything is decoded: the sort needs
        // the whole set, and the cap needs to know how many were offered so the UI
        // can say so. Truncating first would hide both.
        lifecycleScope.launch {
            val picked = withContext(Dispatchers.IO) { readMeta(pickedUris.toList()) }
            if (picked.isEmpty()) {
                Log.w(EditorViewModel.TAG, "pick_empty")
                return@launch
            }
            // Pixel budget decided from HEADERS only, before any decode.
            val plan = DecodeBudget.plan(picked.map { it.size })
            Log.i(
                EditorViewModel.TAG,
                "decode_plan sample=${plan.sampleSize} reason=${plan.reason} " +
                    "est_px=${plan.estimatedPixels}",
            )
            val decoded = withContext(Dispatchers.IO) {
                picked.mapNotNull { meta ->
                    decodeSampled(meta.uri, plan.sampleSize)?.let { bmp ->
                        EditableScreen(
                            id = meta.uri.toString(),
                            bitmap = bmp,
                            keep = KeepRange.FULL,
                            takenAtMillis = meta.takenAtMillis,
                            displayName = meta.displayName,
                        )
                    }
                }
            }
            if (decoded.isEmpty()) {
                Log.w(EditorViewModel.TAG, "decode_failed count=${picked.size}")
                return@launch
            }
            viewModel.load(decoded, topInsetPx = statusBarHeightPx())
        }
    }

    /**
     * Restricts the picker to images.
     *
     * Without this the system picker also offers video, which decodes to a null
     * bitmap here and would silently shrink the session below the 2-image floor.
     */
    private fun pickVisualMediaImageOnly() = androidx.activity.result.PickVisualMediaRequest(
        ActivityResultContracts.PickVisualMedia.ImageOnly,
    )

    /**
     * First of [columns] that holds a plausible epoch-millis value, or 0.
     *
     * DATE_TAKEN is already millis; DATE_ADDED is SECONDS and must be scaled, which
     * the magnitude check distinguishes without hardcoding which column it came from.
     * A zero is honest ("unknown") and pushes [CaptureOrder] to its filename fallback
     * instead of inventing a time.
     */
    private fun firstNonNullLong(
        c: android.database.Cursor,
        vararg columns: String,
    ): Long {
        for (col in columns) {
            val i = c.getColumnIndex(col)
            if (i < 0 || c.isNull(i)) continue
            val v = c.getLong(i)
            if (v <= 0L) continue
            // Anything below ~1973 in millis is really a seconds timestamp.
            return if (v < 100_000_000_000L) v * 1000L else v
        }
        return 0L
    }

    /** One picked image plus the metadata the sorter and the budget need. */
    private data class PickedMeta(
        val uri: Uri,
        val displayName: String,
        val takenAtMillis: Long,
        val size: DecodeBudget.Size,
    )

    /**
     * Reads each pick's name, timestamp and PIXEL SIZE without decoding it.
     *
     * `inJustDecodeBounds` makes BitmapFactory read the header only, so a 4K
     * screenshot costs a few hundred bytes here instead of 33 MB.
     */
    private fun readMeta(uris: List<Uri>): List<PickedMeta> = uris.mapNotNull { uri ->
        try {
            var name = uri.lastPathSegment?.substringAfterLast('/') ?: "image"
            var taken = 0L
            // P10.1: chronological order must not depend on the picker's array order,
            // so a real timestamp is required. MediaStore's DATE_TAKEN is the capture
            // time and is the only column that means "when this screenshot was taken";
            // DATE_ADDED/DATE_MODIFIED are file-system times that a copy or a restore
            // rewrites. The photo picker hands back MediaStore URIs, so these columns
            // resolve for it -- unlike the previous guessed lowercase "date_modified",
            // which is not a MediaStore column name and therefore always returned null.
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0) c.getString(ni)?.let { name = it }
                    taken = firstNonNullLong(
                        c,
                        android.provider.MediaStore.Images.ImageColumns.DATE_TAKEN,
                        android.provider.MediaStore.Images.ImageColumns.DATE_ADDED,
                    )
                }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            PickedMeta(
                uri = uri,
                displayName = name,
                takenAtMillis = taken,
                size = DecodeBudget.Size(bounds.outWidth, bounds.outHeight),
            )
        } catch (e: Exception) {
            Log.w(EditorViewModel.TAG, "meta_failed ${e.javaClass.simpleName}")
            null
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
     * Decodes a screenshot at the session-wide [sessionSample] factor.
     *
     * Five 1080x2400 ARGB bitmaps plus the output canvas is where an OOM comes
     * from. The matcher only needs row structure and the output is 1080 px wide,
     * so full resolution buys nothing.
     */
    private fun decodeSampled(uri: Uri, sessionSample: Int): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        // One factor for the whole session, decided by DecodeBudget from the headers.
        // Mixing per-image factors would give the frames different widths, and the
        // stitcher is width-locked.
        val sample = sessionSample.coerceAtLeast(1)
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

    /**
     * Makes an exported SAF document appear in the system gallery.
     *
     * `MediaScannerConnection.scanFile` takes a FILESYSTEM PATH. Handing it a SAF
     * URI path is the bug this method exists to avoid: for
     * `content://com.android.externalstorage.documents/document/primary%3ADownload%2Fx.png`
     * that "path" is `/document/primary:Download/x.png`, which is not a file, so the
     * scanner indexes nothing and returns no error. The real path is therefore
     * reconstructed from the document id, and only for the provider that has one.
     *
     * Runs entirely on the scanner's own thread and reports through [onResult], so
     * nothing here blocks the caller. Never requests a storage permission: the scan
     * is performed by the media provider, not by this app reading the file.
     */
    private fun publishToGallery(uri: Uri) {
        // A MediaStore document is already indexed by definition -- the picker wrote
        // through MediaStore -- so a second scan would be a no-op.
        if (uri.authority == MediaStore.AUTHORITY) {
            Log.i(EditorViewModel.TAG, "gallery_already_indexed uri=$uri")
            toast(R.string.export_saved_gallery)
            return
        }

        val path = localFilePath(uri)
        if (path == null) {
            // Drive/OneDrive/other document providers: the bytes are not in this
            // device's shared storage, so there is no path to scan. The export still
            // succeeded; claiming "saved to gallery" would be false.
            Log.i(
                EditorViewModel.TAG,
                "gallery_scan_skipped reason=no_local_path authority=${uri.authority}",
            )
            toast(R.string.export_saved)
            return
        }

        try {
            MediaScannerConnection.scanFile(
                applicationContext,
                arrayOf(path),
                arrayOf(EXPORT_MIME),
            ) { scannedUri, scanUri ->
                // Called on a binder thread, so the Toast is posted to the UI thread.
                runOnUiThread {
                    if (scanUri != null) {
                        Log.i(
                            EditorViewModel.TAG,
                            "gallery_scan_ok path=$path uri=$scanUri",
                        )
                        toast(R.string.export_saved_gallery)
                    } else {
                        Log.w(EditorViewModel.TAG, "gallery_scan_failed path=$path")
                        toast(R.string.export_saved)
                    }
                }
            }
        } catch (e: SecurityException) {
            // Defensive: the scan is performed by another process, but a provider
            // variant could still refuse. The file is written either way.
            Log.w(EditorViewModel.TAG, "gallery_scan_denied ${e.javaClass.simpleName}")
            toast(R.string.export_saved)
        } catch (e: Exception) {
            Log.w(EditorViewModel.TAG, "gallery_scan_error ${e.javaClass.simpleName}")
            toast(R.string.export_saved)
        }
    }

    /**
     * The real file path behind a SAF document URI, or null when there is none.
     *
     * Only the external-storage DocumentsProvider maps its document ids onto actual
     * files on this device: `primary:Download/x.png` -> `/storage/emulated/0/Download/x.png`.
     * Cloud providers have no local file, and pretending otherwise is what makes a
     * scan silently do nothing.
     *
     * Deliberately does NOT test `File.exists()`: without a storage permission that
     * stat can return false for a file this app legitimately just wrote, which would
     * skip a scan that would have succeeded.
     */
    private fun localFilePath(uri: Uri): String? {
        if (uri.authority != EXTERNAL_STORAGE_DOCUMENTS) return null
        val docId = try {
            DocumentsContract.getDocumentId(uri)
        } catch (e: Exception) {
            Log.w(EditorViewModel.TAG, "scan_docid_failed ${e.javaClass.simpleName}")
            return null
        }
        val parts = docId.split(':', limit = 2)
        if (parts.size != 2 || parts[1].isEmpty()) return null
        val root = if (parts[0] == "primary") {
            Environment.getExternalStorageDirectory()
        } else {
            java.io.File("/storage/${parts[0]}")
        }
        return java.io.File(root, parts[1]).absolutePath
    }

    private fun toast(@androidx.annotation.StringRes resId: Int) {
        android.widget.Toast.makeText(this, resId, android.widget.Toast.LENGTH_SHORT).show()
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

        /** The only MIME this app exports; also what the scanner is told to index. */
        private const val EXPORT_MIME = "image/png"

        /** The DocumentsProvider that maps document ids onto real local files. */
        private const val EXTERNAL_STORAGE_DOCUMENTS =
            "com.android.externalstorage.documents"

        fun intent(context: android.content.Context): Intent =
            Intent(context, StitchActivity::class.java)
    }
}
