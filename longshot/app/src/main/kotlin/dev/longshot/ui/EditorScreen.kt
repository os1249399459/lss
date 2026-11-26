package dev.longshot.ui

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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

    LaunchedEffect(state.cropWarning) {
        state.cropWarning?.let {
            snackbar.showSnackbar(it)
            viewModel.clearMessage()
        }
    }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            viewModel.clearMessage()
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Edit long image") }) },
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
                "${state.screens.count { !it.removedForUi }}/${PostSession.MAX_SCREENS} screens" +
                    " · tap Crop to trim a screen's top or bottom",
                style = MaterialTheme.typography.bodySmall,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onPick, enabled = !state.atCap && !state.busy) {
                    Text("Pick screenshots")
                }
                OutlinedButton(onClick = onCapture, enabled = !state.atCap && !state.busy) {
                    Text("Capture screen")
                }
            }

            // Crop editor for the selected screen, or the seam preview.
            val active = state.activeScreen
            if (active >= 0) {
                val s = state.screens.getOrNull(active)
                if (s != null) {
                    Card(Modifier.fillMaxWidth()) {
                        Text(
                            "Screen ${active + 1} — choose the line to drag",
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(8.dp),
                        )
                    }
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
                    // Plain single button per allowed edge, no Card and no weight:
                    // the Card+weight(1f)+fillMaxHeight combination composed (proved
                    // by the log) but measured to zero height inside this scrolling
                    // column, so nothing was drawn. A plain Button always has an
                    // intrinsic height.
                    Box(Modifier.fillMaxWidth().height(56.dp)) {
                      Row(Modifier.fillMaxSize()) {
                        for (e in allowed) {
                        val label = if (e == CropEdge.Top) "Edit TOP line" else "Edit BOTTOM line"
                        val isActive = e == edge
                        val onClick = { viewModel.setActiveEdge(e) }
                        if (isActive) {
                            Button(
                                onClick = onClick,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("$label (selected)", maxLines = 1) }
                        } else {
                            OutlinedButton(
                                onClick = onClick,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(label, maxLines = 1) }
                        }
                        }
                      }
                    }
                    Text(
                        "MARKER-BEFORE-CROP-EDITOR",
                        color = Color.Red,
                        fontWeight = FontWeight.Bold,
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
                            Text("top −10", maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = { viewModel.nudgeTop(active, 10) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("top +10", maxLines = 1)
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
                            Text("bot −10", maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = { viewModel.nudgeBottom(active, 10) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("bot +10", maxLines = 1)
                        }
                    }
                    TextButton(onClick = { viewModel.selectScreen(-1) }) {
                        Text("← back to preview")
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
                    Text("No preview yet", style = MaterialTheme.typography.bodySmall)
                }
            }

            state.result?.let { r ->
                Text(
                    "${r.stitched.width}×${r.stitched.height} " +
                        "· ${r.liveScreenIndices.size} screens" +
                        if (r.flags.truncated) " · TRUNCATED" else "",
                    fontWeight = FontWeight.SemiBold,
                )
            }

            FlagsBanner(
                flags = state.flags.activeKeys(),
                onConfirm = if (state.exportNeedsConfirm) {
                    { viewModel.confirmPolicy() }
                } else null,
            )

            Text("Screens", fontWeight = FontWeight.SemiBold)
            state.screens.forEachIndexed { i, s ->
                ScreenRow(
                    index = i,
                    label = if (s.removedForUi) "${s.id.removeSuffix("#removed")} (removed)"
                    else s.id,
                    usedRows = s.usedRows,
                    userEdited = s.userEdited,
                    isFirst = i == 0,
                    isLast = i == state.screens.lastIndex,
                    canRemove = state.canRemove && !s.removedForUi,
                    onMoveUp = { viewModel.move(i, (i - 1).coerceAtLeast(0)) },
                    onMoveDown = { viewModel.move(i, (i + 1).coerceAtMost(state.screens.lastIndex)) },
                    onRemove = {
                        if (s.removedForUi) viewModel.restore(i) else viewModel.remove(i)
                    },
                    onSelect = { viewModel.selectScreen(i) },
                )
            }

            Button(
                onClick = { preview?.let(onExport) },
                enabled = preview != null && !state.exportBlocked,
                modifier = Modifier.fillMaxWidth().height(48.dp),
            ) {
                Text(
                    when {
                        state.exportBlocked -> "Export blocked by policy"
                        state.exportNeedsConfirm -> "Confirm above to export"
                        else -> "Export PNG"
                    }
                )
            }

            if (state.flags.anyFailure) {
                Text(
                    "Marked results are burned into the exported image: " +
                        state.flags.activeKeys().joinToString().replace('_', ' '),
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
