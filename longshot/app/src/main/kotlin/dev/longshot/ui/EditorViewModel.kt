// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.ui

import android.graphics.Bitmap
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.longshot.R
import dev.longshot.core.CaptureOrder
import dev.longshot.core.CaptureSession
import dev.longshot.core.ContractKeys
import dev.longshot.core.Frame
import dev.longshot.core.PostSession
import dev.longshot.core.RangeEditor
import dev.longshot.core.Stitched
import dev.longshot.core.policy.ContentPolicyGate
import dev.longshot.core.policy.MissingCheckerPolicy
import dev.longshot.core.policy.NoopContentPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext


class EditorViewModel : ViewModel() {

    private val _state = MutableStateFlow(EditorState())
    val state: StateFlow<EditorState> = _state.asStateFlow()

    private var editor: RangeEditor? = null

    /** Frames in original order, for keeping the editor in sync. */
    private var frames: List<Frame> = emptyList()

    /**
     * The screens WITH their bitmaps.
     *
     * Deliberately not in [EditorState]: a Bitmap would force every state consumer
     * onto an Android runtime. The state exposes [ScreenListRow]s; the pixels stay here.
     */
    private var editableScreens: List<EditableScreen> = emptyList()

    private val gate = ContentPolicyGate(
        policies = listOf(
            NoopContentPolicy(),
            MissingCheckerPolicy("content_checker", "checker_not_bundled"),
        ),
        onLog = { Log.i(TAG, it) },
    )

    /**
     * Loads screens: sorts them, applies the 5-screen cap, and stitches.
     *
     * [topInsetPx] comes from the window insets on a device — the only reliable
     * source for a status bar height; the bottom reply box is measured from frames.
     *
     * @param respectUserOrder true when the caller already ordered the rows, so the
     *   automatic chronological sort must not override a manual decision
     */
    fun load(
        screens: List<EditableScreen>,
        topInsetPx: Int = 0,
        respectUserOrder: Boolean = false,
    ) {
        if (screens.isEmpty()) return
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true)

            // 1 + 2. Sort, then cap — in that order, or the cap would keep whichever
            // five the user happened to tap first. CaptureSession owns that rule so
            // it is tested rather than reimplemented here.
            val orderItems = screens.map {
                CaptureOrder.Item(
                    id = it.id,
                    takenAtMillis = it.takenAtMillis,
                    displayName = it.displayName,
                )
            }
            val prepared = CaptureSession.prepare(
                picked = orderItems,
                maxScreens = PostSession.MAX_SCREENS,
                respectUserOrder = respectUserOrder,
            )
            val byId = screens.associateBy { it.id }
            val kept = prepared.items.mapNotNull { byId[it.id] }
            if (prepared.notes.isNotEmpty()) {
                Log.i(TAG, "order=${prepared.orderSource} notes=${prepared.notes}")
            }

