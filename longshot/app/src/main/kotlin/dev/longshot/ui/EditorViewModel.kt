package dev.longshot.ui

import android.graphics.Bitmap
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.longshot.core.CaptureOrder
import dev.longshot.core.EditResult
import dev.longshot.core.Frame
import dev.longshot.core.KeepRange
import dev.longshot.core.PostSession
import dev.longshot.core.RangeEditor
import dev.longshot.core.StitchFlags
import dev.longshot.core.Stitched
import dev.longshot.core.policy.ContentPolicyGate
import dev.longshot.core.policy.MissingCheckerPolicy
import dev.longshot.core.policy.NoopContentPolicy
import dev.longshot.core.policy.PolicyDecision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the editor screen is showing right now. */
data class EditorState(
    val screens: List<EditableScreen> = emptyList(),
    /** Which screen the crop editor is showing, or -1 for the preview. */
    val activeScreen: Int = -1,
    val result: EditResult? = null,
    val policy: PolicyDecision? = null,
    val policyOverridden: Boolean = false,
    val busy: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    /** Shown when a crop change broke a seam, per the acceptance rule. */
    val cropWarning: String? = null,
    /** Which boundary the next drag edits. */
    val activeEdge: CropEdge = CropEdge.Top,
    /**
     * Blocking seam failure. P8.2 replaces red seam lines with a dialog: the same
     * information, delivered where it cannot be scrolled past.
     */
    val seamError: SeamError? = null,
    /**
     * How many picked screenshots the 5-screen cap discarded.
     *
     * Kept in state (not a toast) because the acceptance rule is a PERSISTENT
     * banner: after a toast fades, a truncated result looks like the whole post.
     */
    val droppedByCap: Int = 0,
) {
    /** Text for the persistent truncation banner, or null when nothing was cut. */
    val truncationNotice: String?
        get() = if (droppedByCap <= 0) null
        else "Truncated at ${PostSession.MAX_SCREENS} screens. " +
            "$droppedByCap picked screenshot(s) were not used."
    val atCap: Boolean get() = screens.size >= PostSession.MAX_SCREENS
    val canRemove: Boolean get() = screens.count { !it.removedForUi } > 1

    val seams: List<SeamUi>
        get() {
            val r = result ?: return emptyList()
            val minOverlap = r.result.pairs.firstOrNull()?.let { p ->
                dev.longshot.core.CoreConfig().overlapMin(
                    screens.firstOrNull()?.usedRows ?: 1
                )
            } ?: 0
            return r.result.seams().map { s ->
                SeamUi(
                    index = s.pair.index,
                    atRow = s.atRow,
                    status = s.pair.status,
                    overlap = s.pair.overlap,
                    overlapMin = minOverlap,
                    detail = s.pair.detail,
                )
            }
        }

    val flags: StitchFlags get() = result?.flags ?: StitchFlags()

    /** Export needs an explicit confirmation when anything is marked. */
    val exportNeedsConfirm: Boolean
        get() {
            val f = flags
            val policyBlocks = policy?.unavailable?.isNotEmpty() == true && !policyOverridden
            val rejected = policy?.results?.any {
                it.second is dev.longshot.core.policy.PolicyResult.Rejected
            } == true
            return (f.anyFailure || policyBlocks) && !rejected
        }

    val exportBlocked: Boolean
        get() = seamError != null || rejectedByPolicy

    /** Content policy said no: export stays off regardless of anything else. */
    val rejectedByPolicy: Boolean
        get() = policy?.results?.any {
            it.second is dev.longshot.core.policy.PolicyResult.Rejected
        } == true
}

/** UI-side wrapper so a removed screen can stay visible in the list as struck out. */
val EditableScreen.removedForUi: Boolean
    get() = id.endsWith("#removed")

class EditorViewModel : ViewModel() {

    private val _state = MutableStateFlow(EditorState())
    val state: StateFlow<EditorState> = _state.asStateFlow()

    private var editor: RangeEditor? = null

    /** Frames in original order, for keeping the editor in sync. */
    private var frames: List<Frame> = emptyList()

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

            // 1. Chronological order, unless the user already set one. Picking from
            //    a grid gives 3-1-2 as often as 1-2-3, and stitching that looks like
            //    a matcher bug.
            val orderItems = screens.map {
                CaptureOrder.Item(
                    id = it.id,
                    takenAtMillis = it.takenAtMillis,
                    displayName = it.displayName,
                )
            }
            val sorted = CaptureOrder.sort(orderItems, respectUserOrder)
            val byId = screens.associateBy { it.id }
            val ordered = sorted.items.mapNotNull { byId[it.id] }

            // 2. The cap. Dropping screens is only legal because the UI shows a
            //    persistent banner; the count is kept in state for it.
            val kept = ordered.take(PostSession.MAX_SCREENS)
            val dropped = ordered.size - kept.size
            if (dropped > 0) {
                Log.i(TAG, "cap_dropped $dropped of ${ordered.size} screens")
            }
            if (sorted.notes.isNotEmpty()) {
                Log.i(TAG, "order source=${sorted.source} notes=${sorted.notes}")
            }

