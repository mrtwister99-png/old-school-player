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

    override fun onCreate() {
        super.onCreate()
        engine = PlayerEngine(this)
        skins = SkinManager(this)
        library = MusicLibrary(this)
        engine.onPersist = ::saveQueue
        restoreQueue()
        main.postDelayed(periodicSave, SAVE_PERIOD_MS)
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
        }
    }

    companion object {
        private const val TAG = "OSP-App"
        private const val SAVE_PERIOD_MS = 10_000L
    }
}
