package com.example.feeder.ui.components

import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Fred — the Feeder loading mascot. A rounded, blocky lowercase-"f" dino
 * drawn with pure Compose Canvas paths in a 100 x 180 viewBox.
 *
 * All colours default to pure #FFFFFF art on a transparent layer; callers
 * can opt into a pure #000000 backing box with [showBackground]. The mascot
 * draws into a single off-screen layer so the eye and closed-mouth seam are
 * real [BlendMode.Clear] cutouts that reveal whatever surface is behind it.
 */
@Composable
fun FredLoadingMascot(
    modifier: Modifier = Modifier,
    size: Dp = 64.dp,
    color: Color = Color.White,
    showBackground: Boolean = false,
    backgroundColor: Color = Color.Black,
    contentDescription: String? = "Loading",
) {
    val transition = rememberInfiniteTransition(label = "fred_loading")

    val offsetY by transition.animateFloat(
        initialValue = 0f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 750
                0f at 0
                -0.18f at 110 using FastOutSlowInEasing
                -0.34f at 280 using LinearOutSlowInEasing
                -0.24f at 430 using LinearEasing
                0f at 570 using FastOutLinearInEasing
                0f at 650 using LinearEasing
                0f at 750
            },
            repeatMode = RepeatMode.Restart,
        ),
        label = "fred_offsetY",
    )
    val scaleY by transition.animateFloat(
        initialValue = 0.86f,
        targetValue = 0.86f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 750
                0.86f at 0
                1.08f at 100 using FastOutSlowInEasing
                1.00f at 280 using LinearOutSlowInEasing
                0.93f at 440 using LinearEasing
                0.84f at 570 using FastOutLinearInEasing
                0.80f at 640 using FastOutSlowInEasing
                0.86f at 750 using LinearOutSlowInEasing
            },
            repeatMode = RepeatMode.Restart,
        ),
        label = "fred_scaleY",
    )
    val scaleX by transition.animateFloat(
        initialValue = 1.09f,
        targetValue = 1.09f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 750
                1.09f at 0
                0.94f at 100 using FastOutSlowInEasing
                1.00f at 280 using LinearOutSlowInEasing
                1.04f at 440 using LinearEasing
                1.11f at 570 using FastOutLinearInEasing
                1.14f at 640 using FastOutSlowInEasing
                1.09f at 750 using LinearOutSlowInEasing
            },
            repeatMode = RepeatMode.Restart,
        ),
        label = "fred_scaleX",
    )
    val mouthOpen by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 0.35f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 750
                0.35f at 0
                1.00f at 130 using FastOutSlowInEasing
                1.00f at 300 using LinearEasing
                0.00f at 510 using FastOutSlowInEasing
                0.00f at 650 using LinearEasing
                0.35f at 750 using LinearOutSlowInEasing
            },
            repeatMode = RepeatMode.Restart,
        ),
        label = "fred_mouthOpen",
    )

    val basePath = remember { buildFredBasePath() }
    val headPath = remember { buildFredHeadPath() }
    val eyePath = remember { buildFredEyePath() }
    val seamPath = remember { buildFredSeamPath() }

    Box(
        modifier = modifier
            .size(size)
            .background(if (showBackground) backgroundColor else Color.Transparent)
            .semantics {
                if (contentDescription != null) {
                    this.contentDescription = contentDescription
                }
            },
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen },
        ) {
            val side = this.size.minDimension
            val unit = side * RESTING_HEIGHT_FRACTION / FRED_BODY_HEIGHT_UNITS
            val groundY = side * GROUND_FRACTION
            val footAnchorX = side * 0.5f + (FOOT_ANCHOR_X - VIEWBOX_CENTER_X) * unit
            val jumpPx = offsetY * side * RESTING_HEIGHT_FRACTION

            val mouth = mouthOpen.coerceIn(0f, 1f)
            val closed = 1f - mouth
            val seamAlpha = ((CLOSED_SEAM_THRESHOLD - mouth) / CLOSED_SEAM_THRESHOLD)
                .coerceIn(0f, 1f)

            withTransform({
                translate(left = footAnchorX, top = groundY + jumpPx)
                scale(scaleX = unit * scaleX, scaleY = unit * scaleY, pivot = Offset.Zero)
                translate(left = -FOOT_ANCHOR_X, top = -FOOT_BOTTOM_Y)
            }) {
                // Lower body: spine, U-foot and lower jaw. Pivots up slightly
                // toward the upper jaw as the mouth closes.
                withTransform({ rotate(degrees = -6f * closed, pivot = Offset(48f, 112f)) }) {
                    // Rounded shoulder joint hides the head seam at any angle.
                    drawCircle(color = color, radius = 24f, center = Offset(26f, 52f))
                    drawPath(path = basePath, color = color)
                }

                // Upper head + snout: rotates clockwise around the back neck
                // and settles down 18 units so the bite lands cleanly shut.
                withTransform({
                    translate(left = 0f, top = 18f * closed)
                    rotate(degrees = 26f * closed, pivot = Offset(26f, 48f))
                }) {
                    drawPath(path = headPath, color = color)

                    // Happy closed-arch eye cutout; arch flattens a touch as
                    // the head nods down.
                    withTransform({
                        scale(scaleX = 1f, scaleY = 1f - 0.35f * closed, pivot = Offset(58f, 34f))
                    }) {
                        drawPath(
                            path = eyePath,
                            color = Color.Black,
                            style = Stroke(width = 5.5f, cap = StrokeCap.Round),
                            blendMode = BlendMode.Clear,
                        )
                    }

                    if (seamAlpha > 0f) {
                        drawPath(
                            path = seamPath,
                            color = Color.Black,
                            alpha = seamAlpha,
                            style = Stroke(width = 3.5f, cap = StrokeCap.Round),
                            blendMode = BlendMode.Clear,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Full-surface pure #000000 loading overlay with centered #FFFFFF Fred and an
 * optional muted caption underneath.
 */
@Composable
fun FredLoadingOverlay(
    modifier: Modifier = Modifier,
    mascotSize: Dp = 96.dp,
    backgroundColor: Color = Color.Black,
    label: String? = null,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(backgroundColor),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FredLoadingMascot(
                size = mascotSize,
                color = Color.White,
                showBackground = false,
            )
            if (label != null) {
                Text(
                    text = label,
                    color = Color.White.copy(alpha = 0.8f),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

private const val VIEWBOX_CENTER_X = 50f
private const val FOOT_ANCHOR_X = 25.5f
private const val FOOT_BOTTOM_Y = 178f
private const val FRED_BODY_HEIGHT_UNITS = 178f
private const val RESTING_HEIGHT_FRACTION = 0.64f
private const val GROUND_FRACTION = 0.92f
private const val CLOSED_SEAM_THRESHOLD = 0.30f

/**
 * Base body + stem + U-foot + lower jaw, in 100 x 180 mascot coordinates.
 * The top edge closes inside the hinge circle so no gap can appear.
 */
private fun buildFredBasePath(): Path = Path().apply {
    moveTo(2f, 47f)
    lineTo(2f, 156f)
    cubicTo(2f, 166f, 9f, 178f, 24f, 178f)
    cubicTo(36f, 178f, 46f, 170f, 49f, 151f)
    lineTo(50f, 122f)
    cubicTo(60f, 122f, 70f, 121f, 78f, 119f)
    cubicTo(86f, 118f, 91f, 111f, 91f, 100f)
    cubicTo(91f, 95f, 88f, 93f, 84f, 93f)
    cubicTo(79f, 93f, 74f, 93f, 69f, 93f)
    cubicTo(61f, 93f, 55f, 90f, 51f, 84f)
    cubicTo(44f, 79f, 40f, 73f, 40f, 67f)
    lineTo(40f, 56f)
    quadraticTo(40f, 53.5f, 43f, 52f)
    close()
}

/** Upper head + forehead + snout (open-mouth roof), 100 x 180 coords. */
private fun buildFredHeadPath(): Path = Path().apply {
    moveTo(47f, 0f)
    cubicTo(39f, 0f, 30f, 2f, 22f, 7f)
    cubicTo(14f, 13f, 6f, 20f, 4f, 27f)
    cubicTo(2f, 34f, 2f, 41f, 2f, 47f)
    lineTo(8f, 58f)
    quadraticTo(18f, 63f, 30f, 60f)
    lineTo(43f, 52f)
    cubicTo(48f, 53f, 53f, 54f, 58f, 54f)
    cubicTo(65f, 54f, 72f, 54f, 78f, 54f)
    cubicTo(85f, 54f, 90f, 53f, 94f, 51f)
    cubicTo(97f, 49f, 98.5f, 46f, 98f, 42f)
    cubicTo(97.6f, 39f, 97.5f, 36f, 97f, 33f)
    cubicTo(96f, 27f, 93f, 21f, 89f, 17f)
    cubicTo(83f, 11f, 77f, 6f, 69f, 3f)
    cubicTo(62f, 1f, 55f, 0f, 47f, 0f)
    close()
}

/** Happy closed-arch eye (upside-down U). */
private fun buildFredEyePath(): Path = Path().apply {
    moveTo(48f, 34f)
    quadraticTo(58f, 18f, 68f, 34f)
}

/** Closed bite seam along the bottom of the upper jaw. */
private fun buildFredSeamPath(): Path = Path().apply {
    moveTo(43f, 53.5f)
    cubicTo(49f, 54.5f, 54f, 55.5f, 59f, 55.5f)
    cubicTo(67f, 55.5f, 73f, 55f, 80f, 53.5f)
}

@Preview(name = "Fred Loading", widthDp = 180, heightDp = 220, showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun FredLoadingMascotPreview() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        FredLoadingMascot(size = 120.dp)
    }
}
