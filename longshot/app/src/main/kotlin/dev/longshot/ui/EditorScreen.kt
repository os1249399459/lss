// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.ui

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.res.stringResource
import dev.longshot.R
import dev.longshot.core.PostSession

/**
 * The P8 editor: per-screen crops, seam preview, and named failures.
 *
 * Layout is a single scroll column (no nested lazy list inside a scroll container,
 * which is a runtime crash).
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(
    viewModel: EditorViewModel,
    onPick: () -> Unit,
    onExport: (Bitmap) -> Unit,
    /**
     * Opens the system picker for a NEW session (P10.0).
     *
     * Separate from [onPick]: the dialog must both clear the dead session and return
     * the user to the picker, and reusing [onPick] alone would leave the broken five
     * screens loaded behind the picker.
     */
    onReselect: () -> Unit = onPick,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }

    // Bitmap ownership: one preview per recompute, recycled when replaced.
    val previewKey = state.result?.stitched?.height to state.result?.stitched?.width
    val preview = remember(previewKey) {
        // Blocking call on the main thread would jank; the composer already owns
        // the bytes and a bitmap alloc is fast relative to the stitch itself.
        runCatching { state.result?.stitched?.let { PreviewBitmaps.of(it) } }.getOrNull()
    }
    DisposableEffect(preview) { onDispose { preview?.recycle() } }

    // Messages are resource ids so they follow the device language; 0 means none.
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(state.cropWarning) {
        if (state.cropWarning != 0) {
            snackbar.showSnackbar(context.getString(state.cropWarning))
            viewModel.clearMessage()
        }
    }
    LaunchedEffect(state.message) {
        if (state.message != 0) {
            snackbar.showSnackbar(context.getString(state.message))
            viewModel.clearMessage()
        }
    }

    // Blocking: a seam that cannot be trusted means the exported image is wrong,
    // so the user is told before they can export, not by a coloured line inside a
    // 5000 px preview.
    state.seamError?.let { err ->
        // P10.0: the dialog names the cause AND the fix. Previously it ended at the
        // cause ("Overlap too small.") with a single OK, which left the user in a
        // loop: the only way to act was to guess. The recovery line is per-reason,
        // and "Reselect" is a real exit from the session rather than a dismiss.
        //
        // Blocking by design: no onDismissRequest path, because dismissing without
        // changing the screens cannot make the seam correct.
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { /* blocking by design: no dismiss */ },
            title = { Text(stringResource(R.string.seam_error_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        if (err.isComplexSeam) {
                            stringResource(R.string.seam_reason_complex)
                        } else {
                            stringResource(
                                R.string.seam_error_message,
                                err.screenFrom,
                                err.screenTo,
                                stringResource(err.reasonRes),
                            )
                        }
                    )
                    // The actionable part, on its own line so it is not lost inside
                    // the diagnostic paragraph.
                    Text(
                        stringResource(err.recoveryRes),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        // Reset FIRST so the picker cannot be dismissed back onto the
                        // session that just failed.
                        viewModel.resetSession()
                        onReselect()
                    },
                ) {
                    Text(stringResource(R.string.seam_action_reselect))
                }
            },
            dismissButton = {
                // Kept so the user can look at the preview before losing the session.
                // Export stays blocked either way (`seamUnresolved` is derived from
                // the result, not from this dialog).
                TextButton(onClick = { viewModel.dismissSeamError() }) {
                    Text(stringResource(R.string.seam_action_dismiss))
                }
            },
        )
    }

    // The full-screen image view is ONE component serving two entry points: the
    // Export button (confirm) and the thumbnail (read-only). Rendered INSTEAD of the
    // editor, not as an overlay, so the whole viewport is available for reading a
    // seam.
    val purpose = state.preview
    val stitchedNow = state.result?.stitched
    if (purpose != null && stitchedNow != null) {
        ExportPreviewScreen(
            stitched = stitchedNow,
            preview = preview,
            mode = purpose,
            onConfirm = {
                // Clear the flag BEFORE launching SAF: otherwise the preview is still
                // on screen when the user comes back from the system dialog.
                if (viewModel.confirmExport() != null) {
                    preview?.let(onExport)
                }
            },
            onClose = { viewModel.cancelPreview() },
        )
        return
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text(stringResource(R.string.editor_title)) }) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(pad)
                .padding(12.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(
                    R.string.session_summary,
                    state.screens.count { !it.removedForUi },
                    PostSession.MAX_SCREENS,
                ),
                style = MaterialTheme.typography.bodySmall,
            )

            // Anti-leech notice (GPL-3.0). Deliberately near the top of the main
            // screen: a repackaged build that removes it still breaches the licence,
            // but a user who was charged for this app deserves to find out here
            // rather than never.
            Text(
                stringResource(R.string.license_notice),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Persistent, non-blocking: the cap did something irreversible, so the
            // notice stays for as long as the result does. Export remains allowed.
            state.truncationNotice?.let { (screens, dropped) ->
                Card(
                    Modifier.fillMaxWidth(),
                    colors = androidx.compose.material3.CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                    ),
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            stringResource(R.string.truncation_notice, screens, dropped),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        // P10.0: the cap is not a dead end. The recovery line says
                        // what to DO (stitch this part, then start again), and the tip
                        // below frames it as the intended workflow rather than a
                        // failure. Both are short on purpose: this banner is persistent.
                        Text(
                            stringResource(R.string.seam_recovery_truncated),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            stringResource(R.string.truncation_tip),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            // Advisory, not blocking.
            //
            // The engine measures a bottom bar only when consecutive frames agree
            // about it. A floating composer ("发布你的回复") is pinned to the SCREEN
            // bottom rather than to the page, so frames disagree and nothing is
            // measured -- measured on a real pair, runs_bottom = [0]. Guessing a crop
            // there deletes real content, so the engine reports zero and this banner
            // points the user at the crop controls instead.
            if (state.bottomUnmeasured) {
                Card(
                    Modifier.fillMaxWidth(),
                    colors = androidx.compose.material3.CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    ),
                ) {
                    Text(
                        stringResource(R.string.bottom_ui_hint),
                        modifier = Modifier.padding(10.dp),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            // Ingestion is the system photo picker only. The accessibility-based
            // auto-capture surface was removed for v1.0.0, so there is exactly one
            // way images enter the pipeline.
            Button(
                onClick = onPick,
                enabled = !state.atCap && !state.busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.pick_screenshots))
            }

            // Preview only. The crop editor and the seam overlay were removed for
            // v1.0.0: cropping is heuristic (ChromeDetector), and a misalignment is
            // reported through the single dialog rather than drawn on the image.
            val previewBmp = preview
            if (previewBmp != null) {
                // Tapping the thumbnail opens the SAME full-screen zoom component the
                // export flow uses, in read-only mode. There is no second zoom
                // implementation: this is the only entry point difference.
                Image(
                    bitmap = previewBmp.asImageBitmap(),
                    contentDescription = stringResource(R.string.preview_desc_result),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(420.dp)
                        .clickable(
                            onClickLabel = stringResource(R.string.preview_tap_for_detail),
                        ) { viewModel.startInspectPreview() },
                    contentScale = ContentScale.Fit,
                )
                Text(
                    stringResource(R.string.preview_tap_for_detail),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    stringResource(R.string.no_preview),
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            state.result?.let { r ->
                Text(
                    stringResource(
                        R.string.result_size,
                        r.stitched.width,
                        r.stitched.height,
                        r.liveScreenIndices.size,
                    ) + if (r.flags.truncated) stringResource(R.string.badge_truncated) else "",
                    fontWeight = FontWeight.SemiBold,
                )
            }

            FlagsBanner(
                flags = state.flags.activeKeys(),
                onConfirm = if (state.exportNeedsConfirm) {
                    { viewModel.confirmPolicy() }
                } else null,
            )

            // ---------------------------------------------------------- crop UX
            //
            // Exactly two controls, matching how a long screenshot actually works:
            // trim the TOP of the first screen (the X header) and the BOTTOM of the
            // last screen (the floating composer + nav bar). The bottom value applies
            // to EVERY screen, because the composer is redrawn at the same screen rows
            // on each capture: cropping only the last one leaves the middle screens'
            // UI in the output (measured: 8 leftover rows on a 3-screen case).
            if (state.screens.isNotEmpty()) {
                Text(stringResource(R.string.crop_title), fontWeight = FontWeight.SemiBold)
                if (state.firstScreenRows > 0) {
                    CropSlider(
                        label = stringResource(R.string.crop_top_first),
                        rows = state.topCrop,
                        max = (state.firstScreenRows - state.bottomCrop - 1).coerceAtLeast(0),
                        enabled = !state.busy,
                        onSet = { viewModel.setTopCrop(it) },
                    )
                }
                if (state.screenRows > 0) {
                    CropSlider(
                        label = stringResource(R.string.crop_bottom_last),
                        rows = state.bottomCrop,
                        max = (state.screenRows - state.topCrop - 1).coerceAtLeast(0),
                        enabled = !state.busy,
                        // Red when the crop has eaten the overlap with the previous
                        // screen: the pair cannot be stitched any more.
                        warn = state.result?.cropBreaksOverlap == true,
                        onSet = { viewModel.setBottomCrop(it) },
                    )
                }
                if (state.result?.cropBreaksOverlap == true) {
                    Text(
                        stringResource(R.string.crop_breaks_overlap),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            Text(stringResource(R.string.label_screens), fontWeight = FontWeight.SemiBold)
            state.screens.forEachIndexed { i, s ->
                ScreenRow(
                    index = i,
                    label = if (s.removedForUi) {
                        stringResource(
                            R.string.screen_removed,
                            s.id.removeSuffix(ScreenListRow.REMOVED_SUFFIX),
                        )
                    } else s.id,
                    usedRows = s.usedRows,
                    userEdited = s.userEdited,
                    isFirst = i == 0,
                    isLast = i == state.screens.lastIndex,
                    canRemove = state.canRemove && !s.removedForUi,
                    onMoveUp = { viewModel.move(i, (i - 1).coerceAtLeast(0)) },
                    onMoveDown = { viewModel.move(i, (i + 1).coerceAtMost(state.screens.lastIndex)) },
                    // P8.2: the delete control is hidden for now. Removing a middle
                    // screen changes two pairs at once and the state rules for that
                    // are not settled; the capability stays in the view model.
                    onRemove = null,
                )
            }

            // P10.0: this opens the full-screen preview, NOT the SAF picker. The
            // picker is reached only from that preview's "Confirm & Export".
            Button(
                onClick = { viewModel.startExportPreview() },
                enabled = preview != null && !state.exportBlocked,
                modifier = Modifier.fillMaxWidth().height(48.dp),
            ) {
                Text(
                    stringResource(
                        when {
                            state.exportBlocked ->
                                state.exportBlockedReason.takeIf { it != 0 }
                                    ?: R.string.export_blocked
                            state.exportNeedsConfirm -> R.string.export_needs_confirm
                            else -> R.string.export_png
                        }
                    )
                )
            }

            if (state.flags.anyFailure) {
                Text(
                    stringResource(
                        R.string.marked_burned_in,
                        state.flags.activeKeys().joinToString().replace('_', ' '),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/**
 * The full-screen, zoomable view of the stitched result.
 *
 * TWO entry points, ONE implementation (P10.0, extended in P11):
 *  - [PreviewPurpose.EXPORT] -- the Export button. Shows "Confirm & Export", which
 *    opens the SAF picker. Export never goes straight to the picker because a wrong
 *    seam saved to the gallery is not undoable.
 *  - [PreviewPurpose.INSPECT] -- tapping the thumbnail. Shows a single "Close"
 *    button: the user came to look, not to save, so offering export here would be
 *    misleading.
 *
 * Only the footer differs; zoom, panning and the image itself are the same code
 * path, so there is exactly one zoomable image component in the app.
 *
 * Zoom is deliberately a discrete scale plus scroll position rather than a gesture
 * transform: the hint tells the user to zoom in and LOOK, and a pan/zoom transform
 * with no reset is easy to get lost in on a 5000 px image.
 */
@Composable
private fun ExportPreviewScreen(
    stitched: dev.longshot.core.Stitched,
    preview: Bitmap?,
    mode: PreviewPurpose,
    onConfirm: () -> Unit,
    onClose: () -> Unit,
) {
    var zoom by remember { mutableFloatStateOf(1f) }
    // System back must CLOSE this view, not leave the activity: the user is inside a
    // full-screen overlay of the editor, so back at this level means "go back to the
    // editor". Registered before any child handlers so it always applies here.
    androidx.activity.compose.BackHandler(enabled = true) { onClose() }

    // Hide the system bars while this view is open so the image gets the whole
    // viewport, and PUT THEM BACK on exit -- leaving them hidden would break the
    // editor's layout the moment the user closes the preview. Scoped in a
    // DisposableEffect so it is restored even on rotation or an unexpected exit.
    val view = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(view) {
        val window = (view.context as? android.app.Activity)?.window
        val controller = window?.let {
            androidx.core.view.WindowCompat.getInsetsController(it, view)
        }
        controller?.let {
            it.systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat
                    .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            it.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            controller?.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
    }

    androidx.compose.material3.Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                stringResource(R.string.export_preview_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            // The hint the acceptance list pins, and the reason the zoom controls
            // exist: seams are sub-pixel effects that only show up magnified.
            Text(
                stringResource(R.string.export_preview_hint),
                style = MaterialTheme.typography.bodySmall,
            )

            // Zoom controls: a fit view cannot show a 1-2 px seam at all.
            androidx.compose.foundation.layout.Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TextButton(onClick = { zoom = (zoom / 2f).coerceAtLeast(1f) }) {
                    Text(stringResource(R.string.export_preview_zoom_out))
                }
                TextButton(onClick = { zoom = (zoom * 2f).coerceAtMost(MAX_ZOOM) }) {
                    Text(stringResource(R.string.export_preview_zoom_in))
                }
                TextButton(onClick = { zoom = 1f }) {
                    Text(stringResource(R.string.export_preview_reset_zoom))
                }
            }

            // Both axes scroll so a zoomed long image is inspectable end to end.
            // The SCROLLERS wrap the image; putting verticalScroll on the sized Image
            // itself would give it nothing to scroll, which silently pins the view to
            // the top and makes the zoom buttons useless.
            val vScroll = rememberScrollState()
            val hScroll = rememberScrollState()
            Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black)) {
                if (preview != null) {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val w = maxWidth * zoom
                        // Aspect-correct height: the stitched buffer is grayscale rows,
                        // so a plain Int division would round a tall image short.
                        val h = w * (stitched.height.toFloat() / stitched.width.toFloat())
                        Box(Modifier.fillMaxSize().verticalScroll(vScroll).horizontalScroll(hScroll)) {
                            Image(
                                bitmap = preview.asImageBitmap(),
                                contentDescription = stringResource(R.string.preview_desc_result),
                                modifier = Modifier.width(w).height(h),
                                contentScale = ContentScale.Fit,
                            )
                        }
                    }
                }
            }

            // Mode decides the footer, and ONLY the footer. In INSPECT there is no
            // export to confirm, so offering "Confirm & Export" would be a lie; the
            // whole point of entering from the thumbnail is to look and leave.
            if (mode == PreviewPurpose.EXPORT) {
                androidx.compose.foundation.layout.Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    androidx.compose.material3.OutlinedButton(
                        onClick = onClose,
                        modifier = Modifier.weight(1f).height(48.dp),
                    ) { Text(stringResource(R.string.export_preview_back)) }
                    Button(
                        onClick = onConfirm,
                        modifier = Modifier.weight(1f).height(48.dp),
                    ) { Text(stringResource(R.string.export_preview_confirm)) }
                }
            } else {
                Button(
                    onClick = onClose,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) { Text(stringResource(R.string.action_close)) }
            }
        }
    }
}

/**
 * Largest preview magnification.
 *
 * 8x is enough to read a seam on a 1080-wide stitch without turning a 40 000 px
 * export into a multi-gigabyte bitmap: the bitmap itself is never re-allocated, the
 * Image is only drawn larger.
 */
private const val MAX_ZOOM = 8f

/** ARGB bitmap from the composed grayscale rows. */
object PreviewBitmaps {
    fun of(s: dev.longshot.core.Stitched): Bitmap? = try {
        val px = IntArray(s.width * s.height)
        for (i in px.indices) {
            val v = s.data[i].toInt() and 0xFF
            px[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        Bitmap.createBitmap(px, s.width, s.height, Bitmap.Config.ARGB_8888)
    } catch (e: OutOfMemoryError) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }
}

/**
 * One crop row. A slider rather than a drag-line on the image: the image is scaled
 * to fit, so a pixel of finger travel is not a row of the source, and a mis-drag
 * silently breaks the seam with the neighbouring screen.
 */
@Composable
private fun CropSlider(
    label: String,
    rows: Int,
    max: Int,
    enabled: Boolean,
    warn: Boolean = false,
    onSet: (Int) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(
            "$label: $rows",
            style = MaterialTheme.typography.bodySmall,
            color = if (warn) MaterialTheme.colorScheme.error else Color.Unspecified,
        )
        Slider(
            value = rows.coerceIn(0, max).toFloat(),
            onValueChange = { onSet(it.toInt()) },
            valueRange = 0f..(max.coerceAtLeast(1)).toFloat(),
            enabled = enabled && max > 0,
        )
    }
}
