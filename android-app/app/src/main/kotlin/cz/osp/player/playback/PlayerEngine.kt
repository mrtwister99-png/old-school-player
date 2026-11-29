package cz.osp.player.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import cz.osp.player.core.NativeCore
import cz.osp.player.core.NativeDecoder
import cz.osp.player.core.NativeDsp
import cz.osp.player.library.Track
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.pow
import kotlin.random.Random

enum class Status { IDLE, LOADING, PLAYING, PAUSED, ENDED, ERROR }

/** Časovač spánku. Po vypršení se přehrávání pozastaví (ne ukončí) – play pak pokračuje. */
enum class SleepMode { OFF, MINUTES, END_OF_TRACK, END_OF_ALBUM }

data class EngineSnapshot(
    val queue: List<Track>,
    val queueVersion: Int,
    /** Index skladby, která je právě SLYŠET (ne ta, která se už zapisuje do bufferu). */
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
    val shuffle: Boolean,
    val repeat: RepeatMode,
    val settings: AudioSettings,
    val sleepMode: SleepMode = SleepMode.OFF,
    /** Zbývající čas časovače v minutovém režimu, jinak -1. */
    val sleepRemainingMs: Long = -1,
) {
    val current: Track? get() = queue.getOrNull(index)
}

/**
 * Jediný vlastník stavu přehrávání v procesu.
 *
 * Přehrávací vlákno „osp-playback“ vede *relaci*: jeden [AudioTrack] pro navazující skladby
 * stejného formátu (frekvence + kanály). Na konci skladby se další dekodér otevře hned a jeho
 * vzorky se zapisují bez přerušení → gapless (dekodér sám ořezává zpoždění/vycpávku enkodéru).
 * Do bufferu se tak zapisuje dopředu; *slyšitelná* skladba, pozice i notifikace se přepnou až
 * ve chvíli, kdy hlava přehrávání AudioTracku překročí hranici (seznam [Segment]ů).
 *
 * Chování podle zadání fáze 4:
 * - Ruční změna skladby a seek: okamžitě, čekající audio se zahodí (pause + flush), bez crossfadu.
 * - Crossfade (výchozí vypnutý): jen u přirozeného konce, mezi skladbami stejného formátu se
 *   známou délkou. Při jiném formátu se přechod udělá klasicky (nový AudioTrack = krátká mezera).
 * - Seek během crossfadu crossfade zruší (seek je ruční změna).
 * - Repeat ONE opakuje skladbu (gapless smyčka), ALL se na konci vrátí na začátek pořadí.
 * - Fronta je kopie; změny fronty za běhu nepřeruší hrající skladbu. Pokud už je další skladba
 *   zapsaná v bufferu (posledních ~0,25 s, nebo během crossfadu), dohraje se i po změně fronty.
 *
 * Veřejné metody jsou bezpečné z libovolného vlákna. Posluchači se volají na hlavním vlákně.
 */
class PlayerEngine(context: Context) {
    fun interface Listener {
        fun onEngineChanged()
    }

    /** Položka fronty; [uid] je stabilní při přesunech. */
    private class Entry(val uid: Long, val track: Track)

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
    private var queue = ArrayList<Entry>()
    private var order = ArrayList<Long>() // pořadí přehrávání (uid); při shuffle zamíchané
    private var nextUid = 1L
    private var queueVersion = 0
    private var currentUid = -1L // slyšitelná skladba
    private var generation = 0L
    private var loadPending = false
    private var loadStartMs = 0L
    private var wantPlaying = false
    private var status = Status.IDLE
    private var error: String? = null
    private var sampleRate = 0
    private var channels = 0
    private var durationMs = -1L
    private var consecutiveErrors = 0
    private var shuffle = false
    private var repeat = RepeatMode.OFF
    /** Pozice, odkud pokračovat, když skladba není načtená (obnovená fronta, chyba). */
    private var resumeMs = 0L
    private var settings: AudioSettings = AudioSettings.load(app)
    private var sleepMode = SleepMode.OFF
    private var sleepDeadline = 0L

    // ---- měřič pro skiny (--level, --bass, --mid, --treble) ----
    /** Měřit jen když ho UI opravdu zobrazuje (zapnuto + obrazovka viditelná). */
    @Volatile var meterWanted = false

    /** Hodnoty po blocích s koncovou pozicí v AudioTracku – vybírá se podle hlavy přehrávání. */
    private class MeterSample(val session: Int, val frameEnd: Long, val v: FloatArray)
    private val meterRing = ArrayDeque<MeterSample>()
    @Volatile private var audibleHead = 0L
    @Volatile private var audibleSession = 0
    private var sessionCounter = 0
    private val meterOut = FloatArray(4)
    private var lastMeter = FloatArray(4)
    private var lastMeterAt = 0L