            val built = withContext(Dispatchers.Default) {
                val fs = kept.map { toFrame(it.bitmap) }
                frames = fs
                val ed = RangeEditor(fs)
                // The finished image is the PAGE, so the chrome that matching had to
                // exclude (status bar, header, reply bar) is re-attached afterwards.
                ed.restoreChromeInOutput = true
                ed.seed(topInset = topInsetPx)
                val own = kept.mapIndexed { i, s -> s.copy(keep = ed.rangeOf(i)) }
                Triple(fs, ed, own)
            }
            editor = built.second
            frames = built.first
            // The full EditableScreen values (with their Bitmaps) are kept here; the
            // STATE only carries the bitmap-free rows the list renders.
            editableScreens = built.third
            _state.value = _state.value.copy(
                screens = built.third.map { it.toRow() },
                busy = false,
                droppedByCap = prepared.droppedByCap,
            )
            recompute()
        }
    }

    fun move(from: Int, to: Int): Boolean {
        val cur = editableScreens
        if (from !in cur.indices || to !in cur.indices) return false
        // Reordering replaces the editor: the source order is the truth for
        // matching, so a reorder is a reload of the same bitmaps in a new order.
        val list = cur.toMutableList()
        list.add(to, list.removeAt(from))
        val keeps = list.map { it.keep }
        val rebuilt = list.mapIndexed { i, s -> s.copy(keep = keeps[i]) }
        editableScreens = rebuilt
        _state.value = _state.value.copy(screens = rebuilt.map { it.toRow() })
        reloadFrames(rebuilt)
        return true
    }

    // ------------------------------------------------------------------ crop UX
    //
    // Only two controls exist, matching the physics: the first frame's TOP (X
    // header) and the LAST frame's BOTTOM (floating composer + nav bar). The
    // bottom value is applied to EVERY frame, because the composer is redrawn at
    // the same screen rows on each capture -- cropping only the last frame left
    // the middle frames' UI in the output.

    /** Top crop of the first frame, in rows. */
    fun topCrop(): Int = editor?.topCrop ?: 0

    /** Bottom crop applied to every frame, in rows. */
    fun bottomCrop(): Int = editor?.bottomCrop ?: 0

    /** Sets the first frame's top crop and recomputes. */
    fun setTopCrop(rows: Int): Boolean {
        val ed = editor ?: return false
        val applied = ed.setTopCrop(rows)
        syncKeeps()
        viewModelScope.launch { recompute() }
        return applied == rows
    }

    /** Sets the bottom crop for every frame and recomputes. */
    fun setBottomCrop(rows: Int): Boolean {
        val ed = editor ?: return false
        val applied = ed.setBottomCrop(rows)
        syncKeeps()
        viewModelScope.launch { recompute() }
        return applied == rows
    }

    /** Copies the editor's ranges back onto the screens so a reload keeps them. */
    private fun syncKeeps() {
        val ed = editor ?: return
        val list = editableScreens.mapIndexed { i, s -> s.copy(keep = ed.rangeOf(i)) }
        editableScreens = list
        _state.value = _state.value.copy(screens = list.map { it.toRow() })
    }

    fun remove(index: Int): Boolean {
        val ed = editor ?: return false
        if (!ed.remove(index)) {
            _state.value = _state.value.copy(
                message = R.string.msg_keep_one_screen,
            )
            return false
        }
        val list = editableScreens.toMutableList()
        list[index] = list[index].let { it.copy(id = it.id + ScreenListRow.REMOVED_SUFFIX) }
        editableScreens = list
        _state.value = _state.value.copy(screens = list.map { it.toRow() })
        viewModelScope.launch { recompute() }
        return true
    }

    fun restore(index: Int) {
        val ed = editor ?: return
        if (!ed.restore(index)) return
        val list = editableScreens.toMutableList()
        list[index] = list[index].let {
            it.copy(id = it.id.removeSuffix(ScreenListRow.REMOVED_SUFFIX))
        }
        editableScreens = list
        _state.value = _state.value.copy(screens = list.map { it.toRow() })
        viewModelScope.launch { recompute() }
    }

    fun confirmPolicy() {
        _state.value = _state.value.copy(policyOverridden = true)
    }

    fun clearMessage() {
        _state.value = _state.value.copy(message = 0, cropWarning = 0)
    }

    /**
     * Dismisses the seam dialog so the user can change screens.
     *
     * Clears the error for THIS result only; the next recompute re-derives it, so a
     * still-broken seam warns again rather than being silenced for the session.
     */
    /** Hides the dialog. The seam is still broken, so export stays blocked. */
    fun dismissSeamError() {
        _state.value = _state.value.copy(seamError = null)
    }

    /**
     * Clears the session so the user can pick screenshots again (P10.0).
     *
     * A seam dialog's "Reselect" must return to a CLEAN picker, not to the same
     * broken five screens with the dialog closed: the failure is in what was picked,
     * so keeping the frames would only reproduce it. Bitmaps are released here
     * because nothing else owns them once the session is gone.
     */
    fun resetSession() {
        editor = null
        frames = emptyList()
        editableScreens = emptyList()
        _state.value = EditorState()
    }

    /** Opens the full-screen preview that precedes the SAF picker. */
    fun startExportPreview() {
        if (_state.value.exportBlocked) return
        if (_state.value.result?.stitched == null) return
        _state.value = _state.value.copy(preview = PreviewPurpose.EXPORT)
    }

    /**
     * Opens the same full-screen view in read-only mode, from the thumbnail.
     *
     * Deliberately allowed even when export is blocked: looking at the result is
     * always legitimate, and a blocked export must not also hide the image from the
     * user trying to understand why.
     */
    fun startInspectPreview() {
        if (_state.value.result?.stitched == null) return
        _state.value = _state.value.copy(preview = PreviewPurpose.INSPECT)
    }

    /**
     * Backs out of the preview. Nothing is written, and no session state is touched:
     * the frames, the editor and the last result all survive, so returning is cheap.
     */
    fun cancelPreview() {
        _state.value = _state.value.copy(preview = null)
    }

    /**
     * Leaves the preview and hands the bitmap to the caller, which opens the SAF
     * picker. The preview is dismissed first so the system dialog is not covered by
     * it on return.
     *
     * Only valid from [PreviewPurpose.EXPORT]: from the read-only view there is no
     * export to confirm, so this returns null rather than surprising the user.
     */
    fun confirmExport(): Stitched? {
        if (_state.value.preview != PreviewPurpose.EXPORT) return null
        val stitched = _state.value.result?.stitched ?: return null
        _state.value = _state.value.copy(preview = null)
        return stitched
    }

    fun confirmCropWarning() {
        _state.value = _state.value.copy(cropWarning = 0)
    }

    private fun reloadFrames(screens: List<EditableScreen>) {
        viewModelScope.launch {
            _state.value = _state.value.copy(busy = true)
            val fs = withContext(Dispatchers.Default) { screens.map { toFrame(it.bitmap) } }
            frames = fs
            editor = RangeEditor(fs).also { ed ->
                screens.forEachIndexed { i, s -> ed.setRange(i, s.keep) }
            }
            _state.value = _state.value.copy(busy = false)
            recompute()
        }
    }

    private suspend fun recompute() {
        val ed = editor ?: return
        val result = withContext(Dispatchers.Default) { ed.recompute() }
        val decision = withContext(Dispatchers.Default) {
            gate.evaluate(
                dev.longshot.core.policy.PolicyPage(
                    sourceCount = result.liveScreenIndices.size,
                    truncated = result.flags.truncated,
                )
            )
        }
        val warning = if (result.cropBreaksOverlap) R.string.crop_breaks_overlap else 0
        val seam = SeamError.from(result)
        Log.i(
            TAG,
            "recompute ${result.stitched.width}x${result.stitched.height} " +
                "flags=${result.flags.activeKeys()} " +
                "seams=${result.result.pairs.map { it.status.name }}",
        )
        val ed2 = editor
        _state.value = _state.value.copy(
            result = result,
            policy = decision,
            cropWarning = warning,
            topCrop = ed2?.topCrop ?: 0,
            bottomCrop = ed2?.bottomCrop ?: 0,
            firstScreenRows = frames.firstOrNull()?.height ?: 0,
            screenRows = frames.firstOrNull()?.height ?: 0,
            seamError = seam,
            // Derived from the result, not from the dialog: closing the dialog is not
            // a fix, and only the next recompute can clear this.
            seamUnresolved = seam != null,
        )
    }

    /** Composed preview bitmap. Caller must recycle it. */
    suspend fun previewBitmap(): Bitmap? = withContext(Dispatchers.Default) {
        val s: Stitched = _state.value.result?.stitched ?: return@withContext null
        val px = IntArray(s.width * s.height)
        for (i in px.indices) {
            val v = s.data[i].toInt() and 0xFF
            px[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        try {
            Bitmap.createBitmap(px, s.width, s.height, Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "preview_oom")
            null
        }
    }

    companion object {
        const val TAG = "StitchApp"

        /**
         * P10.1: how many images the system picker may return.
         *
         * The picker itself enforces the range, so the user cannot start a session
         * that is already invalid: one screenshot cannot be stitched, and more than
         * [PostSession.MAX_SCREENS] would be silently truncated. Enforcing it HERE
         * (rather than only after the fact) is what makes the limit honest.
         */
        val MIN_PICKS: Int get() = ContractKeys.MIN_IMAGES
        val MAX_PICKS: Int get() = PostSession.MAX_SCREENS

        /**
         * Reads the picked URIs out of a photo-picker result.
         *
         * `PickMultipleVisualMedia` returns a single `data` URI for one image and
         * `clipData` for several, so both shapes are handled. Order is the picker's
         * (i.e. the user's tap order) and is deliberately NOT trusted: the session is
         * re-sorted chronologically in [load], which is the only place that decides
         * how a list of screens is ordered.
         */
        fun readPicked(result: android.content.Intent?): List<android.net.Uri> {
            if (result == null) return emptyList()
            val clip = result.clipData
            return if (clip != null) {
                (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
            } else {
                listOfNotNull(result.data)
            }
        }

        fun toFrame(bmp: Bitmap): Frame {
            val px = IntArray(bmp.width * bmp.height)
            bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            return Frame.fromArgb(bmp.width, bmp.height, px)
        }
    }
}
