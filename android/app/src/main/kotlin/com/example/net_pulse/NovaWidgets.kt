package com.example.net_pulse

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.view.View
import android.widget.RemoteViews
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToLong

/**
 * Nova's home-screen widgets:
 *
 *   Speed              the last result, live while a test runs, and a
 *                      button that tests right on the widget (NovaTasks)
 *   Speed and traffic  the same, with this hour's, today's and this
 *                      month's data
 *   Traffic            the data alone, with the month's forecast
 *   Apps today         the apps that used the most data today, with their
 *                      icons (needs Usage access)
 *   Network            how many devices answered the last scan, who's new,
 *                      and a button that scans again
 *
 * Test results, the network and the words come from the app — the same
 * snapshot the Mac widgets get (widget_bridge.dart). The traffic and the
 * apps Android tells the widgets itself, so they stay current while Nova
 * is closed: NovaJob redraws them every quarter of an hour.
 */
object NovaWidgets {
    private const val PREFS = "nova_widgets"
    private const val KEY = "snapshot"
    private const val SAVED_AT = "saved_at"
    private const val BUSY = "busy_"

    /** A "Testing…" older than this was left behind by an app that stopped. */
    private const val STALE_MS = 3 * 60 * 1000L

    /** How long "Test failed" stands in for the time of the last result. */
    private const val FAILED_SHOWN_MS = 30 * 60 * 1000L

    /**
     * While a test runs the widgets redraw every second; the traffic and the
     * apps are asked for at most this often.
     */
    private const val READ_EVERY_MS = 20_000L

    // The app's palette (Palette in NovaWidgets.swift).
    private val DOWN = 0xFF818CF8.toInt()
    private val UP = 0xFFE879F9.toInt()
    private val ALT = 0xFF60A5FA.toInt()
    private val INFO = 0xFF6366F1.toInt()
    private val RED = 0xFFFB7185.toInt()
    private val SLATE = 0xFF475569.toInt()
    private val TEXT_LO = 0x80FFFFFF.toInt()

    private val UNITS = arrayOf("B", "KB", "MB", "GB", "TB")
    private val APP_ROWS = intArrayOf(R.id.app_row_0, R.id.app_row_1, R.id.app_row_2, R.id.app_row_3)
    private val APP_ICONS = intArrayOf(R.id.app_icon_0, R.id.app_icon_1, R.id.app_icon_2, R.id.app_icon_3)
    private val APP_NAMES = intArrayOf(R.id.app_name_0, R.id.app_name_1, R.id.app_name_2, R.id.app_name_3)
    private val APP_BYTES = intArrayOf(R.id.app_bytes_0, R.id.app_bytes_1, R.id.app_bytes_2, R.id.app_bytes_3)

    private enum class Kind(val key: String, val provider: Class<out AppWidgetProvider>) {
        SPEED("speed", SpeedWidget::class.java),
        DASH("dash", DashWidget::class.java),
        TRAFFIC("traffic", TrafficWidget::class.java),
        APPS("apps", AppsWidget::class.java),
        NETWORK("network", NetworkWidget::class.java),
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var queued = false
    private val callbacks = mutableListOf<() -> Unit>()
    private var settleAt = 0L

    // The last reads of the traffic and the apps (worker thread only).
    private var usageAt = 0L
    private var usageRead: TrafficBook.Usage? = null
    private var appsAt = 0L
    private var appsRead: List<AppTraffic.AppBytes>? = null

    /** Keeps the app's snapshot and redraws every widget on the screen. */
    fun save(context: Context, json: String) {
        prefs(context).edit().putString(KEY, json).putLong(SAVED_AT, System.currentTimeMillis()).apply()
        refresh(context)
    }

    /** Marks a widget's test or scan (NovaTasks) as under way, or over. */
    fun setBusy(context: Context, kind: String, busy: Boolean) {
        val editor = prefs(context).edit()
        if (busy) editor.putLong(BUSY + kind, System.currentTimeMillis()) else editor.remove(BUSY + kind)
        editor.apply()
        refresh(context)
    }

