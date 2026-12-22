package com.example.feeder.feed

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Hides the system bars while persistent fullscreen mode is active and
 * restores the previous window state on exit or disposal. Kept separate from
 * [FullscreenVideoOverlay] because the feed now stays live (scrollable pager,
 * gestures and overlays) underneath fullscreen mode.
 */
@Composable
internal fun FullscreenSystemBars(enabled: Boolean) {
    if (!enabled) return
    val context = LocalContext.current
    val view = LocalView.current
    val activity = rememberActivity(context)
    DisposableEffect(activity, view) {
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
        }
    }
}

@Composable
private fun rememberActivity(context: Context): Activity? =
    androidx.compose.runtime.remember(context) { context.findActivity() }

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
