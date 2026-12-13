package com.example.feeder.feed

import android.view.LayoutInflater
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.windowsizeclass.WindowSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.example.feeder.R

/**
 * Phase 1 vertical video feed.
 *
 * Compact width: full-screen [VerticalPager]. Expanded width (Galaxy Z Fold 6
 * inner screen): 60/40 two-pane split with a placeholder side panel — the
 * algorithm transparency panel lands in Phase 3.
 */
@Composable
fun VideoFeedScreen(
    windowSizeClass: WindowSizeClass,
    modifier: Modifier = Modifier,
) {
    if (windowSizeClass.widthSizeClass == WindowWidthSizeClass.Expanded) {
        Row(modifier = modifier.fillMaxSize()) {
            VideoPager(modifier = Modifier.weight(0.6f))
            SidePanel(modifier = Modifier.weight(0.4f))
        }
    } else {
        VideoPager(modifier = modifier.fillMaxSize())
    }
}

@Composable
private fun VideoPager(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val urls = TestVideos.urls

    var isBuffering by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    // One shared player for the whole feed; each settled page swaps in its media item.
    val player = remember {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_ONE
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    isBuffering = playbackState == Player.STATE_BUFFERING
                    if (playbackState == Player.STATE_READY) errorMessage = null
                }

                override fun onPlayerErrorChanged(error: PlaybackException?) {
                    if (error != null) {
                        isBuffering = false
                        errorMessage = error.message ?: "Unknown playback error"
                    }
                }
            })
        }
    }
    DisposableEffect(player) {
        onDispose { player.release() }
    }

    val pagerState = rememberPagerState(pageCount = { urls.size })

    // Back-to-back playback: as soon as a swipe settles, load and play that page.
    LaunchedEffect(pagerState.settledPage) {
        errorMessage = null
        player.setMediaItem(MediaItem.fromUri(urls[pagerState.settledPage]))
        player.prepare()
        player.seekToDefaultPosition()
        player.play()
    }

    VerticalPager(
        state = pagerState,
        modifier = modifier.fillMaxSize(),
    ) { page ->
        VideoPage(
            url = urls[page],
            isActive = page == pagerState.settledPage,
            player = player,
            isBuffering = isBuffering,
            errorMessage = errorMessage,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun VideoPage(
    url: String,
    isActive: Boolean,
    player: ExoPlayer,
    isBuffering: Boolean,
    errorMessage: String?,
    modifier: Modifier = Modifier,
) {
    // Handle on the inflated view so the player surface can be released on dispose.
    val playerView = remember { mutableStateOf<PlayerView?>(null) }
    DisposableEffect(Unit) {
        onDispose { playerView.value?.player = null }
    }

    Box(modifier = modifier.background(Color.Black)) {
        AndroidView(
            factory = { ctx ->
                LayoutInflater.from(ctx)
                    .inflate(R.layout.texture_player_view, null, false) as PlayerView
            },
            update = { view ->
                playerView.value = view
                // Only the settled page owns the player surface. Attaching the same
                // player to several pager pages at once makes them steal the surface
                // from each other, which shows up as a black screen.
                view.player = if (isActive) player else null
            },
            modifier = Modifier.fillMaxSize(),
        )
        if (isActive) {
            if (isBuffering && errorMessage == null) {
                CircularProgressIndicator(
                    color = Color.White,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
            errorMessage?.let { message ->
                Text(
                    text = message,
                    color = Color.Red,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(16.dp),
                )
            }
        }
        Text(
            text = url,
            color = Color.White,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(16.dp),
        )
    }
}

@Composable
private fun SidePanel(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Feed info", style = MaterialTheme.typography.titleMedium)
        Text(
            text = "Two-pane layout for expanded screens (Galaxy Z Fold 6 inner display). " +
                "Match breakdown, mood dial and feedback buttons land in Phase 3.",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