    /** Whether a widget of [key] ("speed", "network", …) is on the home screen. */
    fun has(context: Context, key: String?): Boolean {
        val kind = Kind.values().firstOrNull { it.key == key } ?: return false
        return ids(context, kind).isNotEmpty()
    }

    /** One of the app's words, in the app's language once it has run. */
    fun label(context: Context, key: String, english: String): String =
        labelFrom(load(prefs(context))?.optJSONObject("labels"), key, english)

    /** Opens Nova on [url]; NovaEngine hands the link to Dart. */
    fun openApp(context: Context, url: String, code: Int): PendingIntent {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url), context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            context, code, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /**
     * Redraws every widget, off the main thread: reading the traffic takes a
     * moment. Calls that come while one is waiting share it; [done] runs on
     * the main thread afterwards.
     */
    fun refresh(context: Context, done: (() -> Unit)? = null) {
        val app = context.applicationContext
        synchronized(lock) {
            if (done != null) callbacks.add(done)
            if (queued) return
            queued = true
        }
        worker.execute {
            val waiting = synchronized(lock) {
                queued = false
                val list = callbacks.toList()
                callbacks.clear()
                list
            }
            try {
                draw(app)
            } catch (e: Exception) {
                // The next refresh tries again.
            }
            for (callback in waiting) main.post { callback() }
        }
    }

    private fun draw(context: Context) {
        // Nova's own traffic book counts on, widgets or not (TrafficBook).
        try {
            TrafficBook.sample(context)
        } catch (e: Exception) {
            // Counted next time.
        }
        val placed = Kind.values().associateWith { ids(context, it) }
        if (placed.values.all { it.isEmpty() }) return
        val data = gather(context, placed)
        val manager = AppWidgetManager.getInstance(context)
        for ((kind, widgetIds) in placed) {
            for (id in widgetIds) {
                val views = try {
                    build(context, kind, data, manager.getAppWidgetOptions(id))
                } catch (e: Exception) {
                    null
                } ?: continue
                manager.updateAppWidget(id, views)
            }
        }
        // A "Testing…" left behind by an app that stopped goes away on its own.
        if ((data.testing || data.scanning) && data.now - settleAt > 60_000L) {
            settleAt = data.now
            NovaJob.redrawIn(context, STALE_MS + 5_000L)
        }
    }

    /** What the widgets show, read once for all of them. */
    private class Data(
        val snapshot: JSONObject?,
        val now: Long,
        val testing: Boolean,
        val scanning: Boolean,
        val usage: TrafficBook.Usage?,
        val appsAllowed: Boolean,
        val apps: List<AppTraffic.AppBytes>?,
    ) {
        private val labels = snapshot?.optJSONObject("labels")

        fun label(key: String, english: String): String = labelFrom(labels, key, english)
    }

    private fun gather(context: Context, placed: Map<Kind, IntArray>): Data {
        val prefs = prefs(context)
        val snapshot = load(prefs)
        val now = System.currentTimeMillis()
        fun fresh(since: Long): Boolean {
            val age = now - since
            return since > 0 && age >= 0 && age < STALE_MS
        }
        val testing = fresh(prefs.getLong(BUSY + NovaTasks.TEST, 0L)) ||
            (snapshot?.optBoolean("running") == true && fresh(prefs.getLong(SAVED_AT, 0L)))
        val scanning = fresh(prefs.getLong(BUSY + NovaTasks.SCAN, 0L))

        fun shown(vararg kinds: Kind) = kinds.any { placed[it]?.isNotEmpty() == true }
        fun recent(at: Long) = now - at in 0 until READ_EVERY_MS
        val usage = if (shown(Kind.DASH, Kind.TRAFFIC)) {
            if (!recent(usageAt)) {
                usageRead = try {
                    TrafficBook.usage(context)
                } catch (e: Exception) {
                    null
                }
                usageAt = now
            }
            usageRead
        } else {
            null
        }
        val appsAllowed = shown(Kind.APPS) && AppTraffic.hasAccess(context)
        val apps = if (appsAllowed) {
            if (!recent(appsAt) || appsRead == null) {
                appsRead = try {
                    AppTraffic.today(context)
                } catch (e: Exception) {
                    null
                }
                appsAt = now
            }
            appsRead
        } else {
            null
        }
        return Data(snapshot, now, testing, scanning, usage, appsAllowed, apps)
    }

