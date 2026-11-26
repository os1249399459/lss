package dev.longshot.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.longshot.core.PostSession

/** ARGB bitmap for preview/export. Caller owns it and must recycle it. */
private fun dev.longshot.core.Stitched.toBitmapOrNull(): Bitmap? = try {
    Bitmap.createBitmap(
        IntArray(width * height) { i ->
            val v = data[i].toInt() and 0xFF
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        },
        width, height, Bitmap.Config.ARGB_8888,
    )
} catch (e: OutOfMemoryError) {
    null
} catch (e: IllegalArgumentException) {
    null
}

/**
 * Compose UI for one post.
 *
 * Two rules are visible in the layout on purpose:
 * - the 5-screen cap is shown as a counter and the picker stops at it;
 * - a truncated or unreliable result is stated in the status line AND burned
 *   into the exported image by the core, so it survives sharing.
 */
// TopAppBar is annotated @ExperimentalMaterial3Api in the pinned material3;
// opt-in here rather than bumping the artifact.
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun StitchScreen(
    viewModel: StitchViewModel,
    onPick: () -> Unit,
    onCapture: () -> Unit,
    onExport: (Bitmap) -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    // One bitmap per composed result; recycled when a new one replaces it so a
    // session of several stitches cannot creep up the heap.
    val previewBitmap = remember(state.preview) { state.preview?.toBitmapOrNull() }
    androidx.compose.runtime.DisposableEffect(previewBitmap) {
        onDispose { previewBitmap?.recycle() }
    }

    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            viewModel.clearMessage()
        }
    }
    LaunchedEffect(state.error) {
        state.error?.let {
            snackbar.showSnackbar(it)
            viewModel.clearMessage()
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("LongShot — one post") }) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Pick up to ${PostSession.MAX_SCREENS} screenshots of ONE post detail page, " +
                    "in reading order.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "Selected ${state.screenCount}/${PostSession.MAX_SCREENS}",
                fontWeight = FontWeight.SemiBold,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onPick, enabled = !state.atCap && !state.storing) {
                    Text("Pick screenshots")
                }
                OutlinedButton(onClick = onCapture, enabled = !state.atCap && !state.storing) {
                    Text("Capture screen")
                }
            }

            if (state.shots.isNotEmpty()) {
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    itemsIndexed(state.shots) { index, uri ->
                        Card(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                            Row(
                                Modifier.fillMaxWidth().padding(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("${index + 1}.", Modifier.width(28.dp))
                                Text(
                                    uri.substringAfterLast('/').take(28),
                                    Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                TextButton(
                                    onClick = { viewModel.move(index, (index - 1).coerceAtLeast(0)) },
                                    enabled = index > 0,
                                ) { Text("↑") }
                                TextButton(
                                    onClick = {
                                        viewModel.move(index, (index + 1).coerceAtMost(state.shots.lastIndex))
                                    },
                                    enabled = index < state.shots.lastIndex,
                                ) { Text("↓") }
                                TextButton(onClick = { viewModel.removeAt(index) }) { Text("✕") }
                            }
                        }
                    }
                }
            }

            state.result?.let { result ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            buildString {
                                append("${result.screenCount} screens · ")
                                append("${result.stitched?.width}×${result.stitched?.height}")
                            },
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (result.truncated) {
                            Text(
                                "TRUNCATED at ${PostSession.MAX_SCREENS} screens — " +
                                    "the marker is part of the image.",
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        if (result.unreliable) {
                            Text(
                                "Some screens could not be aligned and were kept whole. " +
                                    "Check for a duplicated block before exporting.",
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        state.policy?.let { p ->
                            if (p.unavailable.isNotEmpty()) {
                                Text(
                                    "Content check did not run (${p.unavailable.joinToString()}). " +
                                        "Confirm to export anyway.",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                if (!state.policyOverridden) {
                                    TextButton(onClick = { viewModel.confirmPolicy() }) {
                                        Text("I understand — allow export")
                                    }
                                }
                            }
                            val rejected = p.results.any {
                                it.second is dev.longshot.core.policy.PolicyResult.Rejected
                            }
                            if (rejected) {
                                Text(
                                    "Export blocked by the content policy.",
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }

                previewBitmap?.let { bmp ->
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(320.dp)
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                    ) {
                        // The long image can be 5000+ px tall: fit it to width and
                        // let it be cropped by the box. Wrapping it in a scroll
                        // container would nest inside the LazyColumn.
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "Stitched preview",
                            modifier = Modifier.fillMaxWidth(),
                            contentScale = ContentScale.FillWidth,
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { previewBitmap?.let(onExport) },
                        enabled = !state.exportBlocked && previewBitmap != null,
                    ) { Text("Export PNG") }
                    Spacer(Modifier.size(4.dp))
                }
                if (state.exportBlocked) {
                    Text(
                        "Export is blocked until the check is confirmed or passes.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
