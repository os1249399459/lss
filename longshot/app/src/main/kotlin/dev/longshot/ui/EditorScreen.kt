package dev.longshot.ui

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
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
                Image(
                    bitmap = previewBmp.asImageBitmap(),
                    contentDescription = stringResource(R.string.preview_desc_result),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(420.dp),
                    contentScale = ContentScale.Fit,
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
