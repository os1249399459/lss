package dev.longshot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast

/**
 * Screen capture built on the accessibility APIs instead of MediaProjection.
 *
 * Why not MediaProjection: it shows a system consent dialog for *every*
 * projection session on Android 14+, requires a persistent foreground-service
 * notification, and cannot scroll the screen — so Samsung-style "long
 * screenshots" are impossible with it. The accessibility route trades that
 * for a one-time toggle in system settings.
 *
 * The service is deliberately blind: no accessibilityEventTypes and no
 * canRetrieveWindowContent in its config, so it never receives events and
 * cannot read window content. See res/xml/accessibility_service_config.xml.
 */
class ScrollCaptureService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var workThread: HandlerThread
    private lateinit var workHandler: Handler

    @Volatile
    private var cancelled = false

    override fun onCreate() {
        super.onCreate()
        workThread = HandlerThread("capture-work").also { it.start() }
        workHandler = Handler(workThread.looper)
        CaptureNotifier.ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancelled = true
            CaptureNotifier.clear(this)
            toast(R.string.capture_cancelled)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        instance = null
        workThread.quitSafely()
        super.onDestroy()
    }

    // ------------------------------------------------------------ one shot

    /**
     * Takes a single screenshot. [onResult] is delivered on the main thread;
     * the caller owns the bitmap and must recycle it.
     */
    fun captureOnce(onResult: (Bitmap?) -> Unit) {
        takeShotWithRetry(RETRY_ATTEMPTS) { bmp ->
            mainHandler.post { onResult(bmp) }
        }
    }

    /**
     * Raw single capture. The result arrives as a hardware buffer that must be
     * copied into a software bitmap and closed, or it leaks graphics memory.
     * [onResult] runs on the work thread.
     */
    private fun takeShot(onResult: (Bitmap?) -> Unit) {
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            { r -> workHandler.post(r) },
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                    val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    hw?.recycle()
                    screenshot.hardwareBuffer.close()
                    onResult(bmp)
                }

                override fun onFailure(errorCode: Int) {
                    Log.w(TAG, "takeScreenshot failed: errorCode=$errorCode")
                    onResult(null)
                }
            }
        )
    }

    /**
     * The first capture after the service binds can fail with a transient
     * internal error — reproducible on emulators right after a rebind — so a
     * single attempt is not trustworthy. Retry a couple of times before
     * reporting failure.
     */
    private fun takeShotWithRetry(attemptsLeft: Int, onResult: (Bitmap?) -> Unit) {
        takeShot { frame ->
            if (frame != null || attemptsLeft <= 1) {
                onResult(frame)
            } else {
                mainHandler.postDelayed({ takeShotWithRetry(attemptsLeft - 1, onResult) }, RETRY_DELAY_MS)
            }
        }
    }

    // -------------------------------------------------------- scrolling shot

    /**
     * Captures the screen, scrolls, captures again, and repeats until either
     * [maxFrames] is reached or the content stops producing anything new
     * (bottom of the list, or a screen that does not scroll at all).
     *
     * The frames are stitched by [ScrollStitcher], which finds the overlap
     * between consecutive frames rather than trusting the scroll distance —
     * injected gestures do not move content by a predictable amount.
     *
     * [onResult] is delivered on the main thread with the stitched bitmap, or
     * null if not even the first frame could be captured.
     */
    /**
     * Captures up to [maxFrames] raw frames, scrolling between them, and hands the
     * bitmaps to [onResult] WITHOUT stitching.
     *
     * The post flow needs the frames themselves because the 5-screen cap, the
     * chrome measurement and the truncation marker are decided in the pure core
     * (`dev.longshot.core.PostSession`), not here. Stitching inside the service
     * would put a product rule somewhere no unit test can reach it.
     *
     * The caller owns the returned bitmaps and must recycle them.
     */
    fun capturePostFrames(maxFrames: Int, onResult: (List<Bitmap>) -> Unit) {
        cancelled = false
        val frames = ArrayList<Bitmap>(maxFrames)

        fun finish() {
            mainHandler.post {
                CaptureNotifier.clear(this)
                onResult(frames)
            }
        }

        fun step(framesLeft: Int) {
            if (cancelled || framesLeft <= 0) { finish(); return }
            mainHandler.post { CaptureNotifier.progress(this, frames.size + 1, maxFrames) }
            takeShotWithRetry(RETRY_ATTEMPTS) { frame ->
                if (cancelled) { finish(); return@takeShotWithRetry }
                if (frame == null) {
                    // One bad frame ends the run with what we have: continuing
                    // would leave a gap the stitcher cannot detect.
                    Log.w(TAG, "capturePostFrames: capture failed at ${frames.size}")
                    finish()
                    return@takeShotWithRetry
                }
                frames.add(frame)
                if (framesLeft <= 1) { finish(); return@takeShotWithRetry }
                mainHandler.post {
                    scrollDown { scrolled ->
                        if (!scrolled) {
                            finish()
                        } else {
                            // Let the scroll settle, or the next capture lands
                            // mid-animation and cannot be aligned.
                            mainHandler.postDelayed({ step(framesLeft - 1) }, SETTLE_DELAY_MS)
                        }
                    }
                }
            }
        }

        step(maxFrames)
    }

    fun captureScrolling(maxFrames: Int = 8, onResult: (Bitmap?) -> Unit) {
        val dm = resources.displayMetrics
        val stitcher = ScrollStitcher(
            screenWidth = dm.widthPixels,
            statusBarPx = systemDimen("status_bar_height"),
            navBarPx = systemDimen("navigation_bar_height")
        )
        // How far a swipe moves the content. Only used to break ties between
        // correlation peaks on repetitive content; it never decides geometry.
        stitcher.expectedScrollPx =
            ((SCROLL_START_FRAC - SCROLL_END_FRAC) * dm.heightPixels).toInt()
        cancelled = false
        var framesDone = 0

        fun finish() {
            workHandler.post {
                val stitched = if (cancelled) null else stitcher.stitch()
                stitcher.recycle()
                mainHandler.post {
                    CaptureNotifier.clear(this)
                    onResult(stitched)
                }
            }
        }

        fun step(framesLeft: Int, retriesLeft: Int = MATCH_RETRIES) {
            if (cancelled) { finish(); return }
            mainHandler.post { CaptureNotifier.progress(this, framesDone + 1, maxFrames) }
            takeShotWithRetry(RETRY_ATTEMPTS) { frame ->
                if (cancelled) { finish(); return@takeShotWithRetry }
                if (frame == null) {
                    Log.w(TAG, "captureScrolling: capture failed")
                    if (stitcher.frameCount == 0) {
                        mainHandler.post {
                            CaptureNotifier.clear(this)
                            onResult(null)
                        }
                    } else {
                        finish()
                    }
                    return@takeShotWithRetry
                }
                val added = stitcher.offer(frame)
                frame.recycle()
                framesDone++
                if (added) {
                    if (framesLeft <= 1 || stitcher.isFull) {
                        finish()
                        return@takeShotWithRetry
                    }
                    mainHandler.post {
                        scrollDown { scrolled ->
                            if (!scrolled) {
                                finish()
                            } else {
                                // Let the scroll settle before the next frame,
                                // otherwise the capture catches mid-animation.
                                mainHandler.postDelayed({ step(framesLeft - 1) }, SETTLE_DELAY_MS)
                            }
                        }
                    }
                    return@takeShotWithRetry
                }

                // The frame did not match. Two very different causes, and they
                // need different responses:
                //  - the gesture did not move anything (wrong window, list ate
                //    the drag): re-grabbing an identical frame is useless, so
                //    re-dispatch the scroll first;
                //  - mid-animation or layout-shift transient: just grab again.
                // Ending on the first miss silently turned long captures into
                // single screens, so never give up immediately.
                if (retriesLeft > 0) {
                    val alt = (MATCH_RETRIES - retriesLeft) % 2 == 0
                    Log.d(TAG, "frame not matched, retry ${MATCH_RETRIES - retriesLeft + 1} (alt=$alt)")
                    mainHandler.postDelayed({
                        scrollDown(alternate = alt) { scrolled ->
                            if (scrolled) {
                                mainHandler.postDelayed(
                                    { step(framesLeft, retriesLeft - 1) },
                                    SETTLE_DELAY_MS
                                )
                            } else {
                                finish()
                            }
                        }
                    }, MATCH_RETRY_DELAY_MS)
                } else {
                    Log.d(TAG, "frame not matched after retries — treating as end of content")
                    finish()
                }
            }
        }

        step(maxFrames)
    }

    /**
     * Scrolls the visible content down by injecting a swipe-up gesture.
     *
     * The non-obvious part is the second stroke. A plain swipe makes lists
     * *fling*, and a fling keeps moving after the gesture ends — so the next
     * screenshot lands on content that is still in motion and the stitcher
     * cannot match it. Dispatching the move with `willContinue = true` and
     * then continuing it with a zero-length "hold" stroke makes the finger
     * stop on the screen before lifting, which cancels the fling and keeps the
     * scrolled distance stable.
     */
    /**
     * Scrolls the visible content down by injecting a swipe-up gesture.
     *
     * This is a single self-contained stroke. An earlier version split the
     * swipe into a `willContinue = true` stroke plus a zero-length continuation
     * to cancel the fling. That works for the first gesture and then wedges the
     * touch state: the continuation left the pointer down, so every later
     * gesture was delivered into an already-down pointer and moved nothing —
     * the log showed one good frame followed by four "frames identical".
     *
     * A slow single stroke ending in a lift avoids the wedge. The long
     * [SCROLL_MOVE_MS] is what suppresses the fling: a short flick keeps
     * momentum after the finger lifts, a deliberate drag does not.
     */
    private fun scrollDown(alternate: Boolean = false, onDone: (Boolean) -> Unit) {
        val dm = resources.displayMetrics
        val x = dm.widthPixels * 0.5f
        val startFrac = if (alternate) SCROLL_ALT_START_FRAC else SCROLL_START_FRAC
        val endFrac = if (alternate) SCROLL_ALT_END_FRAC else SCROLL_END_FRAC
        val yStart = dm.heightPixels * startFrac
        val yEnd = dm.heightPixels * endFrac
        Log.d(TAG, "scroll gesture${if (alternate) " (alt)" else ""} y ${yStart.toInt()} -> ${yEnd.toInt()}")

        val path = Path().apply {
            moveTo(x, yStart)
            lineTo(x, yEnd)
        }
        val stroke = GestureDescription.StrokeDescription(
            path, 0, SCROLL_MOVE_MS, /* willContinue = */ false
        )

        val dispatched = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) {
                    Log.d(TAG, "scroll gesture completed")
                    onDone(true)
                }

                override fun onCancelled(g: GestureDescription?) {
                    Log.w(TAG, "scroll gesture cancelled")
                    onDone(false)
                }
            },
            mainHandler
        )
        if (!dispatched) {
            Log.w(TAG, "scroll gesture not dispatched")
            onDone(false)
        }
    }

    private fun systemDimen(name: String): Int {
        val res = android.content.res.Resources.getSystem()
        val id = res.getIdentifier(name, "dimen", "android")
        return if (id > 0) res.getDimensionPixelSize(id) else 0
    }

    /**
     * Fires a scrolling capture after [delayMs], saving the result straight to
     * the gallery. The delay is the point: it lets the user leave this app and
     * land on the content they actually want to capture. A Toast reports the
     * outcome so there is no need to come back to the UI.
     */
    fun captureScrollingAndSave(delayMs: Long, maxFrames: Int = 30) {
        mainHandler.postDelayed({
            captureScrolling(maxFrames = maxFrames) { bmp ->
                if (bmp == null) {
                    CaptureNotifier.failed(this, getString(R.string.capture_failed))
                } else {
                    val uri = GallerySaver.save(this, bmp)
                    val name = uri?.lastPathSegment
                    toast(
                        if (uri != null) getString(R.string.saved_as, name)
                        else getString(R.string.save_failed)
                    )
                    CaptureNotifier.done(this, bmp.width, bmp.height, uri)
                    bmp.recycle()
                }
            }
        }, delayMs)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    private fun toast(resId: Int) = Toast.makeText(this, resId, Toast.LENGTH_LONG).show()

    companion object {
        @Volatile
        var instance: ScrollCaptureService? = null
            private set

        val isRunning: Boolean
            get() = instance != null

        const val ACTION_CANCEL = "dev.longshot.CANCEL"

        private const val TAG = "ScrollCapture"
        private const val RETRY_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 400L
        private const val SETTLE_DELAY_MS = 800L
        private const val SCROLL_MOVE_MS = 600L
        private const val SCROLL_HOLD_MS = 150L

        /** Re-grabs allowed when a frame fails to match before believing it is the bottom. */
        private const val MATCH_RETRIES = 3
        private const val MATCH_RETRY_DELAY_MS = 700L

        /**
         * Swipe anchors as fractions of screen height.
         *
         * These must stay clear of the bottom of the screen: apps like X keep a
         * pinned reply box there, and a swipe that starts on it is consumed by
         * the box instead of the list — the gesture reports success while the
         * content does not move. 0.72 (the old value) landed exactly on that
         * bar on a 2640px screen.
         */
        private const val SCROLL_START_FRAC = 0.55f
        private const val SCROLL_END_FRAC = 0.20f

        /**
         * Alternate anchor for a retried gesture, higher up. Differs from the
         * primary one so a swipe that is still swallowed (an overlay, a sheet,
         * a focused input) does not stall the whole capture.
         */
        private const val SCROLL_ALT_START_FRAC = 0.45f
        private const val SCROLL_ALT_END_FRAC = 0.12f
    }
}
