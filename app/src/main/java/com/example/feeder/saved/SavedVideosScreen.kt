@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)


package com.example.feeder.saved

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.Util
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.PlayerView
import coil3.compose.AsyncImage
import com.example.feeder.R
import com.example.feeder.feed.BoundedRangeDataSourceFactory
import com.example.feeder.feed.ResolvedStream
import com.example.feeder.feed.StreamResolver
import com.example.feeder.repository.FeedRepository
import com.example.feeder.storage.StoredSavedLink
import com.example.feeder.ui.components.FredLoadingOverlay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Saved Videos page: compact list of links saved on this device + the
 * dedicated, isolated player for one saved link.
 *
 * The parent feed remains composed underneath (its PagerState/index/pool are
 * never mutated); this screen owns its own LazyListState passed from the
 * parent, so returning from the player restores the exact scroll position and
 * closing the page returns to the untouched feed.
 */
@Composable
internal fun SavedVideosScreen(
    repository: FeedRepository,
    links: List<StoredSavedLink>,
    listState: LazyListState,
    onLinksChanged: (List<StoredSavedLink>) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var playingUrl by rememberSaveable { mutableStateOf<String?>(null) }
    var playingSnapshot by remember { mutableStateOf<StoredSavedLink?>(null) }
    var removedInPlayerUrl by remember { mutableStateOf<String?>(null) }
    val playerLink = playingUrl?.let { url ->
        links.firstOrNull { it.pageUrl == url }
            ?: playingSnapshot?.takeIf { it.pageUrl == url }
    }

    // Bounded background backfill runs only while this page is open. The
    // LaunchedEffect is cancelled when the page closes (or the app leaves),
    // which cancels in-flight HTTP/yt-dlp work.
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { repository.backfillSavedLinks(maxConcurrent = 3) }
        val refreshed = withContext(Dispatchers.IO) { repository.getSavedLinks() }
        onLinksChanged(refreshed)
    }

    BackHandler(enabled = playerLink == null, onBack = onClose)

    fun removeWithUndo(link: StoredSavedLink) {
        scope.launch {
            val removed = try {
                withContext(Dispatchers.IO) { repository.removeSavedLink(link.pageUrl) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (removed == null) {
                toast(context, "Couldn't update saved links")
                return@launch
            }
            val remaining = withContext(Dispatchers.IO) { repository.getSavedLinks() }
            onLinksChanged(remaining)
            var restored = false
            try {
                val result = snackbarHostState.showSnackbar(
                    message = "Removed from saved",
                    actionLabel = "Undo",
                    duration = SnackbarDuration.Short,
                )
                if (result == SnackbarResult.ActionPerformed) {
                    restored = withContext(NonCancellable + Dispatchers.IO) {
                        repository.restoreSavedLink(removed)
                    }
                    if (restored) {
                        val refreshed = withContext(Dispatchers.IO) { repository.getSavedLinks() }
                        onLinksChanged(refreshed)
                    } else {
                        toast(context, "Couldn't restore saved video")
                    }
                }
            } finally {
                if (!restored) {
                    // Undo expired (or the page closed): now the pinned
                    // thumbnail can be deleted safely; until here it stays so
                    // Undo works offline.
                    withContext(NonCancellable + Dispatchers.IO) {
                        repository.deletePinnedThumb(removed.pageUrl)
                    }
                }
            }
        }
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .displayCutoutPadding()
                        .heightIn(min = 56.dp)
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onClose) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to feed",
                        )
                    }
                    Text(
                        text = "Saved Videos",
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 4.dp),
                    )
                    if (links.isNotEmpty()) {
                        Text(
                            text = links.size.toString(),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(end = 16.dp),
                        )
                    }
                }

                if (links.isEmpty()) {
                    EmptySavedState(modifier = Modifier.weight(1f).fillMaxWidth())
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentPadding = PaddingValues(
                            start = 12.dp,
                            end = 12.dp,
                            top = 4.dp,
                            bottom = 96.dp,
                        ),
                    ) {
                        items(
                            items = links,
                            key = { it.pageUrl },
                        ) { link ->
                            SavedRow(
                                link = link,
                                onClick = {
                                    playingSnapshot = link
                                    playingUrl = link.pageUrl
                                },
                                onRemove = { removeWithUndo(link) },
                            )
                        }
                    }
                }
            }

            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding(),
            )

            playerLink?.let { link ->
                SavedVideoPlayerOverlay(
                    link = link,
                    isSaved = links.any { it.pageUrl == link.pageUrl },
                    repository = repository,
                    onToggleBookmark = { currentlySaved ->
                        scope.launch {
                            val changed = try {
                                withContext(Dispatchers.IO) {
                                    if (currentlySaved) {
                                        repository.removeSavedLink(link.pageUrl) != null
                                    } else {
                                        repository.restoreSavedLink(link)
                                    }
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                false
                            }
                            if (changed) {
                                removedInPlayerUrl = if (currentlySaved) link.pageUrl else null
                                val refreshed = withContext(Dispatchers.IO) {
                                    repository.getSavedLinks()
                                }
                                onLinksChanged(refreshed)
                            } else {
                                toast(context, "Couldn't update saved links")
                            }
                        }
                    },
                    onBack = {
                        playingUrl = null
                        playingSnapshot = null
                        // If the player bookmark was toggled off, the row is gone;
                        // only now delete its pinned miniature.
                        val removedUrl = removedInPlayerUrl
                        removedInPlayerUrl = null
                        if (removedUrl == link.pageUrl) {
                            scope.launch {
                                withContext(NonCancellable + Dispatchers.IO) {
                                    repository.deletePinnedThumb(link.pageUrl)
                                }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun EmptySavedState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        BookmarkGlyph(
            filled = false,
            modifier = Modifier.size(48.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = "No saved videos yet",
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Save a video from the feed to watch it here later.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun SavedRow(
    link: StoredSavedLink,
    onClick: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val pinnedFile = remember(link.localThumbPath, link.pageUrl) {
        link.localThumbPath?.takeIf { it.isNotBlank() }?.let { name ->
            File(File(context.filesDir, SavedLinkMetadata.THUMBS_DIR), name)
        }?.takeIf { it.isFile && it.length() > 0L }
    }
    val remoteUrl = link.thumbnailUrl?.takeIf { it.startsWith("http") }
    var pinnedFailed by remember(link.pageUrl, pinnedFile?.absolutePath) { mutableStateOf(false) }
    var remoteFailed by remember(link.pageUrl, remoteUrl) { mutableStateOf(false) }
    val model: Any? = when {
        pinnedFile != null && !pinnedFailed -> pinnedFile
        remoteUrl != null && !remoteFailed -> remoteUrl
        else -> null
    }
    val platform = remember(link.platform, link.source, link.pageUrl) {
        SavedLinkFormat.inferPlatform(link)
    }
    val tag = SavedLinkFormat.platformTag(platform)
    val duration = SavedLinkFormat.formatDuration(link.durationMs)
    val stats = SavedLinkFormat.statsLine(link)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 96.dp, max = 112.dp)
            .clickable(onClickLabel = "Open saved video", onClick = onClick)
            .semantics { role = Role.Button }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(width = 116.dp, height = 78.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            if (model != null) {
                AsyncImage(
                    model = model,
                    contentDescription = link.title.ifBlank { "Saved video thumbnail" },
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                    onError = {
                        if (model === pinnedFile) pinnedFailed = true else remoteFailed = true
                    },
                )
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    BookmarkGlyph(
                        filled = false,
                        modifier = Modifier.size(28.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    )
                }
            }
            if (tag.isNotBlank()) {
                Surface(
                    color = Color.Black.copy(alpha = 0.68f),
                    shape = RoundedCornerShape(5.dp),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(4.dp),
                ) {
                    Text(
                        text = tag,
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }
            if (duration != null) {
                Surface(
                    color = Color.Black.copy(alpha = 0.72f),
                    shape = RoundedCornerShape(5.dp),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(4.dp),
                ) {
                    Text(
                        text = duration,
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = link.title.ifBlank { "(untitled)" },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (stats.isNotBlank()) {
                Text(
                    text = stats,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = SavedLinkFormat.shortDisplayLink(link.pageUrl),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.pointerInput(link.pageUrl) {
                    detectTapGestures(
                        onTap = { openExternalLink(context, link.pageUrl) },
                        onLongPress = {
                            copyToClipboard(context, link.pageUrl)
                            toast(context, "Link copied")
                        },
                    )
                },
            )
        }
        IconButton(
            onClick = onRemove,
            modifier = Modifier.semantics { contentDescription = "Remove from saved" },
        ) {
            BookmarkGlyph(
                filled = true,
                modifier = Modifier.size(24.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun SavedVideoPlayerOverlay(
    link: StoredSavedLink,
    isSaved: Boolean,
    repository: FeedRepository,
    onToggleBookmark: (Boolean) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val player = remember(link.pageUrl) { createSavedPlayer(context) }
    var resolving by remember(link.pageUrl) { mutableStateOf(true) }
    var isReady by remember(link.pageUrl) { mutableStateOf(false) }
    var isPlaying by remember(link.pageUrl) { mutableStateOf(false) }
    var playbackError by remember(link.pageUrl) { mutableStateOf<String?>(null) }
    var positionMs by remember(link.pageUrl) { mutableLongStateOf(0L) }
    var durationMs by remember(link.pageUrl) { mutableLongStateOf(link.durationMs ?: 0L) }
    var resolvedStream by remember(link.pageUrl) { mutableStateOf<ResolvedStream?>(null) }

    val displayLink = remember(link, resolvedStream) {
        val stream = resolvedStream
        if (stream == null) link else link.copy(
            title = stream.title.takeIf { it.isNotBlank() && it != "(untitled)" } ?: link.title,
            creator = stream.creator.takeIf {
                it.isNotBlank() && it != "Unknown" && it != "Unknown creator"
            } ?: link.creator,
            durationMs = stream.durationSec.takeIf { it > 0 }?.times(1000L) ?: link.durationMs,
            viewCount = stream.viewCount.takeIf { it > 0L } ?: link.viewCount,
            likeCount = stream.likeCount.takeIf { it > 0L } ?: link.likeCount,
        )
    }
    val stats = SavedLinkFormat.statsLine(displayLink)

    DisposableEffect(player, link.pageUrl) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_READY -> {
                        isReady = true
                        resolving = false
                        playbackError = null
                    }
                    Player.STATE_ENDED -> {
                        isReady = true
                        resolving = false
                    }
                    Player.STATE_BUFFERING -> {
                        if (!isReady) resolving = true
                    }
                    else -> Unit
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlayerError(error: PlaybackException) {
                playbackError = error.message?.takeIf { it.isNotBlank() }
                    ?: "Unable to play this video"
                resolving = false
                isReady = false
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(link.pageUrl, player) {
        resolving = true
        isReady = false
        playbackError = null
        positionMs = 0L
        durationMs = link.durationMs ?: 0L
        resolvedStream = null
        try {
            val stream = StreamResolver.resolve(link.pageUrl)
            resolvedStream = stream
            withContext(Dispatchers.IO) {
                runCatching { repository.updateSavedLinkFromStream(stream) }
            }
            prepareSavedPlayer(context, player, stream)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            playbackError = "Couldn't load this video"
            resolving = false
        }
    }

    LaunchedEffect(player, link.pageUrl) {
        while (isActive) {
            if (player.playbackState != Player.STATE_IDLE) {
                val pos = player.currentPosition
                if (pos >= 0L) positionMs = pos
                val dur = player.duration
                if (dur > 0L) durationMs = dur
            }
            delay(250L)
        }
    }

    BackHandler(onBack = onBack)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        AndroidView(
            factory = { viewContext ->
                android.view.LayoutInflater.from(viewContext)
                    .inflate(R.layout.texture_player_view, null, false) as PlayerView
            },
            update = { view -> view.player = player },
            onRelease = { view -> view.player = null },
            modifier = Modifier.fillMaxSize(),
        )

        // Tap the video surface to pause/resume once playback is ready.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(player, isReady) {
                    if (isReady) {
                        detectTapGestures(
                            onTap = {
                                if (player.isPlaying) player.pause() else player.play()
                            },
                        )
                    }
                },
        )

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.58f))
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = displayLink.title.ifBlank { displayLink.pageUrl },
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (stats.isNotBlank()) {
                Text(
                    text = stats,
                    color = Color.White.copy(alpha = 0.8f),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (playbackError == null && isReady && durationMs > 0L) {
                SavedScrubBar(
                    progress = (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f),
                    durationMs = durationMs,
                    onSeek = { ms -> player.seekTo(ms) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        if (resolving || (!isReady && playbackError == null)) {
            FredLoadingOverlay(
                modifier = Modifier.fillMaxSize(),
                mascotSize = 88.dp,
                label = "Loading video…",
            )
        }

        playbackError?.let { error ->
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(16.dp),
                tonalElevation = 3.dp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 28.dp),
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Couldn't play this video",
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Button(onClick = { openExternalLink(context, link.pageUrl) }) {
                        Text("Open link")
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .displayCutoutPadding()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back to saved videos",
                    tint = Color.White,
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            IconButton(
                onClick = { onToggleBookmark(isSaved) },
                modifier = Modifier.semantics {
                    contentDescription = if (isSaved) "Remove from saved" else "Save video"
                },
            ) {
                BookmarkGlyph(
                    filled = isSaved,
                    modifier = Modifier.size(24.dp),
                    tint = if (isSaved) Color.White else Color.White.copy(alpha = 0.8f),
                )
            }
        }
    }
}

@Composable
private fun SavedScrubBar(
    progress: Float,
    durationMs: Long,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    var isSeeking by remember { mutableStateOf(false) }
    var seekValue by remember { mutableStateOf(0f) }
    Slider(
        value = if (isSeeking) seekValue else progress.coerceIn(0f, 1f),
        onValueChange = { value ->
            isSeeking = true
            seekValue = value
            onSeek((value * durationMs.toFloat()).toLong().coerceIn(0L, durationMs))
        },
        onValueChangeFinished = {
            isSeeking = false
            onSeek((seekValue * durationMs.toFloat()).toLong().coerceIn(0L, durationMs))
        },
        enabled = durationMs > 0L,
        modifier = modifier,
    )
}

private fun createSavedPlayer(context: Context): ExoPlayer {
    val loadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(10_000, 30_000, 1_000, 2_000)
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()
    val trackSelector = DefaultTrackSelector(context).apply {
        setParameters(
            buildUponParameters()
                .setMaxVideoSize(1920, 1920)
                .setMaxVideoBitrate(6_000_000),
        )
    }
    return ExoPlayer.Builder(context)
        .setLoadControl(loadControl)
        .setTrackSelector(trackSelector)
        .build()
        .apply { repeatMode = Player.REPEAT_MODE_ONE }
}

private fun prepareSavedPlayer(
    context: Context,
    player: ExoPlayer,
    stream: ResolvedStream,
) {
    val headers = sanitizeSavedHeaders(stream.httpHeaders)
    val httpFactory = DefaultHttpDataSource.Factory()
        .setUserAgent(headers["User-Agent"] ?: Util.getUserAgent(context, "Feeder"))
        .setDefaultRequestProperties(headers)
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(10_000)
        .setReadTimeoutMs(15_000)
    val dataSourceFactory = BoundedRangeDataSourceFactory(httpFactory)
    val streamUrl = stream.streamUrl.trim()
    val audioUrl = stream.audioStreamUrl
    val mediaSource = if (audioUrl.isNullOrBlank()) {
        DefaultMediaSourceFactory(dataSourceFactory)
            .createMediaSource(MediaItem.fromUri(streamUrl))
    } else {
        MergingMediaSource(
            ProgressiveMediaSource.Factory(dataSourceFactory)
                .createMediaSource(MediaItem.fromUri(streamUrl)),
            ProgressiveMediaSource.Factory(dataSourceFactory)
                .createMediaSource(MediaItem.fromUri(audioUrl)),
        )
    }
    player.setMediaSource(mediaSource)
    player.prepare()
    player.play()
}

private fun sanitizeSavedHeaders(headers: Map<String, String>): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    for ((rawName, rawValue) in headers) {
        val name = rawName.filter { it.code > 0x1F && it.code != 0x7F }.trim()
        val value = rawValue.filter { it.code > 0x1F && it.code != 0x7F }.trim()
        if (name.isNotEmpty() && value.isNotEmpty()) out[name] = value
    }
    return out
}

@Composable
internal fun BookmarkGlyph(
    filled: Boolean,
    modifier: Modifier = Modifier,
    tint: Color = androidx.compose.material3.LocalContentColor.current,
) {
    Canvas(modifier = modifier.size(24.dp)) {
        val path = Path().apply {
            moveTo(size.width * 0.24f, size.height * 0.14f)
            quadraticTo(size.width * 0.24f, size.height * 0.09f, size.width * 0.30f, size.height * 0.09f)
            lineTo(size.width * 0.70f, size.height * 0.09f)
            quadraticTo(size.width * 0.76f, size.height * 0.09f, size.width * 0.76f, size.height * 0.14f)
            lineTo(size.width * 0.76f, size.height * 0.88f)
            lineTo(size.width * 0.50f, size.height * 0.68f)
            lineTo(size.width * 0.24f, size.height * 0.88f)
            close()
        }
        if (filled) {
            drawPath(path = path, color = tint)
        } else {
            drawPath(
                path = path,
                color = tint,
                style = Stroke(
                    width = 1.8.dp.toPx(),
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                ),
            )
        }
    }
}

/** Bookmark leading icon with a small count badge (Show saved entry). */
@Composable
internal fun SavedBookmarkBadge(
    count: Int,
    modifier: Modifier = Modifier,
) {
    val color = androidx.compose.material3.LocalContentColor.current
    Box(modifier = modifier.size(30.dp), contentAlignment = Alignment.Center) {
        BookmarkGlyph(
            filled = count > 0,
            modifier = Modifier.size(24.dp),
            tint = color,
        )
        if (count > 0) {
            Surface(
                color = MaterialTheme.colorScheme.primary,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 5.dp, y = (-3).dp),
            ) {
                Text(
                    text = if (count > 99) "99+" else count.toString(),
                    color = MaterialTheme.colorScheme.onPrimary,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
        }
    }
}

private fun openExternalLink(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: Exception) {
        toast(context, "Couldn't open link")
    }
}

private fun copyToClipboard(context: Context, text: String) {
    try {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        manager?.setPrimaryClip(ClipData.newPlainText("link", text))
    } catch (_: Exception) {
        // Clipboard may be unavailable in restricted profiles; ignore.
    }
}

private fun toast(context: Context, message: String) {
    try {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    } catch (_: Exception) {
        // Never crash a UI action due to a toast failure.
    }
}
