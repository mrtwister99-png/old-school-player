package cz.osp.player.playback

import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * Adaptér Media3 → [PlayerEngine]. Sám nic nedekóduje ani nepřehrává: jen zrcadlí stav
 * enginu pro MediaSession (notifikace, zamčená obrazovka, tlačítka sluchátek) a příkazy
 * odtud předává témuž enginu, který ovládá i webové UI.
 */
@UnstableApi
class EnginePlayer(
    private val engine: PlayerEngine,
    private val coversDir: java.io.File,
) : SimpleBasePlayer(Looper.getMainLooper()) {

    private val engineListener = PlayerEngine.Listener { invalidateState() }

    private val commands = Player.Commands.Builder()
        .addAll(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_STOP,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_METADATA,
            Player.COMMAND_RELEASE,
        )
        .build()

    // Playlist se přestaví jen při změně fronty nebo délky aktuální skladby.
    private var cachedKey: Pair<Int, Pair<Int, Long>>? = null
    private var cachedPlaylist: List<MediaItemData> = emptyList()

    init {
        engine.addListener(engineListener)
    }

    override fun getState(): State {
        val s = engine.snapshot()
        val builder = State.Builder().setAvailableCommands(commands)
        if (s.queue.isEmpty()) {
            return builder.setPlaybackState(Player.STATE_IDLE).build()
        }
        val key = s.queueVersion to (s.index to s.durationMs)
        if (key != cachedKey) {
            cachedPlaylist = s.queue.mapIndexed { i, t ->
                val meta = MediaMetadata.Builder()
                    .setTitle(t.title).setDisplayTitle(t.title)
                    .setArtist(t.artist).setAlbumTitle(t.album)
                    .apply {
                        if (t.albumId != null && t.cover > 0) {
                            setArtworkUri(android.net.Uri.fromFile(java.io.File(coversDir, "${t.albumId}-l.jpg")))
                        }
                    }
                    .build()
                MediaItemData.Builder("${s.queueVersion}:$i")
                    .setMediaItem(MediaItem.Builder().setMediaId(t.uri.toString()).setMediaMetadata(meta).build())
                    .setDurationUs(if (i == s.index && s.durationMs > 0) s.durationMs * 1000 else C.TIME_UNSET)
                    .setIsSeekable(true)
                    .build()
            }
            cachedKey = key
        }
        val playbackState = when (s.status) {
            Status.LOADING -> Player.STATE_BUFFERING
            Status.PLAYING, Status.PAUSED -> Player.STATE_READY
            Status.ENDED -> Player.STATE_ENDED
            Status.IDLE, Status.ERROR -> Player.STATE_IDLE
        }
        val playWhenReady = s.playWhenReady && s.status != Status.ENDED && s.status != Status.ERROR
        return builder
            .setPlaylist(cachedPlaylist)
            .setCurrentMediaItemIndex(s.index.coerceAtLeast(0))
            .setPlaybackState(playbackState)
            .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setContentPositionMs { engine.currentPositionMs() }
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady) engine.play() else engine.pause()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val current = engine.snapshot().index
        if (mediaItemIndex == current || mediaItemIndex == C.INDEX_UNSET) {
            engine.seekTo(if (positionMs == C.TIME_UNSET) 0 else positionMs)
        } else {
            engine.skipTo(mediaItemIndex)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        engine.pause()
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        engine.removeListener(engineListener)
        return Futures.immediateVoidFuture()
    }
}
