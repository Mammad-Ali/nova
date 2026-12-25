package com.example.net_pulse

import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.TrafficStats
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * How much data the phone moved this hour, today and this month — for the
 * app's Monitor tab and the widgets alike, so the two always agree, and
 * counted whether Nova runs or not.
 *
 * With Usage access, Android's own accounting answers (NetworkStatsManager):
 * every byte, also from before Nova was installed. Without it Nova keeps a
 * book of its own from the system-wide counters, adding what they moved
 * whenever the app or the quarter-hourly widget refresh (NovaJob) looks.
 * The keys and "this hour" match usage_stats_provider.dart.
 */
object TrafficBook {
    class Usage(
        val dayKey: String,
        val today: Long,
        val hourKey: String,
        val hour: Long,
        /** This month's days, today included: "yyyy-MM-dd" → bytes. */
        val days: Map<String, Long>,
        /** Counted by Android rather than by Nova's book. */
        val system: Boolean,
    ) {
        val month: Long get() = days.values.sum()

        fun toMap(): Map<String, Any> = mapOf(
            "dayKey" to dayKey,
            "today" to today,
            "hourKey" to hourKey,
            "hour" to hour,
            "days" to days,
            "system" to system,
        )
    }

    private const val PREFS = "nova_traffic"
    private const val DAYS_KEPT = 62
    private const val HOURS_KEPT = 48
    private val lock = Any()

    /** Past days of this month from Android's accounting: they no longer change. */
    private val pastDays = HashMap<String, Long>()

    fun usage(context: Context): Usage = synchronized(lock) {
        sample(context)
        (if (AppTraffic.hasAccess(context)) fromSystem(context) else null) ?: fromBook(context)
    }

    /** Adds to the book what the counters moved since the last look. */
    fun sample(context: Context) {
        synchronized(lock) {
            val rx = TrafficStats.getTotalRxBytes()
            val tx = TrafficStats.getTotalTxBytes()
            if (rx < 0 || tx < 0) return // not supported on this phone
            val total = rx + tx
            val prefs = prefs(context)
            val boots = bootCount(context)
            val uptime = SystemClock.elapsedRealtime()
            val lastTotal = prefs.getLong("total", -1L)
            val rebooted = (boots >= 0 && boots != prefs.getInt("boots", boots)) ||
                uptime < prefs.getLong("uptime", 0L)
            val delta = when {
                lastTotal < 0 -> 0L // the first look: where counting starts
                rebooted -> total // the counters started over at boot
                total < lastTotal -> total // … or were reset
                else -> total - lastTotal
            }
            val editor = prefs.edit()
                .putLong("total", total)
                .putInt("boots", boots)
                .putLong("uptime", uptime)
            if (delta > 0) {
                val now = Calendar.getInstance()
                editor.putString("days", add(prefs.getString("days", null), dayKey(now), delta, DAYS_KEPT))
                editor.putString("hours", add(prefs.getString("hours", null), hourKey(now), delta, HOURS_KEPT))
            }
            editor.apply()
        }
    }

    /**
     * Starts the book with what the app counted itself before the book
     * existed. The book begins where that counting stopped, so the two add
     * up. Only ever once.
     */
    fun seed(context: Context, days: Map<String, Long>, hourKey: String?, hour: Long) {
        synchronized(lock) {
            val prefs = prefs(context)
            if (prefs.getBoolean("seeded", false)) return
            val book = read(prefs.getString("days", null))
            for ((key, bytes) in days) if (bytes > 0) book[key] = (book[key] ?: 0L) + bytes
            val hours = read(prefs.getString("hours", null))
            if (hourKey != null && hour > 0) hours[hourKey] = (hours[hourKey] ?: 0L) + hour
            prefs.edit()
                .putString("days", write(book, DAYS_KEPT))
                .putString("hours", write(hours, HOURS_KEPT))
                .putBoolean("seeded", true)
                .apply()
        }
    }

    private fun fromBook(context: Context): Usage {
        val prefs = prefs(context)
        val now = Calendar.getInstance()
        val day = dayKey(now)
        val hour = hourKey(now)
        val month = day.substring(0, 7)
        val days = read(prefs.getString("days", null)).filterKeys { it.startsWith(month) }
        val hours = read(prefs.getString("hours", null))
        return Usage(day, days[day] ?: 0L, hour, hours[hour] ?: 0L, days, false)
    }

    private fun fromSystem(context: Context): Usage? {
        val stats = context.getSystemService(NetworkStatsManager::class.java) ?: return null
        val cal = Calendar.getInstance()
        // A minute ahead, so the stretch Android is still filling counts in full.
        val end = cal.timeInMillis + 60_000L
        val day = dayKey(cal)
        val hour = hourKey(cal)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val hourStart = cal.timeInMillis
        cal.set(Calendar.HOUR_OF_DAY, 0)
        val dayStart = cal.timeInMillis

        val today = deviceBytes(stats, dayStart, end) ?: return null
        val thisHour = deviceBytes(stats, hourStart, end) ?: 0L

        val month = day.substring(0, 7)
        pastDays.keys.retainAll { it.startsWith(month) }
        val days = HashMap<String, Long>()
        cal.set(Calendar.DAY_OF_MONTH, 1)
        while (cal.timeInMillis < dayStart) {
            val key = dayKey(cal)
            val from = cal.timeInMillis
            cal.add(Calendar.DAY_OF_MONTH, 1)
            val to = cal.timeInMillis
            val bytes = pastDays[key] ?: deviceBytes(stats, from, to)?.also {
                // Android files the last minutes of a day a little late.
                if (to < end - 3_600_000L) pastDays[key] = it
            }
            if (bytes != null) days[key] = bytes
        }
        days[day] = today
        return Usage(day, today, hour, thisHour, days, true)
    }

    /** Wi-Fi and mobile data together, from [from] to [to]; null if Android won't say. */
    @Suppress("DEPRECATION")
    private fun deviceBytes(stats: NetworkStatsManager, from: Long, to: Long): Long? {
        var sum = 0L
        var answered = false
        for (type in intArrayOf(ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_MOBILE)) {
            try {
                val bucket = stats.querySummaryForDevice(type, null, from, to)
                sum += bucket.rxBytes + bucket.txBytes
                answered = true
            } catch (e: Exception) {
                // Mobile data before Android 10 wants the SIM's ID, which needs
                // a phone permission Nova doesn't ask for: Wi-Fi only then.
            }
        }
        return if (answered) sum else null
    }

    private fun bootCount(context: Context): Int = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    } catch (e: Exception) {
        -1
    }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun add(json: String?, key: String, delta: Long, keep: Int): String {
        val map = read(json)
        map[key] = (map[key] ?: 0L) + delta
        return write(map, keep)
    }

    private fun read(json: String?): MutableMap<String, Long> {
        val map = HashMap<String, Long>()
        if (json == null) return map
        try {
            val obj = JSONObject(json)
            for (key in obj.keys()) map[key] = obj.optLong(key)
        } catch (e: Exception) {
            // A damaged book starts over.
        }
        return map
    }

    /** Keys sort by date, so the newest [keep] stay. */
    private fun write(map: Map<String, Long>, keep: Int): String {
        val obj = JSONObject()
        for (key in map.keys.sorted().takeLast(keep)) obj.put(key, map.getValue(key))
        return obj.toString()
    }

    private fun dayKey(c: Calendar): String = String.format(
        Locale.ROOT, "%04d-%02d-%02d",
        c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH),
    )

    private fun hourKey(c: Calendar): String =
        dayKey(c) + String.format(Locale.ROOT, "-%02d", c.get(Calendar.HOUR_OF_DAY))
}