    private fun build(context: Context, kind: Kind, d: Data, options: Bundle?): RemoteViews {
        // The room the launcher gives the widget upright, in dp: a short one
        // drops its extras rather than cut its bottom row off.
        val height = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0) ?: 0
        return when (kind) {
            Kind.SPEED -> RemoteViews(context.packageName, R.layout.widget_speed).also {
                speed(context, it, d, height)
                it.setOnClickPendingIntent(R.id.root, openApp(context, "nova://open", 0))
            }
            Kind.DASH -> RemoteViews(context.packageName, R.layout.widget_dash).also {
                speed(context, it, d, height)
                traffic(it, d, height)
                it.setOnClickPendingIntent(R.id.root, openApp(context, "nova://open", 0))
                it.setOnClickPendingIntent(R.id.traffic, openApp(context, "nova://usage", 8))
            }
            Kind.TRAFFIC -> RemoteViews(context.packageName, R.layout.widget_traffic).also {
                traffic(it, d, height)
                it.setOnClickPendingIntent(R.id.root, openApp(context, "nova://usage", 8))
            }
            Kind.APPS -> RemoteViews(context.packageName, R.layout.widget_apps).also {
                apps(context, it, d, height)
                it.setOnClickPendingIntent(R.id.root, openApp(context, "nova://apps", 4))
            }
            Kind.NETWORK -> RemoteViews(context.packageName, R.layout.widget_network).also {
                network(context, it, d, height)
                it.setOnClickPendingIntent(R.id.root, openApp(context, "nova://lan", 5))
            }
        }
    }

    // ── Speed ────────────────────────────────────────────────────────────

    private fun speed(context: Context, views: RemoteViews, d: Data, height: Int) {
        val test = d.snapshot?.optJSONObject("test")
        val live = d.snapshot?.optJSONObject("live")
        val phase = live?.optString("phase").orEmpty()

        views.setTextViewText(R.id.test, if (d.testing) d.label("testing", "Testing…") else d.label("runTest", "Start test"))
        // While a test runs the button opens Nova on it instead.
        views.setOnClickPendingIntent(
            R.id.test,
            if (d.testing) openApp(context, "nova://open", 2) else NovaTasks.pendingIntent(context, NovaTasks.TEST, 1),
        )

        var age = ""
        var ageColor = TEXT_LO
        if (d.testing && live != null && phase.isNotEmpty()) {
            // The test as it happens: the phase, its speed, and what this test
            // has measured so far.
            val ping = phase == "ping"
            views.setTextViewText(R.id.label, d.label(phase, phase))
            views.setTextViewText(R.id.down, number(if (ping) live.optDouble("ping") else live.optDouble("mbps")))
            views.setTextViewText(R.id.unit, if (ping) "ms" else "Mbps")
            views.setTextColor(R.id.unit, if (ping) ALT else if (phase == "upload") UP else DOWN)
            views.setViewVisibility(R.id.unit, View.VISIBLE)
            views.setTextViewText(R.id.details, soFar(live, phase))
            views.setViewVisibility(R.id.grade, View.GONE)
        } else if (test != null) {
            views.setTextViewText(R.id.label, d.label("download", "Download"))
            views.setTextViewText(R.id.down, number(test.optDouble("down")))
            views.setTextViewText(R.id.unit, "Mbps")
            views.setTextColor(R.id.unit, DOWN)
            views.setViewVisibility(R.id.unit, View.VISIBLE)
            views.setTextViewText(
                R.id.details,
                "↑ ${number(test.optDouble("up"))} Mbps  ·  ${number(test.optDouble("ping"))} ms",
            )
            views.setTextViewText(R.id.grade, test.optString("grade"))
            views.setTextColor(R.id.grade, tierColor(test.optString("tierKey")))
            views.setViewVisibility(R.id.grade, View.VISIBLE)
            if (!d.testing) age = time(context, millis(test, "t"))
        } else {
            views.setTextViewText(R.id.label, d.label("download", "Download"))
            views.setTextViewText(R.id.down, "—")
            views.setViewVisibility(R.id.unit, View.GONE)
            views.setTextViewText(R.id.details, d.label("noTest", "No test yet"))
            views.setViewVisibility(R.id.grade, View.GONE)
        }

        // The last try failed — no connection, say — after the result shown.
        val failedAt = d.snapshot?.let { millis(it, "failedAt") } ?: 0L
        val lastAt = test?.let { millis(it, "t") } ?: 0L
        if (!d.testing && failedAt > lastAt && d.now - failedAt < FAILED_SHOWN_MS) {
            age = d.label("testFailed", "Test failed")
            ageColor = RED
        }
        views.setTextViewText(R.id.age, age)
        views.setTextColor(R.id.age, ageColor)

        views.setViewVisibility(R.id.label, if (tight(height, 145)) View.GONE else View.VISIBLE)
        views.setViewVisibility(R.id.details, if (tight(height, 125)) View.GONE else View.VISIBLE)
    }