            val built = withContext(Dispatchers.Default) {
                val fs = kept.map { toFrame(it.bitmap) }
                frames = fs
                val ed = RangeEditor(fs)
                ed.seed(topInset = topInsetPx)
                val own = kept.mapIndexed { i, s -> s.copy(keep = ed.rangeOf(i)) }
                Triple(fs, ed, own)
            }
            editor = built.second
            frames = built.first
            _state.value = _state.value.copy(
                screens = built.third,
                busy = false,
                droppedByCap = dropped,
            )
            recompute()
        }
    }

    fun selectScreen(index: Int) {
        // Reset to the edge this screen actually owns: the first screen edits its
        // top, the last edits its bottom.
        val last = _state.value.screens.lastIndex
        val edge = when {
            index == 0 -> CropEdge.Top
            index == last -> CropEdge.Bottom
            else -> _state.value.activeEdge
        }
        _state.value = _state.value.copy(activeScreen = index, activeEdge = edge)
    }

    fun setActiveEdge(edge: CropEdge) {
        _state.value = _state.value.copy(activeEdge = edge)
    }

    fun setTop(index: Int, rows: Int) {
        val ed = editor ?: return
        val screen = _state.value.screens.getOrNull(index) ?: return
        val clamped = rows.coerceIn(0, screen.height - screen.keep.bottom - 1)
        if (!ed.setRange(index, screen.keep.copy(top = clamped))) return
        updateRange(index, screen.keep.copy(top = clamped))
    }

    fun setBottom(index: Int, rows: Int) {
        val ed = editor ?: return
        val screen = _state.value.screens.getOrNull(index) ?: return
        val clamped = rows.coerceIn(0, screen.height - screen.keep.top - 1)
        if (!ed.setRange(index, screen.keep.copy(bottom = clamped))) return
        updateRange(index, screen.keep.copy(bottom = clamped))
    }

    fun nudgeTop(index: Int, delta: Int) {
        val screen = _state.value.screens.getOrNull(index) ?: return
        setTop(index, screen.keep.top + delta)
    }

    fun nudgeBottom(index: Int, delta: Int) {
        val screen = _state.value.screens.getOrNull(index) ?: return
        setBottom(index, screen.keep.bottom + delta)
    }

    private fun updateRange(index: Int, keep: KeepRange) {
        val screens = _state.value.screens.toMutableList()
        screens[index] = screens[index].withRange(keep)
        _state.value = _state.value.copy(screens = screens)
        viewModelScope.launch { recompute() }
    }

    fun move(from: Int, to: Int): Boolean {
        val cur = _state.value.screens
        if (from !in cur.indices || to !in cur.indices) return false
        // Reordering replaces the editor: the source order is the truth for
        // matching, so a reorder is a reload of the same bitmaps in a new order.
        val list = cur.toMutableList()
        list.add(to, list.removeAt(from))
        val keeps = list.map { it.keep }
        val rebuilt = list.mapIndexed { i, s -> s.copy(keep = keeps[i]) }
        _state.value = _state.value.copy(screens = rebuilt, activeScreen = -1)
        reloadFrames(rebuilt)
        return true
    }

    fun remove(index: Int): Boolean {
        val ed = editor ?: return false
        if (!ed.remove(index)) {
            _state.value = _state.value.copy(
                message = "At least one screen must stay",
            )
            return false
        }
        val screens = _state.value.screens.toMutableList()
        screens[index] = screens[index].let { it.copy(id = it.id + "#removed") }
        _state.value = _state.value.copy(screens = screens, activeScreen = -1)
        viewModelScope.launch { recompute() }
        return true
    }

    fun restore(index: Int) {
        val ed = editor ?: return
        if (!ed.restore(index)) return
        val screens = _state.value.screens.toMutableList()
        screens[index] = screens[index].let {
            it.copy(id = it.id.removeSuffix("#removed"))
        }
        _state.value = _state.value.copy(screens = screens, activeScreen = -1)
        viewModelScope.launch { recompute() }
    }

    fun confirmPolicy() {
        _state.value = _state.value.copy(policyOverridden = true)
    }

    fun clearMessage() {
        _state.value = _state.value.copy(message = null, error = null, cropWarning = null)
    }

    /**
     * Dismisses the seam dialog so the user can change screens.
     *
     * Clears the error for THIS result only; the next recompute re-derives it, so a
     * still-broken seam warns again rather than being silenced for the session.
     */
    fun dismissSeamError() {
        _state.value = _state.value.copy(seamError = null)
    }

    fun confirmCropWarning() {
        _state.value = _state.value.copy(cropWarning = null)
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
        val warning = if (result.cropBreaksOverlap) {
            // The acceptance rule names this exact wording.
            "Crop breaks overlap with next screen"
        } else {
            null
        }
        Log.i(
            TAG,
            "recompute ${result.stitched.width}x${result.stitched.height} " +
                "flags=${result.flags.activeKeys()} " +
                "seams=${result.result.pairs.map { it.status.name }}",
        )
        _state.value = _state.value.copy(
            result = result,
            policy = decision,
            cropWarning = warning,
            seamError = SeamError.from(result),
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

        /** Gallery multiselect. Returns every pick; the cap is applied on load. */
        fun pickIntent(): android.content.Intent =
            android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(android.content.Intent.CATEGORY_OPENABLE)
                type = "image/*"
                putExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, true)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(android.content.Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }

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
