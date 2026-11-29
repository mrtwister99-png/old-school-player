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
import cz.osp.player.library.FolderScanner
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
    private val skins get() = app.skins
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("library", Context.MODE_PRIVATE) }

    private lateinit var webContainer: FrameLayout
    private var webView: WebView? = null
    private var pageReady = false
    private var sentQueueVersion = -1
    private var resumed = false
    private var controllerFuture: ListenableFuture<MediaController>? = null

    private val engineListener = PlayerEngine.Listener { pushState() }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) onFolderPicked(uri)
    }
    private val pickSkinZip = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importSkin(uri)
    }
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val ticker = object : Runnable {
        override fun run() {
            if (resumed && pageReady && engine.snapshot().status == Status.PLAYING) {
                val s = engine.snapshot()
                send(JSONObject().put("type", "position").put("positionMs", s.positionMs).put("durationMs", s.durationMs))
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
        restoreFolderIfNeeded()
        maybeAskNotificationPermission()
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
        pushState()
    }

    override fun onPause() {
        resumed = false
        main.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onStop() {
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onStop()
    }

    override fun onDestroy() {
        engine.removeListener(engineListener)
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
        webContainer = FrameLayout(this)
        root.addView(webContainer, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        return root
    }

    private fun showMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        val active = skins.active().id
        val skinList = skins.list()
        menu.menu.add(0, MENU_FOLDER, 0, "Vybrat složku s hudbou…")
        skinList.forEachIndexed { i, s ->
            val label = (if (s.id == active) "● " else "○ ") + "Skin: " + s.name + if (s.builtin) "" else " (vlastní)"
            menu.menu.add(1, MENU_SKIN_BASE + i, 10 + i, label)
        }
        menu.menu.add(2, MENU_IMPORT, 100, "Importovat skin (ZIP)…")
        menu.menu.add(2, MENU_RESET, 101, "Obnovit výchozí skin")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_FOLDER -> pickFolder.launch(null)
                MENU_IMPORT -> pickSkinZip.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                MENU_RESET -> resetSkin()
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
        val loader = WebViewAssetLoader.Builder()
            .setDomain(HOST)
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/userskins/", WebViewAssetLoader.InternalStoragePathHandler(this, skins.userSkinsDir))
            .build()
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
                sendSkin(skins.active())
                pushState()
            }
            "play-pause" -> engine.togglePlayPause()
            "next" -> engine.next()
            "prev" -> engine.previous()
            "play-index" -> engine.playIndex(msg.optInt("index", -1))
            "pick-folder" -> pickFolder.launch(null)
            "skin-applied" -> skins.confirmApplied(msg.optString("id"))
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
            .put("format", cur?.extension?.uppercase() ?: "")
            .put("sampleRate", s.sampleRate)
            .put("channels", s.channels)
            .put("positionMs", s.positionMs)
            .put("durationMs", s.durationMs)
            .put("error", s.error ?: JSONObject.NULL)
            .put("queueVersion", s.queueVersion)
            .put("hasFolder", prefs.getString(PREF_FOLDER, null) != null)
        if (s.queueVersion != sentQueueVersion) {
            json.put("queue", JSONArray(s.queue.map { it.title }))
            sentQueueVersion = s.queueVersion
        }
        send(json)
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
                    Toast.makeText(this, "Skin „${it.name}“ nainstalován", Toast.LENGTH_SHORT).show()
                    applySkin(it)
                }.onFailure {
                    Log.w(TAG, "import skinu", it)
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Skin nelze importovat")
                        .setMessage(it.message ?: it.javaClass.simpleName)
                        .setPositiveButton("OK", null)
                        .show()
                }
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
        prefs.edit().putString(PREF_FOLDER, uri.toString()).apply()
        scan(uri, announce = true)
    }

    private fun restoreFolderIfNeeded() {
        if (engine.snapshot().queue.isNotEmpty()) return // engine už frontu má (např. po rotaci)
        val saved = prefs.getString(PREF_FOLDER, null)?.let(Uri::parse) ?: return
        val granted = contentResolver.persistedUriPermissions.any { it.uri == saved && it.isReadPermission }
        if (granted) scan(saved, announce = false) else showMessage("Oprávnění ke složce vypršelo – vyber ji znovu.")
    }

    private fun scan(uri: Uri, announce: Boolean) {
        io.execute {
            val result = runCatching { FolderScanner.scan(applicationContext, uri) }
            main.post {
                result.onSuccess { tracks ->
                    engine.setQueue(tracks)
                    if (tracks.isEmpty()) showMessage("Ve složce nejsou žádné soubory MP3 ani FLAC.")
                    else if (announce) showMessage("Načteno skladeb: ${tracks.size}")
                }.onFailure {
                    Log.w(TAG, "sken složky", it)
                    showMessage("Složku nelze přečíst: ${it.message}")
                }
            }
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
        private const val MENU_FOLDER = 1
        private const val MENU_IMPORT = 2
        private const val MENU_RESET = 3
        private const val MENU_SKIN_BASE = 100
    }
}
