package cz.osp.player

import android.app.Application
import android.os.SystemClock
import cz.osp.player.library.MusicLibrary
import cz.osp.player.playback.PlayerEngine
import cz.osp.player.skins.SkinManager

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

    override fun onCreate() {
        super.onCreate()
        engine = PlayerEngine(this)
        skins = SkinManager(this)
        library = MusicLibrary(this)
    }
}
