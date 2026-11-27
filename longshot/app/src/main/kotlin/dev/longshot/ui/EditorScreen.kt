package dev.longshot.ui

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
    onCapture: () -> Unit,
    onExport: (Bitmap) -> Unit,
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
        // One button, and for a nested-image seam the message carries no "adjust the
        // crop" advice: there is no overlap to adjust, so the only remedy is a
        // re-capture. The wording is pinned by the acceptance list.
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { /* blocking by design: no dismiss */ },
            title = { Text(stringResource(R.string.seam_error_title)) },
            text = {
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
            },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissSeamError() }) {
                    Text(stringResource(R.string.action_ok))
                }
            },
        )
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

            // Persistent, non-blocking: the cap did something irreversible, so the
            // notice stays for as long as the result does. Export remains allowed.
            state.truncationNotice?.let { (screens, dropped) ->
                Card(
                    Modifier.fillMaxWidth(),
                    colors = androidx.compose.material3.CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                    ),
                ) {
                    Text(
                        stringResource(R.string.truncation_notice, screens, dropped),
                        modifier = Modifier.padding(10.dp),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onPick, enabled = !state.atCap && !state.busy) {
                    Text(stringResource(R.string.pick_screenshots))
                }
                OutlinedButton(onClick = onCapture, enabled = !state.atCap && !state.busy) {
                    Text(stringResource(R.string.capture_screen))
                }
            }

            // Crop editor for the selected screen, or the seam preview.
            val active = state.activeScreen
            if (active >= 0) {
                val s = state.screens.getOrNull(active)
                if (s != null) {
                    // Which edges this screen may edit. The first screen's job is the
                    // top chrome (status bar, header); the last one's is the reply
                    // box. Offering both everywhere is what made "nearest line"
                    // ambiguous when both lines sat on the image edges.
                    val isFirst = active == 0
                    val isLast = active == state.screens.lastIndex
                    val allowed: Set<CropEdge> = when {
                        isFirst && isLast -> setOf(CropEdge.Top, CropEdge.Bottom)
                        isFirst -> setOf(CropEdge.Top)
                        isLast -> setOf(CropEdge.Bottom)
                        else -> setOf(CropEdge.Top, CropEdge.Bottom)
                    }
                    val edge = state.activeEdge.takeIf { allowed.contains(it) }
                        ?: allowed.first()
                    android.util.Log.i(
                        "EditorUi",
                        "active=$active allowed=$allowed edge=$edge",
                    )
                    CropLineEditor(
                        bitmap = s.bitmap,
                        top = s.keep.top,
                        bottom = s.keep.bottom,
                        onTopChange = { viewModel.setTop(active, it) },
                        onBottomChange = { viewModel.setBottom(active, it) },
                        activeEdge = edge,
                        onActiveEdgeChange = { viewModel.setActiveEdge(it) },
                        allowedEdges = allowed,
                    )
                    // Two rows of two: four buttons in one row overflowed the width
                    // and the last one wrapped to a single character per line.
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { viewModel.nudgeTop(active, -10) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.nudge_top_minus), maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = { viewModel.nudgeTop(active, 10) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.nudge_top_plus), maxLines = 1)
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { viewModel.nudgeBottom(active, -10) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.nudge_bottom_minus), maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = { viewModel.nudgeBottom(active, 10) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.nudge_bottom_plus), maxLines = 1)
                        }
                    }
                    TextButton(onClick = { viewModel.selectScreen(-1) }) {
                        Text(stringResource(R.string.action_back_to_preview))
                    }
                }
            } else {
                val previewBmp = preview
                if (previewBmp != null) {
                    SeamPreview(
                        bitmap = previewBmp,
                        seams = state.seams,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Text(
                        stringResource(R.string.no_preview),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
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

            Text(stringResource(R.string.label_screens), fontWeight = FontWeight.SemiBold)
            state.screens.forEachIndexed { i, s ->
                ScreenRow(
                    index = i,
                    label = if (s.removedForUi) {
                        stringResource(
                            R.string.screen_removed,
                            s.id.removeSuffix("#removed"),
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
                    onSelect = { viewModel.selectScreen(i) },
                )
            }

            Button(
                onClick = { preview?.let(onExport) },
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