    /** What a running test has measured, the phase on the big number aside. */
    private fun soFar(live: JSONObject, phase: String): String {
        val parts = mutableListOf<String>()
        live.optDouble("down").takeIf { !it.isNaN() && phase != "download" }?.let { parts += "↓ ${number(it)}" }
        live.optDouble("up").takeIf { !it.isNaN() && phase != "upload" }?.let { parts += "↑ ${number(it)}" }
        live.optDouble("ping").takeIf { !it.isNaN() && phase != "ping" }?.let { parts += "${number(it)} ms" }
        return parts.joinToString("  ·  ")
    }

    // ── Traffic ──────────────────────────────────────────────────────────

    private fun traffic(views: RemoteViews, d: Data, height: Int) {
        views.setTextViewText(R.id.traffic_title, d.label("traffic", "Traffic"))
        views.setTextViewText(R.id.today_label, d.label("today", "Today"))
        views.setTextViewText(R.id.month_label, d.label("month", "This month"))
        views.setTextViewText(R.id.forecast_label, d.label("forecast", "Forecast"))
        views.setTextViewText(R.id.hour_label, d.label("pastHour", "Past hour"))
        val usage = d.usage
        views.setTextViewText(R.id.today, if (usage == null) "—" else bytes(usage.today))
        views.setTextViewText(R.id.month, if (usage == null) "—" else bytes(usage.month))
        views.setTextViewText(R.id.hour, if (usage == null) "—" else bytes(usage.hour))
        val forecast = usage?.let { forecast(it) }
        if (forecast != null) views.setTextViewText(R.id.forecast, bytes(forecast))
        views.setViewVisibility(
            R.id.forecast_row,
            if (forecast == null || tight(height, 145)) View.GONE else View.VISIBLE,
        )
        views.setViewVisibility(R.id.today_label, if (tight(height, 125)) View.GONE else View.VISIBLE)
    }

