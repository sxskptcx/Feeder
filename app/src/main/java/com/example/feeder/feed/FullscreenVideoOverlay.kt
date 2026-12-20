package com.example.feeder.feed

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.abs
import kotlin.math.max

/**
 * Immersive fullscreen player overlay.
 *
 * Uses the feed's shared ExoPlayer/PlayerView (moved to fill the window by the
 * parent), hides the system bars, supports rotation, tap-to-pause and
 * two-finger pinch zoom with a snap to fill. Exiting or scrolling resets the
 * zoom/pan on the shared PlayerView.
 */
@Composable
internal fun FullscreenVideoOverlay(
    feed: FeedController,
    title: String,
    creator: String,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val activity = remember(context) { context.findActivity() }

    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    val videoAspect = feed.videoAspect
    val fillScale = remember(containerSize, videoAspect) {
        FullscreenZoomPolicy.fillScaleForAspect(
            containerSize.width.toFloat(),
            containerSize.height.toFloat(),
            videoAspect,
        )
    }
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var lastFillScale by remember { mutableFloatStateOf(fillScale) }

    // Keep a previously chosen zoom relative to fill when the screen is
    // rotated: at-fit stays fit, at-fill stays fill, beyond-fill stays beyond.
    LaunchedEffect(fillScale, containerSize) {
        if (abs(fillScale - lastFillScale) > 0.02f) {
            val oldFill = lastFillScale
            zoom = when {
                FullscreenZoomPolicy.isAtFit(zoom) -> 1f
                abs(zoom - oldFill) <= 0.03f -> fillScale
                zoom > oldFill -> max(fillScale, zoom * (fillScale / oldFill))
                else -> FullscreenZoomPolicy.snap(zoom, fillScale, zoom)
            }
            pan = Offset.Zero
            lastFillScale = fillScale
        }
        if (containerSize.width > 0 && containerSize.height > 0) {
            val (x, y) = FullscreenZoomPolicy.clampOffset(
                pan.x,
                pan.y,
                zoom,
                containerSize.width.toFloat(),
                containerSize.height.toFloat(),
                videoAspect,
            )
            pan = Offset(x, y)
        }
    }

    // Read the states during composition so zoom/pan changes trigger
    // recomposition, then apply them directly to the shared TextureView-backed
    // PlayerView (pivot explicitly centered in FeedController).
    val appliedScale = zoom
    val appliedPan = pan
    SideEffect {
        feed.setPlayerTransform(appliedScale, appliedPan.x, appliedPan.y)
    }

    DisposableEffect(Unit) {
        val previousOrientation = activity?.requestedOrientation
        val window = activity?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        val previousBehavior = controller?.systemBarsBehavior
        controller?.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            if (controller != null && previousBehavior != null) {
                controller.systemBarsBehavior = previousBehavior
            }
            if (activity != null && previousOrientation != null) {
                activity.requestedOrientation = previousOrientation
            }
            feed.resetPlayerTransform()
        }
    }

    BackHandler(onBack = onExit)

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it },
    ) {
        // Gesture surface: two-finger pinch/pan, one-finger pan when zoomed,
        // single tap toggles play/pause. Buttons above consume their own taps.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(fillScale, videoAspect, containerSize) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = true)
                        val gestureStartScale = zoom
                        var maxPointers = 1
                        var moved = false
                        var event: androidx.compose.ui.input.pointer.PointerEvent
                        do {
                            event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            maxPointers = max(maxPointers, pressed.size)
                            if (pressed.size > 1) {
                                val zoomChange = event.calculateZoom()
                                val panChange = event.calculatePan()
                                if (abs(zoomChange - 1f) > 0.0001f ||
                                    panChange.getDistance() > 0.5f
                                ) {
                                    moved = true
                                }
                                zoom = FullscreenZoomPolicy.clampScale(
                                    zoom * zoomChange,
                                    fillScale,
                                )
                                if (zoom > 1.001f && panChange != Offset.Zero) {
                                    val (x, y) = FullscreenZoomPolicy.clampOffset(
                                        pan.x + panChange.x,
                                        pan.y + panChange.y,
                                        zoom,
                                        containerSize.width.toFloat(),
                                        containerSize.height.toFloat(),
                                        videoAspect,
                                    )
                                    pan = Offset(x, y)
                                }
                                event.changes.forEach {
                                    if (it.positionChanged()) it.consume()
                                }
                            } else if (pressed.size == 1) {
                                val change = pressed.first()
                                val delta = change.positionChange()
                                if (delta.getDistance() > 0.5f) {
                                    moved = true
                                    if (!FullscreenZoomPolicy.isAtFit(zoom)) {
                                        val (x, y) = FullscreenZoomPolicy.clampOffset(
                                            pan.x + delta.x,
                                            pan.y + delta.y,
                                            zoom,
                                            containerSize.width.toFloat(),
                                            containerSize.height.toFloat(),
                                            videoAspect,
                                        )
                                        pan = Offset(x, y)
                                        change.consume()
                                    }
                                }
                            }
                        } while (event.changes.any { it.pressed })

                        if (maxPointers > 1 || moved) {
                            val snapped = FullscreenZoomPolicy.snap(
                                zoom,
                                fillScale,
                                gestureStartScale,
                            )
                            zoom = snapped
                            pan = if (snapped <= 1.001f) {
                                Offset.Zero
                            } else {
                                val (x, y) = FullscreenZoomPolicy.clampOffset(
                                    pan.x,
                                    pan.y,
                                    snapped,
                                    containerSize.width.toFloat(),
                                    containerSize.height.toFloat(),
                                    videoAspect,
                                )
                                Offset(x, y)
                            }
                        } else {
                            feed.player.playWhenReady = !feed.player.playWhenReady
                        }
                    }
                },
        )

        if (feed.isBuffering) {
            CircularProgressIndicator(
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(36.dp),
            )
        } else if (!feed.isPlaying && feed.playbackError == null) {
            PlayAffordance(Modifier.align(Alignment.Center))
        }

        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title.ifBlank { "Video" },
                    color = Color.White,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (creator.isNotBlank()) {
                    Text(
                        text = creator,
                        color = Color.White.copy(alpha = 0.75f),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(
                onClick = { rotateActivity(activity) },
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = "Rotate video",
                    tint = Color.White,
                )
            }
            IconButton(
                onClick = onExit,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Exit fullscreen",
                    tint = Color.White,
                )
            }
        }

        Surface(
            color = Color.Black.copy(alpha = 0.5f),
            shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 20.dp),
        ) {
            Text(
                text = "Pinch to zoom · Tap to pause",
                color = Color.White.copy(alpha = 0.8f),
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            )
        }
    }
}