    /**
     * Hodnoty měřiče pro to, co je právě SLYŠET (ne co se zapisuje do bufferu). Když nic nehraje,
     * hodnoty plynule klesají k nule (pokles ~300 ms), takže metr se po pauze ustálí.
     */
    fun meterNow(): FloatArray {
        val now = SystemClock.elapsedRealtime()
        val playing = synchronized(lock) { status == Status.PLAYING }
        var found: FloatArray? = null
        if (playing) {
            synchronized(meterRing) {
                val head = audibleHead
                val sess = audibleSession
                found = meterRing.firstOrNull { it.session == sess && it.frameEnd >= head }?.v
            }
        }
        val v = found
        if (v != null) {
            lastMeter = v.copyOf()
        } else {
            val k = kotlin.math.exp(-(now - lastMeterAt).coerceAtLeast(0) / 300.0).toFloat()
            for (i in 0 until 4) lastMeter[i] *= k
        }
        lastMeterAt = now
        return lastMeter.copyOf()
    }

    /** Nastaví App, dokud se obnovuje uložená fronta (play z widgetu/sluchátek se odloží). */
    @Volatile var restorePending = false
    @Volatile private var playAfterRestore = false
    private var settingsVersion = 0

    // ---- zapisuje jen přehrávací vlákno (a seek) ----
    @Volatile private var positionMs = 0L

