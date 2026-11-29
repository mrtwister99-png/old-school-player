package cz.osp.player.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import cz.osp.player.core.NativeDecoder
import cz.osp.player.library.Track
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet

enum class Status { IDLE, LOADING, PLAYING, PAUSED, ENDED, ERROR }

data class EngineSnapshot(
    val queue: List<Track>,
    val queueVersion: Int,
    val index: Int,
    val status: Status,
    /** Úmysl hrát (uživatel dal play a nedal pauzu). */
    val playWhenReady: Boolean,
    val positionMs: Long,
    /** -1 = délka neznámá. */
    val durationMs: Long,
    val sampleRate: Int,
    val channels: Int,
    val error: String?,
) {
    val current: Track? get() = queue.getOrNull(index)
}

/**
 * Jediný vlastník stavu přehrávání v procesu.
 *
 * - Dekódování: Rust ([NativeDecoder]); výstup: [AudioTrack] na vlastním vlákně „osp-playback“.
 * - Vlákno vzniká jednou za život procesu; Activity/WebView/služba ho nikdy nevytvářejí znovu.
 * - Ruční přepnutí skladby zvýší [generation]; smyčka to pozná, zahodí čekající audio
 *   (pause + flush) a otevře novou skladbu.
 * - Přirozený konec: smyčka nechá AudioTrack dohrát vše zapsané (stop + čekání na hlavu
 *   přehrávání), teprve potom přejde na další skladbu – poslední tón se nesežere.
 *
 * Veřejné metody jsou bezpečné z libovolného vlákna. Posluchači se volají na hlavním vlákně.
 */
class PlayerEngine(context: Context) {
    fun interface Listener {
        fun onEngineChanged()
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val lock = Object()
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val audioManager = app.getSystemService(AudioManager::class.java)

    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    // ---- stav chráněný zámkem `lock` ----
    private var queue: List<Track> = emptyList()
    private var queueVersion = 0
    private var index = -1
    private var generation = 0L
    private var loadPending = false
    private var wantPlaying = false
    private var status = Status.IDLE
    private var error: String? = null
    private var sampleRate = 0
    private var channels = 0
    private var durationMs = -1L
    private var consecutiveErrors = 0

    // ---- zapisuje jen přehrávací vlákno ----
    @Volatile private var positionMs = 0L

    // ---- audio focus (hlavní vlákno) ----
    private var hasFocus = false
    private var resumeOnFocusGain = false
    private val focusRequest: AudioFocusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(audioAttributes)
            .setWillPauseWhenDucked(false) // ztišení řeší systém
            .setOnAudioFocusChangeListener(::onFocusChange, main)
            .build()
    }

    private var publishScheduled = false

    init {
        Thread(::playbackLoop, "osp-playback").apply {
            isDaemon = true
            start()
        }
    }

    // =====================================================================
    // Veřejné API
    // =====================================================================

    fun addListener(l: Listener) = listeners.add(l)
    fun removeListener(l: Listener) = listeners.remove(l)

    fun snapshot(): EngineSnapshot = synchronized(lock) {
        EngineSnapshot(
            queue, queueVersion, index, status, wantPlaying, currentPositionMs(), durationMs,
            sampleRate, channels, error,
        )
    }

    fun currentPositionMs(): Long {
        val p = positionMs
        val d = durationMs
        return if (d > 0) p.coerceAtMost(d) else p
    }

    /** Nahradí frontu. Nic nezačne hrát samo. */
    fun setQueue(tracks: List<Track>) = mutate {
        queue = tracks
        queueVersion++
        index = if (tracks.isEmpty()) -1 else 0
        generation++
        loadPending = false
        wantPlaying = false
        status = Status.IDLE
        error = null
        resetTrackInfo()
    }.also { runOnMain { abandonFocus() } }

    fun play() {
        if (synchronized(lock) { queue.isEmpty() }) return
        runOnMain {
            if (!requestFocus()) {
                mutate { error = "Systém nepovolil přehrávání (audio focus)" }
                return@runOnMain
            }
            mutate {
                if (queue.isEmpty()) return@mutate
                wantPlaying = true
                when (status) {
                    Status.ENDED -> startTrack(0)
                    Status.IDLE, Status.ERROR -> startTrack(index.coerceAtLeast(0))
                    else -> Unit
                }
            }
        }
    }

    /** Uživatelská pauza: po návratu audio focusu se sama nerozjede. */
    fun pause() {
        runOnMain { resumeOnFocusGain = false }
        mutate { wantPlaying = false }
    }

    fun togglePlayPause() {
        val playing = synchronized(lock) { wantPlaying && status != Status.ENDED && status != Status.ERROR }
        if (playing) pause() else play()
    }

