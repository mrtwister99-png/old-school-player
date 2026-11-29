package cz.osp.player

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import cz.osp.player.library.MusicLibrary
import cz.osp.player.playback.PlayerEngine
import cz.osp.player.playback.RepeatMode
import cz.osp.player.playback.Status
import cz.osp.player.skins.SkinManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Drží jediný přehrávač procesu. UI, notifikace i sluchátka ovládají tutéž instanci.
 * Engine nevlastní Activity ani WebView – přežije jejich znovuvytvoření.
 */
class App : Application() {
    lateinit var engine: PlayerEngine
        private set
    lateinit var skins: SkinManager
        private set
    lateinit var library: MusicLibrary
        private set

    /** Čas startu procesu pro měření „první použitelný seznam“. */
    val startedAt: Long = SystemClock.elapsedRealtime()

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { Thread(it, "osp-persist") }

    /**
     * Vývojový náhled skinu (`osp-skin device`). Jen v debug buildu: přijímač je v src/debug
     * a tady se navíc kontroluje příznak debuggable. Neukládá se – platí do restartu procesu.
     */
    var devSkin: cz.osp.player.skins.SkinEntry? = null
    var devSkinListener: ((Result<cz.osp.player.skins.SkinEntry>) -> Unit)? = null
    val isDebuggable: Boolean
        get() = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    fun onDevSkinPushed() {
        if (!isDebuggable) return
        val r = runCatching { skins.loadDevSkin() }
        r.onSuccess { devSkin = it }
        r.onFailure { android.util.Log.w("OSP-DevSkin", "náhled skinu odmítnut: ${it.message}") }
        r.onSuccess { android.util.Log.i("OSP-DevSkin", "náhled skinu: ${it.name} ${it.href}") }
        devSkinListener?.invoke(r)
    }

    override fun onCreate() {
        super.onCreate()
        engine = PlayerEngine(this)
        skins = SkinManager(this)
        library = MusicLibrary(this)
        engine.onPersist = ::saveQueue
        // Widgety sledují stejný engine; překreslují se jen při změně skladby/stavu/skinu.
        engine.addListener { cz.osp.player.widget.WidgetUpdater.updateIfChanged(this) }
        restoreQueue()
        if (library.scanOnStart) library.scanAll()
        main.postDelayed(periodicSave, SAVE_PERIOD_MS)
    }

    // ------------------------------------------------------- přehrávací služba

    private var controller: com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.MediaController>? = null

    /**
     * Napojí se na PlaybackService (vytvoří ji), aby hudba spuštěná z widgetu mohla hrát na pozadí
     * – Media3 službu při hraní povýší do popředí. Spojení drží proces až do jeho konce.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun connectSession() {
        if (controller != null) return
        val token = androidx.media3.session.SessionToken(this, android.content.ComponentName(this, cz.osp.player.playback.PlaybackService::class.java))
        controller = androidx.media3.session.MediaController.Builder(this, token).buildAsync()
    }

    // ------------------------------------------------- uložení fronty a pozice

    private val prefs get() = getSharedPreferences("playback", Context.MODE_PRIVATE)

    /** Během hraní se pozice ukládá průběžně, aby přežila i ukončení procesu systémem. */
    private val periodicSave = object : Runnable {
        override fun run() {
            if (engine.snapshot().status == Status.PLAYING) saveQueue()
            main.postDelayed(this, SAVE_PERIOD_MS)
        }
    }

    fun saveQueue() {
        val q = engine.persistState()
        val json = JSONObject()
            .put("ids", JSONArray(q.trackIds))
            .put("index", q.index)
            .put("positionMs", q.positionMs)
            .put("shuffle", q.shuffle)
            .put("repeat", q.repeat.name)
            .put("order", JSONArray(q.orderIndexes))
        prefs.edit().putString("queue", json.toString()).apply()
    }

    /** Obnoví frontu pozastavenou na uložené pozici. Nikdy nezačne hrát sama. */
    private fun restoreQueue() {
        val raw = prefs.getString("queue", null) ?: return
        engine.restorePending = true
        io.execute {
            runCatching {
                val o = JSONObject(raw)
                val ids = o.getJSONArray("ids").let { a -> (0 until a.length()).map { a.getLong(it) } }
                if (ids.isEmpty()) return@runCatching
                val tracks = library.tracksByIds(ids)
                if (tracks.isEmpty()) return@runCatching
                val wantedId = ids.getOrNull(o.optInt("index", 0))
                val index = tracks.indexOfFirst { it.id == wantedId }.coerceAtLeast(0)
                val order = o.optJSONArray("order")?.let { a -> (0 until a.length()).map { a.getInt(it) } }.orEmpty()
                val saved = PlayerEngine.PersistedQueue(
                    trackIds = ids,
                    index = index,
                    positionMs = if (tracks.getOrNull(index)?.id == wantedId) o.optLong("positionMs", 0) else 0,
                    shuffle = o.optBoolean("shuffle", false),
                    repeat = runCatching { RepeatMode.valueOf(o.optString("repeat", "OFF")) }.getOrDefault(RepeatMode.OFF),
                    // Pořadí shuffle platí jen, když se obnovily všechny skladby.
                    orderIndexes = if (tracks.size == ids.size) order else emptyList(),
                )
                main.post { engine.restoreQueue(saved, tracks) }
                Log.i(TAG, "obnovena fronta: ${tracks.size}/${ids.size} skladeb, index $index, pozice ${saved.positionMs} ms")
            }.onFailure { Log.w(TAG, "frontu nelze obnovit", it) }
            main.post { if (engine.restorePending) engine.finishRestore() } // nic k obnovení
        }
    }

    companion object {
        private const val TAG = "OSP-App"
        private const val SAVE_PERIOD_MS = 5_000L
    }
}
