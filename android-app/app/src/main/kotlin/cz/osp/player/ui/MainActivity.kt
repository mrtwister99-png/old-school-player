package cz.osp.player.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.common.util.concurrent.ListenableFuture
import cz.osp.player.App
import android.os.SystemClock
import cz.osp.player.library.ScanProgress
import cz.osp.player.playback.AudioSettings
import cz.osp.player.playback.EngineSnapshot
import cz.osp.player.playback.PlaybackService
import cz.osp.player.playback.PlayerEngine
import cz.osp.player.playback.Status
import cz.osp.player.skins.SkinEntry
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.Executors

/**
 * Obrazovka přehrávače. WebView jen zobrazuje stav a posílá omezenou sadu povelů;
 * hudbu vlastní [PlayerEngine]. Nativní horní lišta s nabídkou funguje i tehdy,
 * když je webová část rozbitá (chybný skin, pád renderu).
 */
@UnstableApi
class MainActivity : ComponentActivity() {
    private val app get() = application as App
    private val engine get() = app.engine
    private val library get() = app.library
    private val skins get() = app.skins
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("library", Context.MODE_PRIVATE) }

    private lateinit var webContainer: FrameLayout
    private lateinit var topBar: View
    private val displayPrefs by lazy { getSharedPreferences("display", Context.MODE_PRIVATE) }
    private var vizEnabled: Boolean
        get() = displayPrefs.getBoolean("viz", true)
        set(v) = displayPrefs.edit().putBoolean("viz", v).apply()
    private var calmMotion: Boolean
        get() = displayPrefs.getBoolean("calm", false)
        set(v) = displayPrefs.edit().putBoolean("calm", v).apply()
    private var fullscreen = false

    /**
     * Hodnoty měřiče do skinu: jen když je obrazovka vidět (onResume…onPause) a vizualizace zapnutá.
     * Posílají se jen čtyři čísla, nikdy zvuková data. Klidný režim = 5×/s místo ~30×/s.
     */
    private val meterTicker = object : Runnable {
        private var idleTicks = 0
        private var logTick = 0
        override fun run() {
            if (!resumed || !vizEnabled) return
            val wv = webView
            if (wv != null && pageReady) {
                val v = engine.meterNow()
                val quiet = v.all { it < 0.002f }
                idleTicks = if (quiet) idleTicks + 1 else 0
                if (++logTick % (if (calmMotion) 5 else 30) == 0) {
                    Log.d("OSP-Meter", String.format(java.util.Locale.ROOT, "level %.2f bass %.2f mid %.2f treble %.2f", v[0], v[1], v[2], v[3]))
                }
                if (idleTicks < 3) {
                    wv.evaluateJavascript(String.format(java.util.Locale.ROOT, "window.osp&&osp.meter(%.3f,%.3f,%.3f,%.3f)", v[0], v[1], v[2], v[3]), null)
                }
            }
            main.postDelayed(this, if (calmMotion) 200L else 33L)
        }
    }

    private fun startMeter() {
        engine.meterWanted = resumed && vizEnabled
        main.removeCallbacks(meterTicker)
        if (resumed && vizEnabled) main.post(meterTicker)
    }

    private fun sendDisplay() {
        send(JSONObject().put("type", "display").put("viz", vizEnabled).put("calm", calmMotion).put("fullscreen", fullscreen))
    }

    private fun setFullscreen(on: Boolean) {
        fullscreen = on
        topBar.visibility = if (on) View.GONE else View.VISIBLE
        val c = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            c.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
            Toast.makeText(this, "Celá obrazovka – zpět tlačítkem Zpět", Toast.LENGTH_SHORT).show()
        } else {
            c.show(WindowInsetsCompat.Type.systemBars())
        }
        sendDisplay()
    }
    private var webView: WebView? = null
    private var pageReady = false
    private var sentQueueVersion = -1
    private var resumed = false
    private var controllerFuture: ListenableFuture<MediaController>? = null

    private val engineListener = PlayerEngine.Listener { pushState() }
    private val scanListener: (ScanProgress) -> Unit = { sendScan(it) }
    private val libraryChanged: () -> Unit = { send(JSONObject().put("type", "library-changed")) }
    private var firstListLogged = false

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) onFolderPicked(uri)
    }
    private val pickSkinZip = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importSkin(uri)
    }
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val saveStarter = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) exportStarter(uri)
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (resumed && pageReady && engine.snapshot().status == Status.PLAYING) {
                val s = engine.snapshot()
                send(JSONObject().put("type", "position").put("positionMs", s.positionMs).put("durationMs", s.durationMs)
                    .put("sleepMode", s.sleepMode.name).put("sleepRemainingMs", s.sleepRemainingMs))
            }
            main.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(buildLayout())
        createWebView()
        engine.addListener(engineListener)
        library.addScanListener(scanListener)
        library.addChangeListener(libraryChanged)
        migrateV01Folder()
        installBackHandler()
        handleSkinIntent(intent)
        maybeAskNotificationPermission()
        if (app.isDebuggable) app.devSkinListener = ::onDevSkin
    }

    /** Výsledek `osp-skin device` (jen debug build). Při chybě zůstává poslední funkční vzhled. */
    private fun onDevSkin(r: Result<SkinEntry>) {
        r.onSuccess {
            applySkin(it)
            Toast.makeText(this, "Náhled skinu: ${it.name} ${it.version}", Toast.LENGTH_SHORT).show()
        }
        r.onFailure {
            val text = "Chyba ve skinu – ${it.message}"
            if (pageReady) send(JSONObject().put("type", "message").put("text", text))
            Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSkinIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        // Připojení controlleru vytvoří službu s MediaSession; Media3 ji při hraní povýší do popředí.
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        main.post(ticker)
        startMeter()
        pushState()
    }

    override fun onPause() {
        resumed = false
        main.removeCallbacks(ticker)
        main.removeCallbacks(meterTicker)
        engine.meterWanted = false
        super.onPause()
    }

    override fun onStop() {
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    override fun onDestroy() {
        app.devSkinListener = null
        engine.removeListener(engineListener)
        library.removeScanListener(scanListener)
        library.removeChangeListener(libraryChanged)
        destroyWebView()
        io.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ layout

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun buildLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(18, 18, 18))
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(4), 0)
        }
        bar.addView(TextView(this).apply {
            text = "Old School Player"
            setTextColor(Color.rgb(220, 220, 220))
            textSize = 14f
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        bar.addView(Button(this).apply {
            text = "☰  Nabídka"
            contentDescription = "Nabídka aplikace"
            isAllCaps = false
            setTextColor(Color.rgb(230, 230, 230))
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { showMenu(it) }
        }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(44)))
        root.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, dp(44)))
        topBar = bar
        webContainer = FrameLayout(this)
        root.addView(webContainer, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            // Klávesnice (IME) zmenší obsah zespodu, jinak by zakryla vyhledávání a panel s polem.
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }
        return root
    }

    private fun showMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        val active = skins.active().id
        val skinList = skins.list()
        menu.menu.add(0, MENU_FOLDER, 0, "Přidat složku s hudbou…")
        skinList.forEachIndexed { i, s ->
            val label = (if (s.id == active) "● " else "○ ") + "Skin: " + s.name + if (s.builtin) "" else " (vlastní)"
            menu.menu.add(1, MENU_SKIN_BASE + i, 10 + i, label)
        }
        menu.menu.add(0, MENU_AUDIO, 1, "Zvuk a přehrávání…")
        menu.menu.add(0, MENU_SKINS, 2, "Skiny…")
        menu.menu.add(0, MENU_SLEEP, 3, "Časovač spánku…")
        menu.menu.add(0, MENU_LIBRARY, 4, "Knihovna a úložiště…")
        menu.menu.add(0, MENU_FULLSCREEN, 5, "Celá obrazovka")
        menu.menu.add(2, MENU_IMPORT, 100, "Importovat skin (ZIP)…")
        menu.menu.add(2, MENU_STARTER, 101, "Uložit vzor skinu (ZIP)…")
        menu.menu.add(2, MENU_RESET, 102, "Obnovit výchozí skin")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_FOLDER -> pickFolder.launch(null)
                MENU_IMPORT -> pickSkinZip.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                MENU_RESET -> resetSkin()
                MENU_AUDIO -> sendAudioSettings(open = true)
                MENU_SKINS -> sendSkins(open = true)
                MENU_SLEEP -> send(JSONObject().put("type", "sleep-open"))
                MENU_LIBRARY -> sendLibrarySettings(open = true)
                MENU_FULLSCREEN -> setFullscreen(true)
                MENU_STARTER -> saveStarter.launch("muj-skin.zip")
                else -> skinList.getOrNull(item.itemId - MENU_SKIN_BASE)?.let(::applySkin)
            }
            true
        }
        menu.show()
    }

    // ----------------------------------------------------------------- WebView

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView() {
        pageReady = false
        sentQueueVersion = -1
        val loaderBuilder = WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/userskins/", WebViewAssetLoader.InternalStoragePathHandler(this, skins.userSkinsDir))
            .addPathHandler("/covers/", WebViewAssetLoader.InternalStoragePathHandler(this, library.coversDir))
        // Vývojový náhled skinu jen v debug buildu (release cestu /devskin/ vůbec neobsluhuje).
        if (app.isDebuggable) {
            skins.devDir.mkdirs()
            loaderBuilder.addPathHandler("/devskin/", WebViewAssetLoader.InternalStoragePathHandler(this, skins.devDir))
        }
        val loader = loaderBuilder.build()
        val wv = WebView(this)
        wv.settings.apply {
            javaScriptEnabled = true // jen pro vlastní ui/app.js; skiny JS obsahovat nesmí
            allowFileAccess = false
            allowContentAccess = false
            domStorageEnabled = false
            setGeolocationEnabled(false)
            mediaPlaybackRequiresUserGesture = true
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
        }
        wv.setBackgroundColor(Color.BLACK)
        wv.webViewClient = object : WebViewClientCompat() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url
                if (url.scheme == "https" && url.host == HOST) return loader.shouldInterceptRequest(url)
                Log.w(TAG, "blokován požadavek mimo aplikaci: $url")
                return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                Log.w(TAG, "WebView renderer spadl (crash=${detail.didCrash()}), vytvářím znovu")
                if (view === webView) {
                    destroyWebView()
                    createWebView()
                }
                return true
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(wv, "ospNative", setOf("https://$HOST")) { _, message, _, isMainFrame, _ ->
                if (isMainFrame) message.data?.let(::onUiMessage)
            }
        } else {
            Toast.makeText(this, "Tato verze WebView je příliš stará", Toast.LENGTH_LONG).show()
        }
        webContainer.addView(wv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        webView = wv
        wv.loadUrl("https://$HOST/assets/ui/index.html")
    }

    private fun destroyWebView() {
        webView?.let {
            webContainer.removeView(it)
            it.destroy()
        }
        webView = null
        pageReady = false
    }

    private fun send(msg: JSONObject) {
        val wv = webView ?: return
        if (!pageReady) return
        wv.evaluateJavascript("window.osp&&window.osp.receive(${JSONObject.quote(msg.toString())})", null)
    }

    /** Povolené povely z UI. Nic jiného nativní strana nevykoná. */
    private fun onUiMessage(raw: String) {
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (msg.optString("cmd")) {
            "ready" -> {
                pageReady = true
                sentQueueVersion = -1
                sendSkin(app.devSkin ?: skins.active())
                pushState()
                sendScan(library.progress)
                sendDisplay()
                lyricsFor = null
                maybeSendLyrics(engine.snapshot().current)
            }
            "lib" -> libCall(msg)
            "play-tracks" -> playTracks(msg)
            "scan" -> library.scanAll()
            "scan-cancel" -> library.cancelScan()
            "root-remove" -> confirmRemoveRoot(msg.optLong("id", -1), msg.optString("name"))
            "perf" -> onPerf(msg)
            "play-pause" -> engine.togglePlayPause()
            "next" -> engine.next()
            "prev" -> engine.previous()
            "play-index" -> engine.playIndex(msg.optInt("index", -1))
            "seek" -> engine.seekTo(msg.optLong("ms", 0))
            "shuffle" -> engine.setShuffle(!engine.snapshot().shuffle)
            "repeat" -> engine.cycleRepeat()
            "queue-move" -> engine.moveInQueue(msg.optInt("from", -1), msg.optInt("to", -1))
            "queue-remove" -> engine.removeFromQueue(msg.optInt("index", -1))
            "play-next", "add-queue" -> enqueue(msg)
            "audio-get" -> sendAudioSettings(open = false)
            "display-set" -> {
                if (msg.has("viz")) vizEnabled = msg.optBoolean("viz", true)
                if (msg.has("calm")) calmMotion = msg.optBoolean("calm", false)
                startMeter()
                sendDisplay()
            }
            "sleep-set" -> engine.setSleep(
                runCatching { cz.osp.player.playback.SleepMode.valueOf(msg.optString("mode", "OFF")) }.getOrDefault(cz.osp.player.playback.SleepMode.OFF),
                msg.optInt("minutes", 0),
            )
            "library-settings" -> sendLibrarySettings(open = false)
            "library-settings-set" -> {
                if (msg.has("coverLimitMb")) library.coverLimitMb = msg.optInt("coverLimitMb", 0)
                if (msg.has("scanOnStart")) library.scanOnStart = msg.optBoolean("scanOnStart", false)
                sendLibrarySettings(open = false)
            }
            "covers-clear" -> {
                library.clearCoverCache()
                main.postDelayed({ sendLibrarySettings(open = false) }, 500)
            }
            "skins-list" -> sendSkins(open = false)
            "skin-use" -> skins.find(msg.optString("id"))?.let(::applySkin)
            "skin-delete" -> confirmDeleteSkin(msg.optString("id"))
            "skin-import" -> pickSkinZip.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
            "skin-starter" -> saveStarter.launch("muj-skin.zip")
            "audio-set" -> msg.optJSONObject("settings")?.let { engine.updateSettings(AudioSettings.fromJson(it)); sendAudioSettings(open = false) }
            "pick-folder" -> pickFolder.launch(null)
            "skin-applied" -> {
                // Jakýkoli normální skin ukončí vývojový náhled.
                if (!msg.optString("id").startsWith(cz.osp.player.skins.SkinManager.DEV_PREFIX)) app.devSkin = null
                skins.confirmApplied(msg.optString("id"))
                sendSkins(open = false)
                cz.osp.player.widget.WidgetUpdater.update(this) // barvy widgetu podle skinu
            }
            "skin-failed" -> Toast.makeText(this, "Skin se nepodařilo načíst – zůstává původní vzhled", Toast.LENGTH_LONG).show()
            else -> Log.w(TAG, "neznámý povel z UI: ${msg.optString("cmd")}")
        }
    }

    private fun pushState() {
        if (!pageReady) return
        val s: EngineSnapshot = engine.snapshot()
        val cur = s.current
        val json = JSONObject()
            .put("type", "state")
            .put("status", s.status.name.lowercase())
            .put("playWhenReady", s.playWhenReady)
            .put("index", s.index)
            .put("count", s.queue.size)
            .put("title", cur?.title ?: "")
            .put("artist", cur?.artist ?: JSONObject.NULL)
            .put("album", cur?.album ?: JSONObject.NULL)
            .put("cover", if (cur?.albumId != null && cur.cover > 0) "/covers/${cur.albumId}-l.jpg?v=${cur.cover}" else JSONObject.NULL)
            .put("format", cur?.extension?.uppercase() ?: "")
            .put("sampleRate", s.sampleRate)
            .put("channels", s.channels)
            .put("positionMs", s.positionMs)
            .put("durationMs", s.durationMs)
            .put("error", s.error ?: JSONObject.NULL)
            .put("queueVersion", s.queueVersion)
            .put("shuffle", s.shuffle)
            .put("repeat", s.repeat.name.lowercase())
            .put("hasLyrics", cur?.lrcUri != null)
            .put("trackId", cur?.id ?: JSONObject.NULL)
            .put("sleepMode", s.sleepMode.name)
            .put("sleepRemainingMs", s.sleepRemainingMs)

        if (s.queueVersion != sentQueueVersion) {
            json.put("queue", JSONArray(s.queue.map { it.title }))
            sentQueueVersion = s.queueVersion
        }
        send(json)
        maybeSendLyrics(cur)
    }

    // ------------------------------------------------------------------- skiny

    private fun sendSkin(entry: SkinEntry) {
        send(JSONObject().put("type", "skin").put("id", entry.id).put("href", entry.href))
    }

    private fun applySkin(entry: SkinEntry) {
        if (!pageReady) {
            Toast.makeText(this, "Rozhraní se ještě načítá", Toast.LENGTH_SHORT).show()
            return
        }
        sendSkin(entry) // uloží se až po potvrzení „skin-applied“
    }

    private fun resetSkin() {
        app.devSkin = null
        skins.resetToDefault()
        // Nové WebView zaručí obnovu i po rozbitém CSS nebo zamrzlé stránce. Hudba hraje dál.
        destroyWebView()
        createWebView()
        Toast.makeText(this, "Obnoven výchozí skin ${skins.defaultSkin.name}", Toast.LENGTH_SHORT).show()
    }

    private fun importSkin(uri: Uri) {
        io.execute {
            val result = runCatching { skins.import(uri) }
            main.post {
                result.onSuccess {
                    Toast.makeText(this, "Skin „${it.name}“ ${it.version} nainstalován", Toast.LENGTH_SHORT).show()
                    applySkin(it)
                    sendSkins(open = false)
                }.onFailure {
                    Log.w(TAG, "import skinu", it)
                    val code = (it as? cz.osp.player.skins.SkinRejected)?.code
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Skin nelze nainstalovat")
                        .setMessage((it.message ?: it.javaClass.simpleName) +
                            (if (code != null) "\n\nKód: $code (viz návod pro autory skinů)" else "") +
                            "\n\nPůvodní vzhled zůstal beze změny.")
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }
    }

    /** Otevření ZIPu ze Souborů nebo sdílení z jiné aplikace. Vždy se zeptá. */
    private fun handleSkinIntent(i: Intent?) {
        i ?: return
        val uri: Uri? = when (i.action) {
            Intent.ACTION_VIEW -> i.data
            Intent.ACTION_SEND -> if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") (i.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
            else -> null
        }
        if (uri == null || i.getBooleanExtra(HANDLED, false)) return
        i.putExtra(HANDLED, true) // po rotaci se dotaz neopakuje
        android.app.AlertDialog.Builder(this)
            .setTitle("Nainstalovat skin?")
            .setMessage("Soubor se ověří (jen CSS, obrázky a fonty, žádné skripty ani odkazy na internet) a pak se skin použije. Kdykoli ho můžeš smazat nebo obnovit výchozí vzhled.")
            .setPositiveButton("Nainstalovat") { _, _ -> importSkin(uri) }
            .setNegativeButton("Zrušit", null)
            .show()
    }

    private fun sendSkins(open: Boolean) {
        val active = skins.active().id
        val items = JSONArray(skins.list().map { it.toJson(it.id == active) })
        send(JSONObject().put("type", "skins").put("open", open).put("items", items))
    }

    private fun confirmDeleteSkin(id: String) {
        val entry = skins.find(id) ?: return
        if (entry.builtin) return
        android.app.AlertDialog.Builder(this)
            .setTitle("Smazat skin „${entry.name}“?")
            .setMessage("Skin se odstraní z aplikace. Pokud je právě použitý, vrátí se výchozí vzhled.")
            .setPositiveButton("Smazat") { _, _ ->
                val wasActive = skins.active().id == id
                skins.delete(id)
                if (wasActive) sendSkin(skins.defaultSkin)
                sendSkins(open = false)
            }
            .setNegativeButton("Zrušit", null)
            .show()
    }

    private fun exportStarter(uri: Uri) {
        io.execute {
            val ok = runCatching { contentResolver.openOutputStream(uri)?.use { skins.exportStarter(it) } != null }.getOrDefault(false)
            main.post {
                Toast.makeText(this, if (ok) "Vzor skinu uložen – uprav style.css, zabal do ZIPu a nainstaluj." else "Vzor skinu se nepodařilo uložit", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ------------------------------------------------------------------ složka

    private fun onFolderPicked(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            Log.w(TAG, "poskytovatel nedovolil trvalé oprávnění", e)
            Toast.makeText(this, "Oprávnění ke složce platí jen do restartu aplikace", Toast.LENGTH_LONG).show()
        }
        library.addRoot(uri)
    }

    /**
     * Systémové „Zpět“ nejdřív nabídne UI (zavřít panel, o úroveň výš v knihovně, na přehrávač).
     * Když UI nic nezpracuje nebo je rozbité, chová se Zpět standardně.
     */
    private fun installBackHandler() {
        val callback = object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (fullscreen) {
                    setFullscreen(false)
                    return
                }
                val wv = webView
                if (wv == null || !pageReady) {
                    passBack()
                    return
                }
                wv.evaluateJavascript("!!(window.osp&&window.osp.back&&window.osp.back())") { handled ->
                    if (handled != "true") passBack()
                }
            }

            private fun passBack() {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        }
        onBackPressedDispatcher.addCallback(this, callback)
    }

    /** v0.1 si pamatovala jednu složku v preferencích; převede ji do knihovny. */
    private fun migrateV01Folder() {
        val saved = prefs.getString(PREF_FOLDER, null)?.let(Uri::parse) ?: return
        prefs.edit().remove(PREF_FOLDER).apply()
        if (contentResolver.persistedUriPermissions.any { it.uri == saved && it.isReadPermission }) library.addRoot(saved)
    }

    // ---------------------------------------------------------------- knihovna

    private fun libCall(msg: JSONObject) {
        val method = msg.optString("method")
        val reqId = msg.optInt("reqId")
        if (method !in UI_LIB_METHODS) {
            Log.w(TAG, "UI nesmí volat metodu knihovny $method")
            return
        }
        val args = msg.optJSONObject("args") ?: JSONObject()
        io.execute {
            val reply = JSONObject().put("type", "lib-result").put("reqId", reqId)
            runCatching { library.call(method, args) }
                .onSuccess { reply.put("ok", true).put("data", org.json.JSONTokener(it).nextValue()) }
                .onFailure { reply.put("ok", false).put("error", it.message ?: "chyba") }
            main.post { send(reply) }
        }
    }

    private fun playTracks(msg: JSONObject) {
        val ids = msg.optJSONArray("ids") ?: return
        val index = msg.optInt("index", 0)
        val list = (0 until ids.length()).map { ids.getLong(it) }
        io.execute {
            val tracks = runCatching { library.tracksByIds(list) }.getOrElse { emptyList() }
            // Nedostupné skladby se vynechají – dohledat nový index vybrané skladby.
            val wanted = list.getOrNull(index)
            val start = tracks.indexOfFirst { it.id == wanted }.coerceAtLeast(0)
            main.post {
                if (tracks.isEmpty()) {
                    showMessage("Skladby nejsou dostupné (složka chybí nebo byla přesunuta).")
                } else {
                    engine.setQueue(tracks)
                    engine.playIndex(start)
                }
            }
        }
    }

    private fun sendScan(p: ScanProgress) {
        send(
            JSONObject().put("type", "scan").put("running", p.running).put("root", p.rootName).put("phase", p.phase)
                .put("found", p.found).put("read", p.read).put("failed", p.failed)
                .put("message", p.message ?: JSONObject.NULL),
        )
    }

    private fun confirmRemoveRoot(id: Long, name: String) {
        if (id < 0) return
        android.app.AlertDialog.Builder(this)
            .setTitle("Odebrat složku „$name“?")
            .setMessage("Skladby z ní zmizí z knihovny. Soubory v telefonu zůstanou a playlisty se nesmažou – po opětovném přidání složky se skladby vrátí.")
            .setPositiveButton("Odebrat") { _, _ -> library.removeRoot(id) }
            .setNegativeButton("Zrušit", null)
            .show()
    }

    private fun enqueue(msg: JSONObject) {
        val ids = msg.optJSONArray("ids") ?: return
        val list = (0 until ids.length()).map { ids.getLong(it) }
        val next = msg.optString("cmd") == "play-next"
        io.execute {
            val tracks = runCatching { library.tracksByIds(list) }.getOrElse { emptyList() }
            main.post {
                if (tracks.isEmpty()) return@post
                if (next) engine.playNext(tracks) else engine.addToQueue(tracks)
                showMessage(if (next) "Zařazeno jako další" else "Přidáno do fronty")
            }
        }
    }

    private fun sendLibrarySettings(open: Boolean) {
        io.execute {
            val roots = runCatching { JSONArray(library.call("roots")) }.getOrElse { JSONArray() }
            val cache = library.coverCacheInfo()
            val json = JSONObject().put("type", "library-settings").put("open", open)
                .put("roots", roots).put("cacheBytes", cache.bytes).put("cacheFiles", cache.files)
                .put("coverLimitMb", library.coverLimitMb).put("scanOnStart", library.scanOnStart)
            main.post { send(json) }
        }
    }

    private fun sendAudioSettings(open: Boolean) {
        send(JSONObject().put("type", "audio").put("open", open).put("settings", engine.snapshot().settings.toJson())
            .put("display", JSONObject().put("viz", vizEnabled).put("calm", calmMotion)))
    }

    // Texty: načtou se jen pro aktuální skladbu, z lokálního .lrc vedle souboru.
    private var lyricsFor: Uri? = null

    private fun maybeSendLyrics(cur: cz.osp.player.library.Track?) {
        val uri = cur?.lrcUri
        if (uri == lyricsFor) return
        lyricsFor = uri
        if (uri == null) {
            send(JSONObject().put("type", "lyrics").put("lines", JSONArray()))
            return
        }
        io.execute {
            val lines = runCatching { library.lyrics(uri) }.getOrElse {
                Log.w(TAG, "text nelze načíst", it)
                JSONArray()
            }
            main.post {
                if (lyricsFor == uri) send(JSONObject().put("type", "lyrics").put("lines", lines))
            }
        }
    }

    /** Měření z UI se zapisuje do logcatu pod značkou OSP-Perf. */
    private fun onPerf(msg: JSONObject) {
        val name = msg.optString("name")
        val ms = msg.optDouble("ms")
        if (name == "first-list" && !firstListLogged) {
            firstListLogged = true
            Log.i("OSP-Perf", "first-list: ${SystemClock.elapsedRealtime() - app.startedAt} ms od startu procesu, stránka $ms ms, řádků ${msg.optInt("rows")}")
        } else {
            Log.i("OSP-Perf", "$name: $ms ms, řádků ${msg.optInt("rows")}")
        }
    }

    private fun showMessage(text: String) {
        if (pageReady) send(JSONObject().put("type", "message").put("text", text))
        else Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    private fun maybeAskNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !prefs.getBoolean("askedNotifications", false)
        ) {
            prefs.edit().putBoolean("askedNotifications", true).apply()
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    companion object {
        private const val TAG = "OSP-UI"
        private const val HOST = "appassets.androidplatform.net"
        private const val PREF_FOLDER = "folderTree"
        private const val HANDLED = "cz.osp.player.SKIN_INTENT_HANDLED"
        private const val MENU_FOLDER = 1
        private const val MENU_IMPORT = 2
        private const val MENU_RESET = 3
        private const val MENU_AUDIO = 4
        private const val MENU_SKINS = 5
        private const val MENU_STARTER = 6
        private const val MENU_SLEEP = 7
        private const val MENU_LIBRARY = 8
        private const val MENU_FULLSCREEN = 9
        private const val MENU_SKIN_BASE = 100

        /** Metody knihovny, které smí volat webové UI. Sken a správa složek mezi nimi nejsou. */
        private val UI_LIB_METHODS = setOf(
            "roots", "stats", "tracks", "albums", "artists", "album_tracks", "artist_tracks", "folders",
            "playlists", "playlist_items", "playlist_create", "playlist_rename", "playlist_delete",
            "playlist_add", "playlist_remove_item", "playlist_move_item",
        )
    }
}