    fun playIndex(i: Int) {
        if (synchronized(lock) { i !in queue.indices }) return
        mutate { startTrack(i) }
        play()
    }

    /** Přepne skladbu a zachová stav hraje/pauza. */
    fun skipTo(i: Int) = mutate {
        if (i in queue.indices) startTrack(i)
    }

    fun next() = mutate {
        if (index + 1 in queue.indices) startTrack(index + 1)
    }

    /** Po víc než 3 s skladby skočí na začátek, jinak na předchozí. */
    fun previous() = mutate {
        if (queue.isEmpty()) return@mutate
        if (currentPositionMs() > 3000 || index <= 0) startTrack(index.coerceAtLeast(0))
        else startTrack(index - 1)
    }

    // =====================================================================
    // Interní stav
    // =====================================================================

    /** Volat pod zámkem. Zneplatní aktuální skladbu a požádá smyčku o načtení [i]. */
    private fun startTrack(i: Int) {
        index = i
        generation++
        loadPending = true
        error = null
        status = Status.LOADING
        resetTrackInfo()
    }

    private fun resetTrackInfo() {
        sampleRate = 0
        channels = 0
        durationMs = -1
        positionMs = 0
    }

    private inline fun mutate(block: () -> Unit) {
        synchronized(lock) {
            block()
            lock.notifyAll()
        }
        publish()
    }

    private fun publish() {
        synchronized(lock) {
            if (publishScheduled) return
            publishScheduled = true
        }
        main.post {
            synchronized(lock) { publishScheduled = false }
            listeners.forEach { it.onEngineChanged() }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    // =====================================================================
    // Audio focus (hlavní vlákno)
    // =====================================================================

    private fun requestFocus(): Boolean {
        if (hasFocus) return true
        hasFocus = audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return hasFocus
    }

    private fun abandonFocus() {
        if (!hasFocus) return
        audioManager.abandonAudioFocusRequest(focusRequest)
        hasFocus = false
        resumeOnFocusGain = false
    }

    private fun onFocusChange(change: Int) {
        Log.i(TAG, "audio focus: $change")
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    mutate { if (queue.isNotEmpty()) wantPlaying = true }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // Dočasné přerušení (hovor, navigace): po návratu pokračovat jen pokud hrálo.
                val wasPlaying = synchronized(lock) { wantPlaying }
                mutate { wantPlaying = false }
                resumeOnFocusGain = wasPlaying
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                mutate { wantPlaying = false }
                hasFocus = false
                resumeOnFocusGain = false
            }
            // AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK: ztišení provede systém (setWillPauseWhenDucked(false)).
        }
    }

    // =====================================================================
    // Přehrávací vlákno
    // =====================================================================

    private class Job(val gen: Long, val track: Track)

    private fun playbackLoop() {
        while (true) {
            val job = synchronized(lock) {
                while (!loadPending) lock.wait()
                loadPending = false
                Job(generation, queue[index])
            }
            try {
                playTrack(job)
            } catch (t: Throwable) {
                Log.e(TAG, "playback loop", t)
                onTrackError(job.gen, t)
            }
        }
    }

    private fun isCurrent(gen: Long) = synchronized(lock) { generation == gen }

    private fun playTrack(job: Job) {
        val decoder = try {
            val pfd = app.contentResolver.openFileDescriptor(job.track.uri, "r")
                ?: throw IOException("Poskytovatel soubor nevrátil")
            pfd.use { NativeDecoder.open(it, job.track.extension) }
        } catch (e: Exception) {
            onTrackError(job.gen, e)
            return
        }

        decoder.use { dec ->
            val ch = dec.channels
            val rate = dec.sampleRate
            val mask = when (ch) {
                1 -> AudioFormat.CHANNEL_OUT_MONO
                2 -> AudioFormat.CHANNEL_OUT_STEREO
                else -> {
                    onTrackError(job.gen, IOException("Soubor má $ch kanálů – v0.1 umí jen mono a stereo"))
                    return
                }
            }
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(rate)
                .setChannelMask(mask)
                .build()
            val minBuf = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_FLOAT)
            val quarterSecond = rate / 4 * ch * 4
            val track = AudioTrack.Builder()
                .setAudioAttributes(audioAttributes)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(minBuf * 2, quarterSecond))
                .build()

