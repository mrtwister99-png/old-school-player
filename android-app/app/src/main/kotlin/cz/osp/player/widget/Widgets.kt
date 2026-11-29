package cz.osp.player.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Log
import android.widget.RemoteViews
import cz.osp.player.App
import cz.osp.player.R
import cz.osp.player.playback.Status
import cz.osp.player.ui.MainActivity
import java.io.File

/** Malý widget (3×1): přehrát/pauza a název. */
class SmallWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = WidgetUpdater.update(context)
}

/** Velký widget (4×2): obal, název, interpret, předchozí/přehrát/další. */
class LargeWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = WidgetUpdater.update(context)
}

/**
 * Tlačítka widgetu. Ovládají tentýž engine jako aplikace a notifikace. Když proces neběžel,
 * napojí se na přehrávací službu (hudba pak může hrát na pozadí) a „přehrát“ počká na obnovu fronty.
 */
class WidgetActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as App
        app.connectSession()
        val engine = app.engine
        Log.i("OSP-Widget", "akce ${intent.action}")
        when (intent.action) {
            ACTION_TOGGLE -> engine.togglePlayPause()
            ACTION_NEXT -> engine.next()
            ACTION_PREV -> engine.previous()
        }
    }

    companion object {
        const val ACTION_TOGGLE = "cz.osp.player.widget.TOGGLE"
        const val ACTION_NEXT = "cz.osp.player.widget.NEXT"
        const val ACTION_PREV = "cz.osp.player.widget.PREV"
    }
}

/**
 * Vykreslení widgetů. Ze skinu se přebírají JEN barvy z `skin.json` → `widget`
 * (background, foreground, accent); libovolné CSS do widgetu nejde. Bez nich výchozí vzhled.
 */
object WidgetUpdater {
    private const val DEFAULT_BG = 0xFF1A1B1C.toInt()
    private const val DEFAULT_FG = 0xFFE9E6DF.toInt()
    private const val DEFAULT_ACCENT = 0xFFC7E85A.toInt()

    private var lastKey: String? = null

    /** Překreslí jen při změně skladby, stavu nebo skinu (ne při každém posunu pozice). */
    fun updateIfChanged(context: Context) {
        val app = context.applicationContext as App
        val s = app.engine.snapshot()
        val key = "${s.queueVersion}|${s.index}|${s.status}|${s.playWhenReady}|${app.skins.active().id}|${s.current?.cover}"
        if (key == lastKey) return
        lastKey = key
        update(context)
    }

    fun update(context: Context) {
        val app = context.applicationContext as App
        val manager = AppWidgetManager.getInstance(app)
        val small = manager.getAppWidgetIds(ComponentName(app, SmallWidget::class.java))
        val large = manager.getAppWidgetIds(ComponentName(app, LargeWidget::class.java))
        if (small.isEmpty() && large.isEmpty()) return

        val s = app.engine.snapshot()
        val cur = s.current
        val playing = s.playWhenReady && (s.status == Status.PLAYING || s.status == Status.LOADING)
        val title = cur?.title ?: "Old School Player"
        val artist = listOfNotNull(cur?.artist, cur?.album).joinToString(" — ").ifEmpty { if (cur == null) "Vyber hudbu v aplikaci" else "" }
        val colors = app.skins.active().widget
        val bg = parse(colors?.get("background"), DEFAULT_BG)
        val fg = parse(colors?.get("foreground"), DEFAULT_FG)
        val accent = parse(colors?.get("accent"), DEFAULT_ACCENT)
        val cover = cur?.albumId?.takeIf { cur.cover > 0 }?.let { id ->
            File(app.library.coversDir, "$id-s.jpg").takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.path) }
        }

        fun build(layout: Int): RemoteViews = RemoteViews(app.packageName, layout).apply {
            setInt(R.id.widget_root, "setBackgroundColor", bg)
            setTextViewText(R.id.widget_title, title)
            setTextViewText(R.id.widget_artist, artist)
            setTextColor(R.id.widget_title, fg)
            setTextColor(R.id.widget_artist, fg)
            setTextViewText(R.id.widget_play, if (playing) "❚❚" else "▶")
            setContentDescription(R.id.widget_play, if (playing) "Pozastavit" else "Přehrát")
            setTextColor(R.id.widget_play, accent)
            setOnClickPendingIntent(R.id.widget_play, action(app, WidgetActionReceiver.ACTION_TOGGLE, 1))
            setOnClickPendingIntent(R.id.widget_open, openApp(app))
            if (layout == R.layout.widget_large) {
                setTextColor(R.id.widget_prev, accent)
                setTextColor(R.id.widget_next, accent)
                setOnClickPendingIntent(R.id.widget_prev, action(app, WidgetActionReceiver.ACTION_PREV, 2))
                setOnClickPendingIntent(R.id.widget_next, action(app, WidgetActionReceiver.ACTION_NEXT, 3))
                if (cover != null) {
                    setImageViewBitmap(R.id.widget_cover, cover)
                } else {
                    setImageViewResource(R.id.widget_cover, R.drawable.ic_launcher_foreground)
                    setInt(R.id.widget_cover, "setBackgroundColor", accent)
                }
            }
        }

        if (small.isNotEmpty()) manager.updateAppWidget(small, build(R.layout.widget_small))
        if (large.isNotEmpty()) manager.updateAppWidget(large, build(R.layout.widget_large))
    }

    private fun parse(hex: String?, fallback: Int): Int = runCatching {
        val h = hex!!.removePrefix("#")
        val full = if (h.length == 3) h.map { "$it$it" }.joinToString("") else h
        Color.parseColor("#FF$full")
    }.getOrDefault(fallback)

    private fun action(context: Context, action: String, code: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context, code,
            Intent(context, WidgetActionReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun openApp(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context, 10,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
}
