package com.fossisawesome.firmium.audio

import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.*
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.pow

private const val TAG = "FirmiumWatchAudio"

class AudioPlayer(private val context: Context) {

    interface Listener {
        fun onStateChanged(playerId: String, state: String)
        fun onTrackChanged(playerId: String, trackId: String, index: Int, previousTrackId: String?, wasNaturalCompletion: Boolean)
        fun onPlaybackFinished(playerId: String)
    }

    var listener: Listener? = null

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val sessions = ConcurrentHashMap<String, AudioSession>()

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var replayGainEnabled: Boolean = true

    init {
        // Pre-connect so the controller is already ready when the user taps play.
        ensureController()
    }

    private fun ensureController(): ListenableFuture<MediaController> {
        controllerFuture?.let { return it }
        val sessionToken = SessionToken(context, ComponentName(context, WatchNowPlayingService::class.java))
        val future = MediaController.Builder(context, sessionToken)
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(disconnected: MediaController) {
                    if (controller === disconnected) {
                        controller = null
                        controllerFuture = null
                    }
                }
            })
            .buildAsync()
        controllerFuture = future
        future.addListener({
            try {
                controller = future.get()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to connect MediaController", e)
                if (controllerFuture === future) controllerFuture = null
            }
        }, ContextCompat.getMainExecutor(context))
        return future
    }

    private fun withPlayer(onError: (() -> Unit)? = null, block: (Player) -> Unit) {
        controller?.takeIf { it.isConnected }?.let {
            block(it)
            return
        }
        if (controller != null) {
            controller = null
            controllerFuture = null
        }
        val future = ensureController()
        future.addListener({
            try {
                val player = future.get()
                controller = player
                block(player)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to connect MediaController", e)
                if (controllerFuture === future) controllerFuture = null
                onError?.invoke()
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun gainFactor(gainDb: Float?): Float =
        if (gainDb != null) (10.0.pow(gainDb / 20.0)).toFloat().coerceIn(0.01f, 4.0f)
        else 1.0f

    private fun effectiveVolume(baseVolume: Float, gain: Float): Float =
        (baseVolume * if (replayGainEnabled) gain else 1.0f).coerceIn(0f, 1f)

    private fun attachListeners(playerId: String, session: AudioSession) {
        val player = session.player ?: return
        val playerListener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) session.finishedNotified = false
                val p = session.player ?: return
                val state = if (isPlaying) "playing"
                else if (p.playbackState == Player.STATE_READY) "paused"
                else return
                listener?.onStateChanged(playerId, state)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (session.crossfading) {
                    session.pausedDuringFade = !playWhenReady
                    session.pendingPlayWhenReady = playWhenReady
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> {
                        if (session.awaitingSwap) return
                        session.finishedNotified = false
                        listener?.onStateChanged(playerId, "loading")
                    }
                    Player.STATE_READY -> session.finishedNotified = false
                    Player.STATE_IDLE -> {
                        if (!session.awaitingSwap) listener?.onStateChanged(playerId, "stopped")
                    }
                    Player.STATE_ENDED -> scope.launch {
                        // Keep the session and listener attached so MediaSession-originated
                        // restarts still report state, track changes, and completion.
                        // Ignore outgoing-track completion while a crossfade swap is pending.
                        if (sessions[playerId] === session && !session.awaitingSwap && !session.finishedNotified) {
                            session.finishedNotified = true
                            listener?.onPlaybackFinished(playerId)
                        }
                    }
                    else -> {}
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (session.awaitingSwap) return
                Log.e(TAG, "ExoPlayer error: ${error.errorCodeName} (${error.errorCode})", error)
                listener?.onStateChanged(playerId, "stopped")
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (session.awaitingSwap) return
                val p = session.player ?: return
                val queueIds = session.queueTrackIds ?: return
                val idx = p.currentMediaItemIndex
                val newTrackId = queueIds.getOrNull(idx) ?: return
                val previousTrackId = session.currentTrackId
                val wasNaturalCompletion = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                session.currentTrackId = newTrackId
                session.currentQueueIndex = idx
                val newGain = session.queueReplayGainFactors?.getOrNull(idx) ?: 1.0f
                session.replayGainFactor = newGain
                p.volume = effectiveVolume(session.baseVolume, newGain)
                listener?.onTrackChanged(playerId, newTrackId, idx, previousTrackId, wasNaturalCompletion)
            }
        }
        session.playerListener = playerListener
        player.addListener(playerListener)
    }

    private fun detachSession(playerId: String, stopPlayback: Boolean) {
        sessions.remove(playerId)?.let { s ->
            s.cancelled = true
            s.pendingCommands.clear()
            val wasFading = s.fadeJob?.isActive == true
            s.fadeJob?.cancel()
            val p = s.player
            s.playerListener?.let { p?.removeListener(it) }
            if (stopPlayback) {
                p?.stop()
            } else if (wasFading) {
                // Restore target volume if UI teardown cancels a fade mid-ramp.
                p?.volume = effectiveVolume(s.baseVolume, s.replayGainFactor)
            }
        }
    }

    private fun buildMediaItem(streamUrl: String, title: String?, artist: String?): MediaItem =
        MediaItem.Builder()
            .setUri(streamUrl)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(artist)
                    .build()
            )
            .build()

    // ── Playback commands ──────────────────────────────────────────────────────

    fun play(
        streamUrl: String,
        trackId: String,
        replayGainDb: Float? = null,
        title: String? = null,
        artist: String? = null,
    ): String {
        sessions.keys.toList().forEach { detachSession(it, stopPlayback = false) }
        val playerId = UUID.randomUUID().toString()
        val gain = gainFactor(replayGainDb)
        val session = AudioSession(
            currentTrackId = trackId,
            baseVolume = 1.0f,
            replayGainFactor = gain,
        )
        sessions[playerId] = session
        withPlayer(onError = {
            if (sessions.remove(playerId, session)) {
                listener?.onStateChanged(playerId, "stopped")
            }
        }) { player ->
            if (session.cancelled || sessions[playerId] !== session) return@withPlayer
            session.player = player
            player.volume = effectiveVolume(session.baseVolume, gain)
            player.setMediaItem(buildMediaItem(streamUrl, title, artist))
            player.prepare()
            attachListeners(playerId, session)
            session.pendingCommands.forEach { it(player) }
            session.pendingCommands.clear()
            player.playWhenReady = session.pendingPlayWhenReady
            if (!session.pendingPlayWhenReady) {
                listener?.onStateChanged(playerId, "paused")
            }
        }
        return playerId
    }

    fun resume(playerId: String) {
        val session = sessions[playerId] ?: return
        session.pendingPlayWhenReady = true
        session.pausedDuringFade = false
        if (!session.crossfading) {
            session.fadeJob?.cancel()
            session.player?.volume = effectiveVolume(session.baseVolume, session.replayGainFactor)
        }
        session.player?.play()
    }

    fun pause(playerId: String) {
        val session = sessions[playerId] ?: return
        session.pendingPlayWhenReady = false
        val p = session.player ?: return
        if (session.crossfading) {
            // Let the crossfade coroutine finish the swap in a paused state so
            // currentTrackId stays aligned with the player's MediaItem.
            session.pausedDuringFade = true
            p.pause()
            return
        }
        session.fadeJob?.cancel()
        session.fadeJob = scope.launch {
            val targetVol = effectiveVolume(session.baseVolume, session.replayGainFactor)
            val startVol = p.volume.coerceIn(0f, 1f)
            repeat(5) { i ->
                p.volume = (startVol * (1f - (i + 1) / 5f)).coerceIn(0f, 1f)
                delay(4)
            }
            p.pause()
            p.volume = targetVol
        }
    }

    fun stop(playerId: String) {
        val session = sessions[playerId] ?: return
        val p = session.player
        if (p == null) {
            detachSession(playerId, stopPlayback = true)
            return
        }
        session.fadeJob?.cancel()
        session.fadeJob = scope.launch {
            val vol = p.volume.coerceIn(0f, 1f)
            repeat(5) { i ->
                p.volume = (vol * (1f - (i + 1) / 5f)).coerceIn(0f, 1f)
                delay(4)
            }
            detachSession(playerId, stopPlayback = true)
        }
    }

    fun stopAll() {
        sessions.keys.toList().forEach { detachSession(it, stopPlayback = true) }
    }

    fun seek(playerId: String, positionSeconds: Double) {
        val session = sessions[playerId] ?: return
        val posMs = (positionSeconds * 1000).toLong()
        val p = session.player
        if (p != null && !session.awaitingSwap) p.seekTo(posMs)
        else session.pendingCommands.add { it.seekTo(posMs) }
    }

    fun setVolume(playerId: String, volume: Float) {
        val session = sessions[playerId] ?: return
        session.baseVolume = volume.coerceIn(0f, 1f)
        if (!session.crossfading) {
            session.player?.volume = effectiveVolume(session.baseVolume, session.replayGainFactor)
        }
    }

    fun getVolume(playerId: String): Float = sessions[playerId]?.baseVolume ?: 1f

    fun setReplayGainEnabled(enabled: Boolean) {
        replayGainEnabled = enabled
        sessions.values.forEach { session ->
            if (!session.crossfading) {
                session.player?.volume = effectiveVolume(session.baseVolume, session.replayGainFactor)
            }
        }
    }

    fun getState(playerId: String): String {
        val p = sessions[playerId]?.player ?: return "stopped"
        return when {
            p.playbackState == Player.STATE_BUFFERING -> "loading"
            p.isPlaying -> "playing"
            p.playbackState == Player.STATE_ENDED -> "stopped"
            else -> "paused"
        }
    }

    fun getPosition(playerId: String): Double {
        val session = sessions[playerId] ?: return 0.0
        if (session.awaitingSwap) return 0.0
        return (session.player?.currentPosition ?: 0L) / 1000.0
    }

    fun getDuration(playerId: String): Double? {
        val session = sessions[playerId] ?: return null
        if (session.awaitingSwap) return null
        val dur = session.player?.duration ?: return null
        return if (dur != C.TIME_UNSET && dur > 0) dur / 1000.0 else null
    }

    fun isFinished(playerId: String): Boolean {
        val session = sessions[playerId] ?: return true
        if (session.awaitingSwap) return false
        val p = session.player ?: return true
        return p.playbackState == Player.STATE_ENDED
    }

    // ── Queue mode (single ExoPlayer with full playlist) ──────────────────────

    fun setQueue(
        tracks: List<QueueTrack>,
        startIndex: Int,
        volume: Float,
    ): String {
        sessions.keys.toList().forEach { detachSession(it, stopPlayback = false) }
        val playerId = UUID.randomUUID().toString()
        val gainFactors = tracks.map { gainFactor(it.replayGainDb) }
        val idx = startIndex.coerceIn(0, (tracks.size - 1).coerceAtLeast(0))
        val initialGain = gainFactors.getOrElse(idx) { 1.0f }

        val session = AudioSession(
            currentTrackId = tracks.getOrNull(idx)?.trackId ?: "",
            baseVolume = volume.coerceIn(0f, 1f),
            replayGainFactor = initialGain,
            queueTrackIds = tracks.map { it.trackId },
            queueReplayGainFactors = gainFactors,
            currentQueueIndex = idx,
        )
        sessions[playerId] = session

        withPlayer(onError = {
            if (sessions.remove(playerId, session)) {
                listener?.onStateChanged(playerId, "stopped")
            }
        }) { player ->
            if (session.cancelled || sessions[playerId] !== session) return@withPlayer
            session.player = player
            player.volume = effectiveVolume(session.baseVolume, initialGain)
            player.setMediaItems(tracks.map { buildMediaItem(it.streamUrl, it.title, it.artist) }, idx, 0L)
            player.prepare()
            attachListeners(playerId, session)
            session.pendingCommands.forEach { it(player) }
            session.pendingCommands.clear()
            player.playWhenReady = session.pendingPlayWhenReady
            if (!session.pendingPlayWhenReady) {
                listener?.onStateChanged(playerId, "paused")
            }
        }
        return playerId
    }

    fun skipToNext(playerId: String) {
        val session = sessions[playerId] ?: return
        val p = session.player
        if (p != null && !session.awaitingSwap) p.seekToNextMediaItem()
        else session.pendingCommands.add { it.seekToNextMediaItem() }
    }

    fun skipToPrevious(playerId: String) {
        val session = sessions[playerId] ?: return
        val p = session.player
        if (p != null && !session.awaitingSwap) p.seekToPreviousMediaItem()
        else session.pendingCommands.add { it.seekToPreviousMediaItem() }
    }

    fun appendToQueue(playerId: String, track: QueueTrack) {
        val session = sessions[playerId] ?: return
        session.queueTrackIds = (session.queueTrackIds ?: emptyList()) + track.trackId
        session.queueReplayGainFactors = (session.queueReplayGainFactors ?: emptyList()) + gainFactor(track.replayGainDb)
        val item = buildMediaItem(track.streamUrl, track.title, track.artist)
        val p = session.player
        if (p != null && !session.awaitingSwap) p.addMediaItem(item)
        else session.pendingCommands.add { it.addMediaItem(item) }
    }

    fun skipToIndex(playerId: String, index: Int) {
        val session = sessions[playerId] ?: return
        val p = session.player
        if (p != null && !session.awaitingSwap) p.seekTo(index, 0L)
        else session.pendingCommands.add { it.seekTo(index, 0L) }
    }

    fun getQueueIndex(playerId: String): Pair<Int, String>? {
        val s = sessions[playerId] ?: return null
        return s.currentQueueIndex to s.currentTrackId
    }

    // ── Crossfade (sequential fade-out -> swap -> fade-in on single service player) ─

    fun crossfadeTo(
        oldPlayerId: String,
        streamUrl: String,
        trackId: String,
        fadeDurationMs: Long,
        targetVolume: Float,
        replayGainDb: Float? = null,
        curve: String = "linear",
        title: String? = null,
        artist: String? = null,
    ): String {
        val newPlayerId = UUID.randomUUID().toString()
        val oldSession = sessions[oldPlayerId]
        val gain = gainFactor(replayGainDb)
        val newSession = AudioSession(
            // Preserve outgoing track identity until setMediaItem() swaps to the new track.
            currentTrackId = oldSession?.currentTrackId ?: trackId,
            baseVolume = targetVolume.coerceIn(0f, 1f),
            replayGainFactor = oldSession?.replayGainFactor ?: gain,
            crossfading = true,
            awaitingSwap = true,
        )
        detachSession(oldPlayerId, stopPlayback = false)
        sessions[newPlayerId] = newSession

        withPlayer(onError = {
            if (sessions.remove(newPlayerId, newSession)) {
                listener?.onStateChanged(newPlayerId, "stopped")
            }
        }) { player ->
            if (newSession.cancelled || sessions[newPlayerId] !== newSession) return@withPlayer
            newSession.player = player
            attachListeners(newPlayerId, newSession)

            val halfSteps = 12
            val stepMs = (fadeDurationMs / (halfSteps * 2)).coerceAtLeast(30)
            val logarithmic = curve == "logarithmic"
            fun curveGain(t: Float): Float = if (logarithmic) 10f.pow((t - 1f) * 2f) else t

            val startVol = player.volume.coerceIn(0f, 1f)
            if (!newSession.pendingPlayWhenReady) {
                newSession.pausedDuringFade = true
            }

            newSession.fadeJob = scope.launch {
                for (step in 0 until halfSteps) {
                    if (newSession.pausedDuringFade || player.playbackState == Player.STATE_ENDED) break
                    delay(stepMs)
                    if (newSession.pausedDuringFade || player.playbackState == Player.STATE_ENDED) break
                    val progress = (step + 1).toFloat() / halfSteps
                    player.volume = (startVol * curveGain(1f - progress)).coerceIn(0f, 1f)
                }

                player.setMediaItem(buildMediaItem(streamUrl, title, artist))
                newSession.currentTrackId = trackId
                newSession.replayGainFactor = gain
                newSession.awaitingSwap = false
                player.prepare()
                newSession.pendingCommands.forEach { it(player) }
                newSession.pendingCommands.clear()

                if (newSession.pausedDuringFade || !newSession.pendingPlayWhenReady) {
                    player.volume = effectiveVolume(newSession.baseVolume, gain)
                    player.playWhenReady = false
                    newSession.crossfading = false
                    return@launch
                }

                player.volume = 0f
                player.playWhenReady = true

                fun outgoingDone() =
                    newSession.pausedDuringFade ||
                            player.mediaItemCount == 0 ||
                            player.playbackState == Player.STATE_IDLE ||
                            player.playbackState == Player.STATE_ENDED

                for (step in 0 until halfSteps) {
                    if (outgoingDone()) break
                    delay(stepMs)
                    if (outgoingDone()) break
                    val progress = (step + 1).toFloat() / halfSteps
                    player.volume = (startVol * curveGain(1f - progress)).coerceIn(0f, 1f)
                }
                newSession.crossfading = false
            }
        }
        return newPlayerId
    }

    fun release() {
        scope.cancel()
        // Detach without stopping so background playback survives UI teardown.
        sessions.keys.toList().forEach { detachSession(it, stopPlayback = false) }
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        controller = null
    }
}

data class QueueTrack(
    val streamUrl: String,
    val trackId: String,
    val replayGainDb: Float? = null,
    val title: String? = null,
    val artist: String? = null,
)

private data class AudioSession(
    var player: Player? = null,
    var currentTrackId: String,
    var baseVolume: Float = 1.0f,
    var replayGainFactor: Float = 1.0f,
    var fadeJob: Job? = null,
    var playerListener: Player.Listener? = null,
    var queueTrackIds: List<String>? = null,
    var queueReplayGainFactors: List<Float>? = null,
    var currentQueueIndex: Int = 0,
    var pendingPlayWhenReady: Boolean = true,
    var cancelled: Boolean = false,
    var finishedNotified: Boolean = false,
    var crossfading: Boolean = false,
    var awaitingSwap: Boolean = false,
    var pausedDuringFade: Boolean = false,
    val pendingCommands: MutableList<(Player) -> Unit> = mutableListOf(),
)