    // ---- audio focus (hlavní vlákno) ----
    private var hasFocus = false
    private var resumeOnFocusGain = false
    private val focusRequest: AudioFocusRequest by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(audioAttributes)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(::onFocusChange, main)
            .build()
    }

    private var publishScheduled = false

    /** Volá se (na hlavním vlákně, s odstupem) po změně fronty nebo pozice – uložení stavu. */
    @Volatile var onPersist: (() -> Unit)? = null

    /** Odpojení sluchátek (kabel i Bluetooth) → pauza jako od uživatele (po návratu se nerozjede). */
    private val noisyReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: android.content.Intent?) {
            if (i?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && synchronized(lock) { wantPlaying }) {
                Log.i(TAG, "výstup odpojen (becoming noisy) → pauza")
                pause()
            }
        }
    }

    init {
        Thread(::playbackLoop, "osp-playback").apply {
            isDaemon = true
            start()
        }
        androidx.core.content.ContextCompat.registerReceiver(
            app, noisyReceiver, android.content.IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    // =====================================================================
    // Veřejné API – stav
    // =====================================================================

    fun addListener(l: Listener) = listeners.add(l)
    fun removeListener(l: Listener) = listeners.remove(l)

    fun snapshot(): EngineSnapshot = synchronized(lock) {
        EngineSnapshot(
            queue.map { it.track }, queueVersion, indexOfUid(currentUid), status, wantPlaying,
            currentPositionMs(), durationMs, sampleRate, channels, error, shuffle, repeat, settings,
            sleepMode, if (sleepMode == SleepMode.MINUTES) (sleepDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0) else -1,
        )
    }

    fun currentPositionMs(): Long = synchronized(lock) {
        val loaded = status == Status.PLAYING || status == Status.PAUSED || status == Status.LOADING
        val p = if (loaded) positionMs else resumeMs
        if (durationMs > 0) p.coerceIn(0, durationMs) else p.coerceAtLeast(0)
    }

    data class PersistedQueue(
        val trackIds: List<Long>,
        val index: Int,
        val positionMs: Long,
        val shuffle: Boolean,
        val repeat: RepeatMode,
        val orderIndexes: List<Int>,
    )

    /** Pro uložení: id skladeb, index, pozice, shuffle, repeat, pořadí. */
    fun persistState(): PersistedQueue = synchronized(lock) {
        PersistedQueue(
            trackIds = queue.mapNotNull { it.track.id },
            index = indexOfUid(currentUid).coerceAtLeast(0),
            positionMs = currentPositionMs(),
            shuffle = shuffle,
            repeat = repeat,
            orderIndexes = order.mapNotNull { uid -> queue.indexOfFirst { it.uid == uid }.takeIf { it >= 0 } },
        )
    }

    // =====================================================================
    // Veřejné API – fronta
    // =====================================================================

    /** Nahradí frontu. Nic nezačne hrát samo. */
    fun setQueue(tracks: List<Track>, startIndex: Int = 0) {
        mutate {
            queue = ArrayList(tracks.map { Entry(nextUid++, it) })
            currentUid = queue.getOrNull(startIndex.coerceIn(0, (queue.size - 1).coerceAtLeast(0)))?.uid ?: -1
            rebuildOrder(keepCurrentFirst = true)
            queueVersion++
            generation++
            loadPending = false
            wantPlaying = false
            status = Status.IDLE
            error = null
            resumeMs = 0
            resetTrackInfo()
        }
        runOnMain { abandonFocus() }
        persistSoon()
    }

    /** Obnoví uloženou frontu po startu aplikace – pozastavenou, bez přehrávání. */
    fun restoreQueue(saved: PersistedQueue, tracks: List<Track>) {
        mutate {
            if (queue.isNotEmpty()) return@mutate // mezitím už uživatel něco spustil
            queue = ArrayList(tracks.map { Entry(nextUid++, it) })
            shuffle = saved.shuffle
            repeat = saved.repeat
            order = if (saved.shuffle && saved.orderIndexes.size == queue.size && saved.orderIndexes.toSet() == queue.indices.toSet()) {
                ArrayList(saved.orderIndexes.map { queue[it].uid })
            } else ArrayList(queue.map { it.uid })
            currentUid = queue.getOrNull(saved.index)?.uid ?: queue.firstOrNull()?.uid ?: -1
            queueVersion++
            status = Status.IDLE
            durationMs = entry(currentUid)?.track?.durationMs ?: -1
            resumeMs = saved.positionMs.coerceAtLeast(0)
        }
        finishRestore()
    }

    /** Konec obnovy (i když žádná fronta nebyla): provede odložené play. */
    fun finishRestore() {
        restorePending = false
        if (playAfterRestore) {
            playAfterRestore = false
            play()
        }
    }

    /** Vloží skladby hned za právě hrající (i v pořadí shuffle). */
    fun playNext(tracks: List<Track>) {
        mutate {
            if (tracks.isEmpty()) return@mutate
            val entries = tracks.map { Entry(nextUid++, it) }
            val qi = indexOfUid(currentUid)
            queue.addAll(if (qi < 0) queue.size else qi + 1, entries)
            val oi = order.indexOf(currentUid)
            order.addAll(if (oi < 0) order.size else oi + 1, entries.map { it.uid })
            if (currentUid < 0) currentUid = entries.first().uid
            queueVersion++
        }
        persistSoon()
    }

    /** Přidá skladby na konec fronty. */
    fun addToQueue(tracks: List<Track>) {
        mutate {
            if (tracks.isEmpty()) return@mutate
            val entries = tracks.map { Entry(nextUid++, it) }
            queue.addAll(entries)
            if (shuffle) {
                val oi = order.indexOf(currentUid).coerceAtLeast(0)
                for (e in entries) order.add(Random.nextInt(oi + 1, order.size + 1), e.uid)
            } else {
                order.addAll(entries.map { it.uid })
            }
            if (currentUid < 0) currentUid = entries.first().uid
            queueVersion++
        }
        persistSoon()
    }

    /** Přesune položku fronty. Hrající skladba hraje dál. */
    fun moveInQueue(from: Int, to: Int) {
        mutate {
            if (from !in queue.indices) return@mutate
            val e = queue.removeAt(from)
            queue.add(to.coerceIn(0, queue.size), e)
            if (!shuffle) order = ArrayList(queue.map { it.uid })
            queueVersion++
        }
        persistSoon()
    }

    /** Odebere položku. Odebrání hrající skladby přejde na další (stav hraje/pauza zůstane). */
    fun removeFromQueue(i: Int) {
        mutate {
            val e = queue.getOrNull(i) ?: return@mutate
            val wasCurrent = e.uid == currentUid
            val target = if (wasCurrent) nextInOrder(e.uid, wrap = repeat == RepeatMode.ALL) ?: previousInOrder(e.uid) else null
            queue.removeAt(i)
            order.remove(e.uid)
            queueVersion++
            if (!wasCurrent) return@mutate
            when {
                target == null -> {
                    currentUid = -1
                    generation++
                    loadPending = false
                    wantPlaying = false
                    status = Status.IDLE
                    resetTrackInfo()
                }
                status == Status.IDLE || status == Status.ENDED || status == Status.ERROR -> {
                    currentUid = target
                    resumeMs = 0
                    resetTrackInfo()
                }
                else -> startTrack(target, 0)
            }
        }
        persistSoon()
    }

    fun setShuffle(on: Boolean) {
        mutate {
            if (shuffle == on) return@mutate
            shuffle = on
            rebuildOrder(keepCurrentFirst = true)
            queueVersion++
        }
        persistSoon()
    }

    fun setRepeat(mode: RepeatMode) {
        mutate { repeat = mode }
        persistSoon()
    }

    fun cycleRepeat() = setRepeat(
        when (synchronized(lock) { repeat }) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        },
    )

    fun updateSettings(s: AudioSettings) {
        mutate {
            settings = s
            settingsVersion++
        }
        AudioSettings.save(app, s)
    }

    // =====================================================================
    // Veřejné API – přehrávání
    // =====================================================================

    fun play() {
        if (synchronized(lock) { queue.isEmpty() }) {
            if (restorePending) playAfterRestore = true // widget/sluchátka po startu procesu
            return
        }
        synchronized(lock) {
            if (sleepMode == SleepMode.MINUTES && SystemClock.elapsedRealtime() >= sleepDeadline) sleepMode = SleepMode.OFF
        }
        runOnMain {
            if (!requestFocus()) {
                mutate { error = "Systém nepovolil přehrávání (audio focus)" }
                return@runOnMain
            }
            mutate {
                if (queue.isEmpty()) return@mutate
                wantPlaying = true
                when (status) {
                    Status.ENDED -> startTrack(order.firstOrNull() ?: queue.first().uid, 0)
                    Status.IDLE, Status.ERROR -> {
                        val uid = if (indexOfUid(currentUid) >= 0) currentUid else (order.firstOrNull() ?: queue.first().uid)
                        startTrack(uid, resumeMs)
                    }
                    else -> Unit
                }
            }
        }
    }

    /** Časovač spánku. [minutes] platí jen pro [SleepMode.MINUTES]. */
    fun setSleep(mode: SleepMode, minutes: Int = 0) {
        mutate {
            sleepMode = if (mode == SleepMode.MINUTES && minutes <= 0) SleepMode.OFF else mode
            sleepDeadline = SystemClock.elapsedRealtime() + minutes.coerceIn(0, 24 * 60) * 60_000L
        }
        Log.i(TAG, "časovač spánku: $mode ${if (mode == SleepMode.MINUTES) "$minutes min" else ""}")
    }

    /** Uživatelská pauza: po návratu audio focusu se sama nerozjede. */
    fun pause() {
        runOnMain { resumeOnFocusGain = false }
        mutate { wantPlaying = false }
        persistSoon()
    }

    fun togglePlayPause() {
        val playing = synchronized(lock) { wantPlaying && status != Status.ENDED && status != Status.ERROR }
        if (playing) pause() else play()
    }

    fun playIndex(i: Int) {
        val uid = synchronized(lock) { queue.getOrNull(i)?.uid } ?: return
        mutate { startTrack(uid, 0) }
        play()
    }

    /** Přepne skladbu a zachová stav hraje/pauza (pro MediaSession). */
    fun skipTo(i: Int) = mutate {
        queue.getOrNull(i)?.let { startTrack(it.uid, 0) }
    }

    fun next() = mutate {
        val n = nextInOrder(currentUid, wrap = repeat != RepeatMode.OFF) ?: return@mutate
        startTrack(n, 0)
    }

    /** Po víc než 3 s skladby skočí na začátek, jinak na předchozí. */
    fun previous() = mutate {
        if (queue.isEmpty()) return@mutate
        val p = if (positionOf() > 3000) null else previousInOrder(currentUid)
        startTrack(p ?: currentUid.takeIf { indexOfUid(it) >= 0 } ?: queue.first().uid, 0)
    }

    /** Přesný seek v aktuální skladbě. Při pauze zůstane pozastaveno na nové pozici. */
    fun seekTo(ms: Long) {
        mutate {
            if (indexOfUid(currentUid) < 0) return@mutate
            val target = if (durationMs > 0) ms.coerceIn(0, durationMs) else ms.coerceAtLeast(0)
            if (status == Status.IDLE || status == Status.ENDED || status == Status.ERROR) {
                resumeMs = target
                if (status == Status.ENDED) status = Status.IDLE
            } else {
                startTrack(currentUid, target)
            }
            positionMs = target
        }
        persistSoon()
    }

    // =====================================================================
    // Interní stav (volat pod zámkem)
    // =====================================================================

    private fun positionOf(): Long =
        if (status == Status.PLAYING || status == Status.PAUSED || status == Status.LOADING) positionMs else resumeMs

    private fun indexOfUid(uid: Long) = queue.indexOfFirst { it.uid == uid }

    private fun entry(uid: Long) = queue.firstOrNull { it.uid == uid }

    private fun rebuildOrder(keepCurrentFirst: Boolean) {
        if (!shuffle) {
            order = ArrayList(queue.map { it.uid })
            return
        }
        val hasCurrent = keepCurrentFirst && indexOfUid(currentUid) >= 0
        val rest = queue.map { it.uid }.filter { !hasCurrent || it != currentUid }.shuffled()
        order = ArrayList(if (hasCurrent) listOf(currentUid) + rest else rest)
    }

    private fun nextInOrder(uid: Long, wrap: Boolean): Long? {
        if (order.isEmpty()) return null
        val i = order.indexOf(uid)
        return when {
            i < 0 -> order.first()
            i + 1 < order.size -> order[i + 1]
            wrap -> order.first()
            else -> null
        }
    }

    private fun previousInOrder(uid: Long): Long? {
        val i = order.indexOf(uid)
        return when {
            i > 0 -> order[i - 1]
            i == 0 && repeat == RepeatMode.ALL && order.size > 1 -> order.last()
            else -> null
        }
    }

    /** Zneplatní relaci a požádá smyčku o načtení [uid] od pozice [startMs]. */
    private fun startTrack(uid: Long, startMs: Long) {
        currentUid = uid
        generation++
        loadPending = true
        loadStartMs = startMs
        error = null
        status = Status.LOADING
        resetTrackInfo()
        positionMs = startMs
        resumeMs = 0
    }

    private fun resetTrackInfo() {
        sampleRate = 0
        channels = 0
        durationMs = entry(currentUid)?.track?.durationMs ?: -1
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

    private val persistRunnable = Runnable { onPersist?.invoke() }

    private fun persistSoon() {
        main.removeCallbacks(persistRunnable)
        main.postDelayed(persistRunnable, 500)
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
                val wasPlaying = synchronized(lock) { wantPlaying }
                mutate { wantPlaying = false }
                resumeOnFocusGain = wasPlaying
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                mutate { wantPlaying = false }
                hasFocus = false
                resumeOnFocusGain = false
            }
        }
    }

    // =====================================================================
    // Přehrávací vlákno
    // =====================================================================

    private class Job(val gen: Long, val uid: Long, val startMs: Long)

    /** Otevřený zdroj jedné skladby. */
    private class Source(val uid: Long, val track: Track, val dec: NativeDecoder, val startFrame: Long, val gain: Float) {
        val rate = dec.sampleRate
        val ch = dec.channels
        val totalFrames = dec.totalFrames
        var readFrames = startFrame

        /** Přečte až `out.size` vzorků. */
        fun read(out: FloatArray): Int {
            val n = dec.read(out)
            readFrames += n / ch
            return n
        }

        /** Naplní přesně [n] vzorků (na konci souboru doplní nulami). */
        fun readExactly(out: FloatArray, n: Int) {
            var got = 0
            while (got < n) {
                val tmp = FloatArray(n - got)
                val r = read(tmp)
                if (r == 0) {
                    java.util.Arrays.fill(out, got, n, 0f)
                    return
                }
                System.arraycopy(tmp, 0, out, got, r)
                got += r
            }
        }

        fun sameFormat(o: Source) = o.rate == rate && o.ch == ch
        fun close() = dec.close()
    }

    /** Hranice v relaci: od framu [start] AudioTracku hraje [uid] od své pozice [offset]. */
    private class Segment(val start: Long, val uid: Long, val offset: Long, val rate: Int, val ch: Int, val total: Long)

    private class Session(val track: AudioTrack, val dsp: NativeDsp, val ch: Int, val rate: Int, val id: Int) {
        var written = 0L
        val meter = cz.osp.player.core.NativeCore.nativeMeterNew(rate, ch)
        val segments = ArrayDeque<Segment>()
        var settingsVersion = -1
        fun release() {
            runCatching { track.release() }
            dsp.close()
            cz.osp.player.core.NativeCore.nativeMeterFree(meter)
        }
    }

    private fun replayGainFactor(t: Track): Float {
        val s = synchronized(lock) { settings }
        val (g, p) = when (s.replayGain) {
            ReplayGainMode.OFF -> return 1f
            ReplayGainMode.TRACK -> (t.rgTrackGain ?: t.rgAlbumGain) to (t.rgTrackPeak ?: t.rgAlbumPeak)
            ReplayGainMode.ALBUM -> (t.rgAlbumGain ?: t.rgTrackGain) to (t.rgAlbumPeak ?: t.rgTrackPeak)
        }
        if (g == null) return 1f
        var f = 10f.pow((g + s.replayGainPreampDb) / 20f)
        if (p != null && p > 0f) f = minOf(f, 1f / p) // ochrana proti přebuzení podle špičky
        return f.coerceIn(0.01f, 8f)
    }

    private fun playbackLoop() {
        while (true) {
            val job = synchronized(lock) {
                while (!loadPending) lock.wait()
                loadPending = false
                Job(generation, currentUid, loadStartMs)
            }
            try {
                playSession(job)
            } catch (t: Throwable) {
                Log.e(TAG, "playback loop", t)
                onTrackError(job.gen, job.uid, t)
            }
        }
    }

    private fun isCurrent(gen: Long) = synchronized(lock) { generation == gen }

    private fun open(uid: Long, startMs: Long): Source {
        val track = synchronized(lock) { entry(uid)?.track } ?: throw IOException("Skladba už není ve frontě")
        val pfd = app.contentResolver.openFileDescriptor(track.uri, "r") ?: throw IOException("Poskytovatel soubor nevrátil")
        val dec = pfd.use { NativeDecoder.open(it, track.extension) }
        try {
            if (dec.channels !in 1..2) throw IOException("Soubor má ${dec.channels} kanálů – zatím umím jen mono a stereo")
            val start = if (startMs > 0) dec.seek(startMs * dec.sampleRate / 1000) else 0L
            return Source(uid, track, dec, start, replayGainFactor(track))
        } catch (t: Throwable) {
            dec.close()
            throw t
        }
    }

    /** Otevře následující skladbu podle pořadí/repeat; nečitelné přeskočí. */
    private fun openNext(gen: Long, afterUid: Long): Source? {
        var from = afterUid
        var attempts = 0
        while (true) {
            val n = synchronized(lock) {
                if (generation != gen) return null
                if (repeat == RepeatMode.ONE && attempts == 0 && entry(from) != null) from
                else nextInOrder(from, wrap = repeat == RepeatMode.ALL)
            } ?: return null
            try {
                return open(n, 0)
            } catch (e: Exception) {
                Log.w(TAG, "další skladba nejde otevřít", e)
                synchronized(lock) { error = "${entry(n)?.track?.displayName ?: "?"}: ${e.message}" }
                from = n
                attempts++
                if (attempts > synchronized(lock) { queue.size }) return null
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

    private fun newSession(src: Source): Session {
        val mask = if (src.ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setSampleRate(src.rate)
            .setChannelMask(mask)
            .build()
        val minBuf = AudioTrack.getMinBufferSize(src.rate, mask, AudioFormat.ENCODING_PCM_FLOAT)
        val quarterSecond = src.rate / 4 * src.ch * 4
        val track = AudioTrack.Builder()
            .setAudioAttributes(audioAttributes)
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minBuf * 2, quarterSecond))
            .build()
        return Session(track, NativeDsp(src.rate, src.ch), src.ch, src.rate, ++sessionCounter)
    }

    private fun applySettings(s: Session) {
        val (ver, st) = synchronized(lock) { settingsVersion to settings }
        if (ver != s.settingsVersion) {
            s.settingsVersion = ver
            s.dsp.setEq(st.eqEnabled, st.eqPreampDb, st.eqGainsDb)
        }
    }

    private fun head(s: Session): Long = s.track.playbackHeadPosition.toLong() and 0xFFFFFFFFL

    /** Posune slyšitelnou skladbu a pozici podle hlavy přehrávání. */
    private fun updateAudible(gen: Long, s: Session, headOverride: Long? = null) {
        val h = headOverride ?: head(s)
        audibleHead = h
        audibleSession = s.id
        var changed: Segment? = null
        while (s.segments.size > 1 && h >= s.segments[1].start) {
            s.segments.removeFirst()
            changed = s.segments.first()
        }
        val seg = s.segments.firstOrNull() ?: return
        if (!isCurrent(gen)) return
        positionMs = (seg.offset + (h - seg.start).coerceAtLeast(0)) * 1000 / seg.rate
        if (changed != null) {
            mutate {
                if (generation == gen) {
                    currentUid = seg.uid
                    sampleRate = seg.rate
                    channels = seg.ch
                    durationMs = if (seg.total > 0) seg.total * 1000 / seg.rate else -1
                }
            }
            persistSoon()
        }
    }

    private fun announce(gen: Long, src: Source) {
        mutate {
            if (generation == gen) {
                currentUid = src.uid
                sampleRate = src.rate
                channels = src.ch
                durationMs = if (src.totalFrames > 0) src.totalFrames * 1000 / src.rate else -1
                consecutiveErrors = 0
            }
        }
    }

    private fun setStatusIf(gen: Long, st: Status) {
        var changed = false
        synchronized(lock) {
            if (generation == gen && status != st) {
                status = st
                changed = true
            }
        }
        if (changed) publish()
    }

    /** Pozastaví a čeká. Vrací false, pokud mezitím přišla jiná relace. */
    private fun waitWhilePaused(gen: Long, s: Session): Boolean {
        if (s.track.playState == AudioTrack.PLAYSTATE_PLAYING) s.track.pause()
        setStatusIf(gen, Status.PAUSED)
        synchronized(lock) {
            while (generation == gen && !wantPlaying) lock.wait()
            return generation == gen
        }
    }

    /** Zapíše [n] vzorků; mezitím hlídá pauzu a přerušení. Vrací false při přerušení. */
    private fun writeAll(gen: Long, s: Session, buf: FloatArray, n: Int): Boolean {
        var off = 0
        while (off < n) {
            when (control(gen)) {
                Ctl.ABORT -> return false
                Ctl.PAUSE -> if (!waitWhilePaused(gen, s)) return false
                Ctl.PLAY -> if (s.track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    s.track.play()
                    setStatusIf(gen, Status.PLAYING)
                }
            }
            val w = s.track.write(buf, off, n - off, AudioTrack.WRITE_NON_BLOCKING)
            if (w < 0) throw IOException("AudioTrack.write selhal: $w")
            off += w
            updateAudible(gen, s)
            if (w == 0) Thread.sleep(5)
        }
        s.written += n / s.ch
        return true
    }

    /** Nechá AudioTrack dohrát vše zapsané (stop + čekání na hlavu). False při přerušení. */
    private fun drain(gen: Long, s: Session): Boolean {
        if (s.track.playState != AudioTrack.PLAYSTATE_PLAYING && control(gen) == Ctl.PLAY) s.track.play()
        s.track.stop()
        var last = -1L
        var stalledSince = System.nanoTime()
        while (true) {
            when (control(gen)) {
                Ctl.ABORT -> return false
                Ctl.PAUSE -> {
                    runCatching { s.track.pause() }
                    if (!waitWhilePaused(gen, s)) return false
                    runCatching { s.track.play() }
                    setStatusIf(gen, Status.PLAYING)
                }
                Ctl.PLAY -> Unit
            }
            val h = head(s)
            if (h >= s.written || h < last) break
            if (h != last) {
                last = h
                stalledSince = System.nanoTime()
                updateAudible(gen, s, h)
            } else if (System.nanoTime() - stalledSince > 1_000_000_000L) {
                break // pojistka: zařízení přestalo hlásit pohyb
            }
            Thread.sleep(10)
        }
        updateAudible(gen, s, s.written)
        return true
    }

    private fun abortSession(s: Session) {
        runCatching {
            s.track.pause()
            s.track.flush() // ruční přepnutí / seek: čekající audio zahodit
        }
    }

    private fun scale(buf: FloatArray, n: Int, g: Float) {
        if (g == 1f) return
        for (i in 0 until n) buf[i] *= g
    }

    private fun crossfadeFrames(rate: Int): Long = synchronized(lock) { settings.crossfadeMs }.toLong() * rate / 1000

    private fun playSession(job: Job) {
        var cur: Source = try {
            open(job.uid, job.startMs)
        } catch (e: Exception) {
            onTrackError(job.gen, job.uid, e)
            return
        }
        if (!isCurrent(job.gen)) {
            cur.close()
            return
        }
        announce(job.gen, cur)
        Log.i(TAG, "open ${cur.track.displayName}: ${cur.rate} Hz, ${cur.ch} ch, ${cur.totalFrames} frames, od ${cur.startFrame}, gain ${cur.gain}")

        var s = newSession(cur)
        s.segments.addLast(Segment(0, cur.uid, cur.startFrame, cur.rate, cur.ch, cur.totalFrames))
        var next: Source? = null
        var fadePos = 0L
        var fadeLen = 0L
        var fadeChecked = false
        try {
            fun chunkOf(src: Source) = (src.rate / 50).coerceAtLeast(64) * src.ch // ~20 ms
            var buf = FloatArray(chunkOf(cur))
            var nbuf = FloatArray(buf.size)
            while (true) {
                when (control(job.gen)) {
                    Ctl.ABORT -> {
                        abortSession(s)
                        return
                    }
                    Ctl.PAUSE -> if (!waitWhilePaused(job.gen, s)) {
                        abortSession(s)
                        return
                    }
                    Ctl.PLAY -> Unit
                }
                applySettings(s)

                // Začátek crossfadu: jen přirozený konec, známá délka, stejný formát.
                if (next == null && !fadeChecked && !sleepStopsAtTrackEnd()) {
                    val cf = crossfadeFrames(cur.rate)
                    if (cf > 0 && cur.totalFrames > 0) {
                        val remaining = cur.totalFrames - cur.readFrames
                        if (remaining in 1..cf) {
                            fadeChecked = true
                            val n = openNext(job.gen, cur.uid)
                            if (n != null && n.sameFormat(cur)) {
                                next = n
                                fadeLen = remaining
                                fadePos = 0
                                // Slyšitelně „nová skladba“ od poloviny přechodu.
                                s.segments.addLast(Segment(s.written + remaining / 2, n.uid, remaining / 2, n.rate, n.ch, n.totalFrames))
                                Log.i(TAG, "crossfade ${cur.track.displayName} → ${n.track.displayName}, ${remaining * 1000 / cur.rate} ms")
                            } else {
                                n?.close()
                            }
                        }
                    }
                }

                val n = cur.read(buf)
                if (n == 0) {
                    // Konec souboru.
                    val inFade = next
                    if (inFade != null) {
                        cur.close()
                        cur = inFade
                        next = null
                        fadeChecked = false
                        continue
                    }
                    if (sleepStopsAfter(cur)) {
                        if (!isCurrent(job.gen) || !drain(job.gen, s)) {
                            abortSession(s)
                            return
                        }
                        onSleepStop(job.gen, cur.uid)
                        return
                    }
                    val nx = openNext(job.gen, cur.uid)
                    if (nx == null) {
                        if (!isCurrent(job.gen) || !drain(job.gen, s)) {
                            abortSession(s)
                            return
                        }
                        onQueueEnd(job.gen)
                        return
                    }
                    fadeChecked = false
                    if (nx.sameFormat(cur)) {
                        // Gapless: stejný AudioTrack, vzorky navazují bez přerušení.
                        s.segments.addLast(Segment(s.written, nx.uid, 0, nx.rate, nx.ch, nx.totalFrames))
                        Log.i(TAG, "gapless → ${nx.track.displayName} na framu ${s.written}")
                        cur.close()
                        cur = nx
                        continue
                    }
                    // Jiný formát: dohrát, nový AudioTrack (krátká mezera je nevyhnutelná).
                    Log.i(TAG, "změna formátu ${cur.rate}/${cur.ch} → ${nx.rate}/${nx.ch}: nový AudioTrack")
                    if (!drain(job.gen, s)) {
                        nx.close()
                        abortSession(s)
                        return
                    }
                    s.release()
                    cur.close()
                    cur = nx
                    s = newSession(cur)
                    s.segments.addLast(Segment(0, cur.uid, 0, cur.rate, cur.ch, cur.totalFrames))
                    announce(job.gen, cur)
                    buf = FloatArray(chunkOf(cur))
                    nbuf = FloatArray(buf.size)
                    continue
                }

                scale(buf, n, cur.gain * sleepFadeFactor(job.gen))
                val fading = next
                if (fading != null) {
                    fading.readExactly(nbuf, n)
                    scale(nbuf, n, fading.gain)
                    NativeCore.nativeMixFade(buf, nbuf, n, cur.ch, fadePos, fadeLen)
                    fadePos += n / cur.ch
                }
                s.dsp.process(buf, n, 1f)
                if (meterWanted) {
                    NativeCore.nativeMeterProcess(s.meter, buf, n, meterOut)
                    synchronized(meterRing) {
                        meterRing.addLast(MeterSample(s.id, s.written + n / s.ch, meterOut.copyOf()))
                        while (meterRing.size > 100) meterRing.removeFirst() // ~2 s
                    }
                }
                if (!writeAll(job.gen, s, buf, n)) {
                    abortSession(s)
                    return
                }
            }
        } finally {
            next?.close()
            cur.close()
            s.release()
        }
    }

    private fun sleepStopsAtTrackEnd(): Boolean = synchronized(lock) {
        sleepMode == SleepMode.END_OF_TRACK || sleepMode == SleepMode.END_OF_ALBUM
    }

    /** Má časovač zastavit po skladbě [cur]? Konec alba = další skladba je z jiného alba (nebo žádná). */
    private fun sleepStopsAfter(cur: Source): Boolean = synchronized(lock) {
        when (sleepMode) {
            SleepMode.END_OF_TRACK -> true
            SleepMode.END_OF_ALBUM -> {
                val n = if (repeat == RepeatMode.ONE) cur.uid else nextInOrder(cur.uid, wrap = repeat == RepeatMode.ALL)
                val nextAlbum = n?.let { entry(it)?.track?.albumId }
                n == null || n == cur.uid || nextAlbum == null || nextAlbum != cur.track.albumId
            }
            else -> false
        }
    }

    /** Minutový časovač: posledních 3 s plynule ztišit, pak pozastavit. */
    private fun sleepFadeFactor(gen: Long): Float {
        val left = synchronized(lock) {
            if (sleepMode != SleepMode.MINUTES) return 1f
            sleepDeadline - SystemClock.elapsedRealtime()
        }
        if (left <= 0) {
            Log.i(TAG, "časovač spánku vypršel → pauza")
            mutate {
                if (generation == gen) wantPlaying = false
                sleepMode = SleepMode.OFF
            }
            persistSoon()
            return 0f
        }
        return (left / 3000f).coerceIn(0f, 1f)
    }

    /** Časovač na konci skladby/alba: pozastaví a připraví další skladbu (play pak pokračuje). */
    private fun onSleepStop(gen: Long, finishedUid: Long) {
        Log.i(TAG, "časovač spánku: konec ${synchronized(lock) { sleepMode }} → pauza")
        mutate {
            if (generation != gen) return@mutate
            val n = nextInOrder(finishedUid, wrap = repeat == RepeatMode.ALL)
            generation++
            wantPlaying = false
            sleepMode = SleepMode.OFF
            status = Status.IDLE
            if (n != null) currentUid = n
            resumeMs = 0
            resetTrackInfo()
        }
        persistSoon()
    }

    private fun onQueueEnd(gen: Long) {
        var ended = false
        mutate {
            if (generation != gen) return@mutate
            status = Status.ENDED
            wantPlaying = false
            ended = true
        }
        if (ended) {
            runOnMain { abandonFocus() }
            persistSoon()
        }
    }

    private fun onTrackError(gen: Long, uid: Long, t: Throwable) {
        Log.w(TAG, "track error", t)
        mutate {
            if (generation != gen) return@mutate
            val name = entry(uid)?.track?.displayName ?: "?"
            error = "$name: ${t.message ?: t.javaClass.simpleName}"
            consecutiveErrors++
            val n = nextInOrder(uid, wrap = repeat == RepeatMode.ALL)
            if (wantPlaying && n != null && consecutiveErrors < queue.size) {
                val err = error
                startTrack(n, 0)
                error = err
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
