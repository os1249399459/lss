package dev.longshot.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.longshot.core.PostSession
import dev.longshot.core.SessionResult
import dev.longshot.core.Shot
import dev.longshot.core.Stitched
import dev.longshot.core.policy.ContentPolicyGate
import dev.longshot.core.policy.MissingCheckerPolicy
import dev.longshot.core.policy.NoopContentPolicy
import dev.longshot.core.policy.PolicyDecision
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * UI state for one post.
 *
 * [exportBlocked] is derived, never set directly, so a policy failure cannot
 * leave the button enabled by accident.
 */
data class StitchUiState(
    val picking: Boolean = false,
    val storing: Boolean = false,
    val shots: List<String> = emptyList(),
    val result: SessionResult? = null,
    val preview: Stitched? = null,
    val policy: PolicyDecision? = null,
    /** User acknowledged an Unavailable checker and chose to continue. */
    val policyOverridden: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    /**
     * Screenshots the cap discarded when the user selected too many.
     *
     * Kept in state because dropping them is only legal if the result is marked
     * truncated: a silently dropped 6th screen makes a capped capture look like a
     * complete post.
     */
    val droppedByCap: Int = 0,
) {
    val screenCount: Int get() = shots.size

    val atCap: Boolean get() = shots.size >= PostSession.MAX_SCREENS

    /** Rejected blocks outright; Unavailable blocks until the user confirms. */
    val exportBlocked: Boolean
        get() {
            val p = policy ?: return result == null
            val rejected = p.results.any { it.second is dev.longshot.core.policy.PolicyResult.Rejected }
            if (rejected) return true
            val unavailable = p.unavailable.isNotEmpty()
            return unavailable && !policyOverridden
        }
}

/**
 * Holds the session and calls the pure core.
 *
 * The screen cap is enforced here as well as in the core: the UI must refuse a
 * sixth pick instead of silently dropping it, because a silently dropped screen
 * looks like a complete post.
 */
class StitchViewModel : ViewModel() {

    private val _state = MutableStateFlow(StitchUiState())
    val state: StateFlow<StitchUiState> = _state.asStateFlow()

    /**
     * Policies for this build. The real checker is not bundled, so it reports
     * Unavailable rather than pretending to have checked: the gate then logs
     * `policy_unavailable` and lets the user proceed after confirming.
     */
    private val gate = ContentPolicyGate(
        policies = listOf(
            NoopContentPolicy(),
            MissingCheckerPolicy("content_checker", "checker_not_bundled"),
        ),
        onLog = { Log.i(TAG, it) },
    )

    fun onShotsAdded(uris: List<Uri>) {
        val current = _state.value
        val room = PostSession.MAX_SCREENS - current.shots.size
        if (room <= 0) {
            _state.value = current.copy(
                message = "Already at the ${PostSession.MAX_SCREENS}-screen limit",
            )
            return
        }
        val accepted = uris.take(room)
        val dropped = uris.size - accepted.size
        _state.value = current.copy(
            shots = current.shots + accepted.map { it.toString() },
            result = null,
            preview = null,
            policy = null,
            policyOverridden = false,
            droppedByCap = current.droppedByCap + dropped,
            message = if (dropped > 0) {
                "Kept the first ${accepted.size}; the ${PostSession.MAX_SCREENS}-screen " +
                    "limit ignored $dropped"
            } else null,
            error = null,
        )
    }

    fun removeAt(index: Int) {
        val current = _state.value
        if (index !in current.shots.indices) return
        _state.value = current.copy(
            shots = current.shots.filterIndexed { i, _ -> i != index },
            result = null,
            preview = null,
            policy = null,
            policyOverridden = false,
            droppedByCap = 0,
        )
    }

    fun move(from: Int, to: Int) {
        val current = _state.value
        val list = current.shots.toMutableList()
        if (from !in list.indices || to !in list.indices) return
        list.add(to, list.removeAt(from))
        _state.value = current.copy(
            shots = list, result = null, preview = null, policy = null, policyOverridden = false,
        )
    }

    fun confirmPolicy() {
        _state.value = _state.value.copy(policyOverridden = true)
    }

    fun clearMessage() {
        _state.value = _state.value.copy(message = null, error = null)
    }

    /**
     * Stitches the selected shots.
     *
     * @param frames bitmaps already decoded by the caller (gallery pick or the
     *   accessibility capture), limited to the product cap
     * @param contentContinues true when a further capture showed new content
     */
    fun stitch(
        frames: List<android.graphics.Bitmap>,
        contentContinues: Boolean = false,
    ) {
        if (frames.isEmpty()) {
            _state.value = _state.value.copy(error = "Nothing to stitch")
            return
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(storing = true, error = null)
            try {
                val shots: List<Shot> = StitchRunner.toShots(frames, PostSession.MAX_SCREENS)
                // A capped selection is itself evidence the page had more content:
                // the user picked 6+ screenshots and we kept 5.
                val continues = contentContinues || _state.value.droppedByCap > 0
                val result = StitchRunner.stitch(shots, continues)
                val decision = StitchRunner.evaluatePolicy(gate, result)
                Log.i(
                    TAG,
                    "stitch ${StitchRunner.describe(result)} " +
                        "policy_allowed=${decision.allowed} " +
                        "policy_unavailable=${decision.unavailable}",
                )
                _state.value = _state.value.copy(
                    storing = false,
                    result = result,
                    preview = result.stitched,
                    policy = decision,
                    policyOverridden = false,
                    message = buildMessage(result),
                )
            } catch (t: Throwable) {
                // Stitching failures are reported, never fatal: a bad pair must
                // not take the UI down with it.
                Log.w(TAG, "stitch_failed ${t.javaClass.simpleName}")
                _state.value = _state.value.copy(
                    storing = false,
                    error = "Stitch failed: ${t.javaClass.simpleName}",
                )
            }
        }
    }

    private fun buildMessage(result: SessionResult): String = buildString {
        append("Stitched ${result.screenCount} screens")
        if (result.truncated) {
            append(" — truncated at ${PostSession.MAX_SCREENS}, marker added")
        }
        if (result.unreliable) {
            append(" — some screens could not be aligned; kept whole")
        }
    }

    companion object {
        const val TAG = "StitchApp"

        /**
         * Opens the system photo picker.
         *
         * `ACTION_PICK` is redirected to a photo-picker UI on modern Android, and
         * that redirect does not reliably come back with a result: on this build
         * the activity was simply closed (task CLOSE, numActivities=0) and the
         * selection was lost. ACTION_OPEN_DOCUMENT with an explicit multi-select
         * extra is a plain document contract, so it returns what the user picked.
         */
        fun pickIntent(): Intent =
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }

        /**
         * Reads EVERY selected URI out of a pick result, uncapped.
         *
         * Truncating here would hide the dropped screens from [StitchUiState],
         * and the truncation marker depends on knowing they existed. The cap is
         * applied once, in [StitchViewModel.onShotsAdded], which records the
         * overflow.
         */
        fun readPicked(result: Intent?): List<Uri> {
            if (result == null) return emptyList()
            val clip = result.clipData
            return if (clip != null) {
                (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
            } else {
                listOfNotNull(result.data)
            }
        }

        fun saveToGallery(
            activity: Activity,
            bitmap: android.graphics.Bitmap,
            onDone: (String?) -> Unit,
        ) {
            val uri = dev.longshot.GallerySaver.save(activity, bitmap)
            onDone(uri?.toString())
        }
    }
}