    /** As the app works it out (UsageStats.monthForecastBytes): the month at this pace. */
    private fun forecast(usage: TrafficBook.Usage): Long? {
        val now = Calendar.getInstance()
        val daysInMonth = now.getActualMaximum(Calendar.DAY_OF_MONTH)
        val elapsed = (now.get(Calendar.DAY_OF_MONTH) - 1) +
            (now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)) / 1440.0
        val month = usage.month
        if (elapsed < 0.2 || month <= 0) return null // too early to say
        return (month / elapsed * daysInMonth).roundToLong()
    }

    // ── Apps today ───────────────────────────────────────────────────────

    private fun apps(context: Context, views: RemoteViews, d: Data, height: Int) {
        views.setTextViewText(R.id.apps_title, d.label("appsToday", "Apps today"))
        val list = d.apps
        if (!d.appsAllowed || list.isNullOrEmpty()) {
            views.setViewVisibility(R.id.apps_list, View.GONE)
            views.setViewVisibility(R.id.apps_empty, View.VISIBLE)
            views.setViewVisibility(R.id.apps_total, View.GONE)
            if (!d.appsAllowed) {
                views.setTextViewText(
                    R.id.apps_message,
                    d.label("appsAccess", "Android shows each app's traffic only to apps you allow under Usage access."),
                )
                views.setTextViewText(R.id.apps_allow, d.label("appsAllow", "Allow access"))
                views.setViewVisibility(R.id.apps_allow, View.VISIBLE)
                views.setOnClickPendingIntent(
                    R.id.apps_allow,
                    PendingIntent.getActivity(
                        context, 7, AppTraffic.accessSettings(),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    ),
                )
            } else {
                views.setTextViewText(R.id.apps_message, d.label("appsNone", "No app has used the network yet."))
                views.setViewVisibility(R.id.apps_allow, View.GONE)
            }
            return
        }

        views.setViewVisibility(R.id.apps_list, View.VISIBLE)
        views.setViewVisibility(R.id.apps_empty, View.GONE)
        views.setViewVisibility(R.id.apps_total, View.VISIBLE)
        views.setTextViewText(R.id.apps_total, bytes(list.sumOf { it.bytes }))
        val rows = if (tight(height, 130)) 3 else 4
        // Twice the size drawn, so icons stay sharp.
        val side = (36 * context.resources.displayMetrics.density).toInt().coerceIn(48, 144)
        for (i in APP_ROWS.indices) {
            val app = list.getOrNull(i)
            if (i >= rows || app == null) {
                // Empty rows keep their room, so the full ones stay put.
                views.setViewVisibility(APP_ROWS[i], if (i < rows) View.INVISIBLE else View.GONE)
                continue
            }
            views.setViewVisibility(APP_ROWS[i], View.VISIBLE)
            val name = appName(app, d)
            views.setTextViewText(APP_NAMES[i], name)
            views.setTextViewText(APP_BYTES[i], bytes(app.bytes))
            val icon = (if (app.pkg.isNotEmpty()) AppTraffic.icon(context, app.pkg, side) else null)
                ?: tile(name, app.kind, side)
            views.setImageViewBitmap(APP_ICONS[i], icon)
        }
    }

    private fun appName(app: AppTraffic.AppBytes, d: Data): String = when (app.kind) {
        "app" -> app.name.ifEmpty { app.pkg }
        "removed" -> d.label("appsRemoved", "Removed apps")
        "hotspot" -> d.label("appsHotspot", "Hotspot")
        else -> d.label("appsSystem", "Android system")
    }

    /** A letter on a coloured tile, for what has no icon of its own. */
    private fun tile(name: String, kind: String, side: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = when (kind) {
            "hotspot" -> ALT
            "removed" -> SLATE
            else -> INFO
        }
        val radius = side * 0.28f
        canvas.drawRoundRect(RectF(0f, 0f, side.toFloat(), side.toFloat()), radius, radius, paint)
        paint.color = Color.WHITE
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textSize = side * 0.5f
        paint.textAlign = Paint.Align.CENTER
        val letter = name.trim().take(1).uppercase(Locale.getDefault()).ifEmpty { "?" }
        canvas.drawText(letter, side / 2f, side / 2f - (paint.descent() + paint.ascent()) / 2f, paint)
        return bitmap
    }

    // ── Network ──────────────────────────────────────────────────────────

    private fun network(context: Context, views: RemoteViews, d: Data, height: Int) {
        views.setTextViewText(R.id.net_title, d.label("network", "Network"))
        views.setTextViewText(R.id.net_online, d.label("online", "devices online"))
        val net = d.snapshot?.optJSONObject("network")
        val newest = net?.optString("newest").orEmpty()
        views.setTextViewText(R.id.net_count, net?.optInt("online")?.toString() ?: "—")
        views.setTextViewText(R.id.net_time, if (net == null) "" else time(context, millis(net, "t")))
        if (newest.isNotEmpty() && !tight(height, 120)) {
            views.setTextViewText(R.id.net_new, d.label("newDevice", "New: {0}").replace("{0}", newest))
            views.setViewVisibility(R.id.net_new, View.VISIBLE)
        } else {
            views.setViewVisibility(R.id.net_new, View.GONE)
        }
        views.setViewVisibility(
            R.id.net_online,
            if (newest.isNotEmpty() && tight(height, 145)) View.GONE else View.VISIBLE,
        )
        views.setTextViewText(R.id.net_scan, if (d.scanning) d.label("scanning", "Scanning") + "…" else d.label("scan", "Scan"))
        // While a scan runs the button opens the list of devices instead.
        views.setOnClickPendingIntent(
            R.id.net_scan,
            if (d.scanning) openApp(context, "nova://lan", 6) else NovaTasks.pendingIntent(context, NovaTasks.SCAN, 3),
        )
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private fun tight(height: Int, below: Int): Boolean = height in 1 until below

    /** A time the app sent, in milliseconds; 0 if there is none. */
    private fun millis(json: JSONObject, key: String): Long {
        val value = json.optDouble(key)
        return if (value.isNaN()) 0L else value.toLong()
    }

    /** "14:32" today, "24 Dec, 14:32" before; as the phone shows times. */
    private fun time(context: Context, at: Long): String {
        if (at <= 0) return ""
        val flags = if (DateUtils.isToday(at)) {
            DateUtils.FORMAT_SHOW_TIME
        } else {
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_TIME
        }
        return DateUtils.formatDateTime(context, at, flags)
    }

    /** As the Mac widgets: whole numbers from 100 up, one decimal below. */
    private fun number(value: Double): String = when {
        value.isNaN() -> "—"
        value >= 100 -> String.format(Locale.ROOT, "%.0f", value)
        else -> String.format(Locale.ROOT, "%.1f", value)
    }

    /** As the app writes amounts (formatBytes in byte_format.dart): "1.24 GB". */
    private fun bytes(amount: Long): String {
        var value = amount.coerceAtLeast(0L).toDouble()
        var unit = 0
        while (value >= 1024 && unit < UNITS.size - 1) {
            value /= 1024
            unit++
        }
        val decimals = if (unit == 0 || value >= 100) 0 else if (value >= 10) 1 else 2
        return String.format(Locale.ROOT, "%.${decimals}f %s", value, UNITS[unit])
    }

    /** The grade's colour, as in the app (Palette.tier in NovaWidgets.swift). */
    private fun tierColor(key: String): Int = when (key) {
        "blazing" -> 0xFF4ADE80.toInt()
        "fast" -> DOWN
        "good" -> INFO
        "moderate" -> 0xFFFBBF24.toInt()
        else -> RED
    }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load(prefs: SharedPreferences): JSONObject? = try {
        prefs.getString(KEY, null)?.let { JSONObject(it) }
    } catch (e: Exception) {
        null
    }

    private fun labelFrom(labels: JSONObject?, key: String, english: String): String =
        labels?.optString(key)?.takeIf { it.isNotEmpty() } ?: english

    private fun ids(context: Context, kind: Kind): IntArray = try {
        AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, kind.provider))
    } catch (e: Exception) {
        IntArray(0)
    }
}

/** What every Nova widget does when Android asks: redraw them all. */
open class NovaWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        redraw(context)
    }

    // Resized: a short widget drops its extras (NovaWidgets.build).
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle?) {
        redraw(context)
    }

    override fun onEnabled(context: Context) {
        NovaJob.schedule(context)
    }

    private fun redraw(context: Context) {
        val pending = goAsync()
        NovaWidgets.refresh(context) { pending.finish() }
    }
}

class SpeedWidget : NovaWidgetProvider()

class DashWidget : NovaWidgetProvider()

class TrafficWidget : NovaWidgetProvider()

class AppsWidget : NovaWidgetProvider()

class NetworkWidget : NovaWidgetProvider()