            synchronized(lock) {
                if (generation != job.gen) {
                    track.release()
                    return
                }
                sampleRate = rate
                channels = ch
                durationMs = if (dec.totalFrames > 0) dec.totalFrames * 1000 / rate else -1
                consecutiveErrors = 0
            }
            Log.i(TAG, "open ${job.track.displayName}: $rate Hz, $ch ch, ${dec.totalFrames} frames")
            try {
                val finished = stream(job.gen, dec, track, rate, ch)
                if (finished) onNaturalEnd(job.gen)
            } finally {
                track.release()
            }
        }
    }

    private enum class Ctl { PLAY, PAUSE, ABORT }

    private fun control(gen: Long): Ctl = synchronized(lock) {
        when {
            generation != gen -> Ctl.ABORT
            !wantPlaying -> Ctl.PAUSE
            else -> Ctl.PLAY
        }
    }

    /** Čeká, dokud trvá pauza. Vrací false, pokud mezitím přišla jiná skladba. */
    private fun waitWhilePaused(gen: Long, track: AudioTrack): Boolean {
        if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.pause()
        setStatusIf(gen, Status.PAUSED)
        synchronized(lock) {
            while (generation == gen && !wantPlaying) lock.wait()
            return generation == gen
        }
    }

    private fun updatePosition(track: AudioTrack, rate: Int) {
        // getPlaybackHeadPosition je unsigned 32 bit.
        val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        positionMs = head * 1000 / rate
    }

    /** Vrací true při přirozeném konci souboru, false při přerušení. */
    private fun stream(gen: Long, dec: NativeDecoder, track: AudioTrack, rate: Int, ch: Int): Boolean {
        val buf = FloatArray((rate / 50).coerceAtLeast(64) * ch) // ~20 ms
        var len = 0
        var off = 0
        var floatsWritten = 0L

        while (true) {
            when (control(gen)) {
                Ctl.ABORT -> {
                    track.pause()
                    track.flush() // ruční přepnutí: čekající audio zahodit
                    return false
                }
                Ctl.PAUSE -> {
                    if (!waitWhilePaused(gen, track)) continue
                }
                Ctl.PLAY -> if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track.play()
                    setStatusIf(gen, Status.PLAYING)
                }
            }
            if (off >= len) {
                len = dec.read(buf)
                off = 0
                if (len == 0) break // konec souboru
            }
            val w = track.write(buf, off, len - off, AudioTrack.WRITE_NON_BLOCKING)
            if (w < 0) throw IOException("AudioTrack.write selhal: $w")
            off += w
            floatsWritten += w
            updatePosition(track, rate)
            if (w == 0) Thread.sleep(5)
        }

        // Dohrát zbytek bufferu.
        val totalFrames = floatsWritten / ch
        track.stop()
        var lastHead = -1L
        var stalledSince = System.nanoTime()
        while (true) {
            when (control(gen)) {
                Ctl.ABORT -> {
                    track.pause()
                    track.flush()
                    return false
                }
                Ctl.PAUSE -> {
                    runCatching { track.pause() }
                    if (!waitWhilePaused(gen, track)) continue
                    runCatching { track.play() }
                    setStatusIf(gen, Status.PLAYING)
                }
                Ctl.PLAY -> Unit
            }
            val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            if (head >= totalFrames) break
            if (head < lastHead) break // hlava se po vyprázdnění vynulovala
            if (head != lastHead) {
                lastHead = head
                stalledSince = System.nanoTime()
                positionMs = head * 1000 / rate
            } else if (System.nanoTime() - stalledSince > 1_000_000_000L) {
                break // pojistka: zařízení přestalo hlásit pohyb
            }
            Thread.sleep(10)
        }
        positionMs = totalFrames * 1000 / rate
        return true
    }

    private fun setStatusIf(gen: Long, s: Status) {
        var changed = false
        synchronized(lock) {
            if (generation == gen && status != s) {
                status = s
                changed = true
            }
        }
        if (changed) publish()
    }

    private fun onNaturalEnd(gen: Long) {
        var ended = false
        mutate {
            if (generation != gen) return@mutate
            if (index + 1 in queue.indices) {
                startTrack(index + 1)
            } else {
                status = Status.ENDED
                wantPlaying = false
                ended = true
            }
        }
        if (ended) runOnMain { abandonFocus() }
    }

    private fun onTrackError(gen: Long, t: Throwable) {
        Log.w(TAG, "track error", t)
        mutate {
            if (generation != gen) return@mutate
            val name = queue.getOrNull(index)?.displayName ?: "?"
            error = "$name: ${t.message ?: t.javaClass.simpleName}"
            consecutiveErrors++
            if (wantPlaying && index + 1 in queue.indices && consecutiveErrors < queue.size) {
                val err = error
                startTrack(index + 1)
                error = err // ponechat zprávu o přeskočené skladbě
            } else {
                status = Status.ERROR
                wantPlaying = false
            }
        }
    }

    companion object {
        private const val TAG = "OSP-Engine"
    }
}