/** Four-corner fullscreen glyph (material-icons-core has no fullscreen icon). */
@Composable
internal fun FullscreenGlyph(
    modifier: Modifier = Modifier,
    tint: Color = Color.White,
) {
    Canvas(modifier = modifier) {
        val s = size.minDimension
        if (s <= 0f) return@Canvas
        val stroke = s * 0.11f
        val arm = s * 0.28f
        val inset = stroke / 2f
        fun corner(x: Float, y: Float, dx: Float, dy: Float) {
            drawLine(
                color = tint,
                start = Offset(x, y),
                end = Offset(x + dx * arm, y),
                strokeWidth = stroke,
                cap = androidx.compose.ui.graphics.StrokeCap.Round,
            )
            drawLine(
                color = tint,
                start = Offset(x, y),
                end = Offset(x, y + dy * arm),
                strokeWidth = stroke,
                cap = androidx.compose.ui.graphics.StrokeCap.Round,
            )
        }
        corner(inset, inset, 1f, 1f)
        corner(s - inset, inset, -1f, 1f)
        corner(inset, s - inset, 1f, -1f)
        corner(s - inset, s - inset, -1f, -1f)
    }
}

private fun rotateActivity(activity: Activity?) {
    activity ?: return
    val landscape = activity.resources.configuration.orientation ==
        Configuration.ORIENTATION_LANDSCAPE
    activity.requestedOrientation = if (landscape) {
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    } else {
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
