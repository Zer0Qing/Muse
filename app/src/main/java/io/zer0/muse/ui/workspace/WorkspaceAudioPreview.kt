package io.zer0.muse.ui.workspace

import android.content.ContentResolver
import android.net.Uri
import android.text.format.DateUtils
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import io.zer0.common.Logger
import io.zer0.muse.R
import io.zer0.muse.ui.common.feedback.MuseDialog
import io.zer0.muse.ui.common.form.MuseSlider
import io.zer0.muse.ui.common.form.MuseTactileButton
import io.zer0.muse.ui.common.icons.MuseIcons
import io.zer0.muse.ui.common.state.MuseSpinner
import io.zer0.muse.ui.speech.TtsManager
import io.zer0.muse.ui.speech.VoicePlaybackController
import io.zer0.muse.ui.theme.MuseIconSizes
import io.zer0.muse.ui.theme.MusePaddings
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.koin.compose.koinInject

@OptIn(UnstableApi::class)
@Composable
internal fun WorkspaceAudioPreview(fileName: String, uri: Uri, onDismiss: () -> Unit, onSaveCopy: (() -> Unit)?) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val voice: VoicePlaybackController = koinInject()
    val tts: TtsManager = koinInject()
    val player = remember(context, uri) {
        ExoPlayer.Builder(context)
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
    }
    var playbackState by remember(player) { mutableStateOf(Player.STATE_IDLE) }
    var playing by remember(player) { mutableStateOf(false) }
    var playRequested by remember(player) { mutableStateOf(false) }
    var failed by remember(player) { mutableStateOf(false) }
    var position by remember(player) { mutableStateOf(0L) }
    var duration by remember(player) { mutableStateOf(0L) }
    var seekable by remember(player) { mutableStateOf(false) }
    var dragging by remember(player) { mutableStateOf<Float?>(null) }

    DisposableEffect(player, lifecycle) {
        val listener = object : Player.Listener {
            override fun onEvents(current: Player, events: Player.Events) {
                playbackState = current.playbackState
                playing = current.isPlaying
                playRequested = current.playWhenReady
                duration = current.duration.coerceAtLeast(0L)
                position = current.currentPosition.coerceAtLeast(0L)
                seekable = current.isCurrentMediaItemSeekable
            }

            override fun onPlayerError(error: PlaybackException) {
                Logger.w("WorkspaceAudioPreview", "音频播放失败: ${error.errorCodeName}")
                failed = true
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) player.pause()
        }
        lifecycle.addObserver(observer)
        player.addListener(listener)
        if (uri.scheme == ContentResolver.SCHEME_CONTENT || uri.scheme == ContentResolver.SCHEME_FILE) {
            player.setMediaItem(MediaItem.fromUri(uri))
            player.prepare()
        } else {
            failed = true
        }
        onDispose {
            lifecycle.removeObserver(observer)
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(player, playing) {
        if (!playing) return@LaunchedEffect
        while (isActive) {
            position = player.currentPosition.coerceAtLeast(0L)
            delay(250L)
        }
    }

    MuseDialog(
        onDismissRequest = onDismiss,
        title = fileName,
        content = {
            when {
                failed -> Text(
                    text = stringResource(R.string.workspace_audio_preview_failed),
                    style = MaterialTheme.typography.bodyMedium,
                )
                playbackState == Player.STATE_IDLE || (playbackState == Player.STATE_BUFFERING && duration == 0L) ->
                    MuseSpinner(size = MuseIconSizes.iconMedium)
                else -> Column(verticalArrangement = Arrangement.spacedBy(MusePaddings.tightGap)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(MusePaddings.contentGap),
                    ) {
                        val canPause = playRequested && playbackState != Player.STATE_ENDED
                        MuseTactileButton(
                            icon = if (canPause) MuseIcons.pause else MuseIcons.play,
                            contentDescription = stringResource(
                                if (canPause) R.string.workspace_audio_preview_pause else R.string.workspace_audio_preview_play,
                            ),
                            onClick = {
                                if (canPause) {
                                    player.pause()
                                } else {
                                    voice.stop()
                                    tts.stop()
                                    if (playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
                                    player.play()
                                }
                            },
                        )
                        val displayedPosition = dragging?.let { (it * duration).toLong() } ?: position
                        Text(
                            text = DateUtils.formatElapsedTime(displayedPosition / 1000),
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.weight(1f),
                        )
                        if (duration > 0L) Text(
                            text = DateUtils.formatElapsedTime(duration / 1000),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    if (duration > 0L && seekable) {
                        MuseSlider(
                            value = dragging ?: (position.toDouble() / duration).toFloat().coerceIn(0f, 1f),
                            onValueChange = { dragging = it },
                            showValueLabel = false,
                            valueFormatter = { DateUtils.formatElapsedTime((it * duration / 1000).toLong()) },
                            onValueChangeFinished = {
                                dragging?.let { player.seekTo((it * duration).toLong()) }
                                dragging = null
                            },
                        )
                    }
                }
            }
        },
        confirmText = stringResource(R.string.workspace_export),
        onConfirm = onSaveCopy,
        dismissText = stringResource(R.string.common_close),
        onDismiss = onDismiss,
    )
}
