package com.example.net_pulse

import android.content.Context
import android.net.ConnectivityManager
import android.net.TrafficStats
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors

/**
 * The channels Nova's Dart code reaches Android through. They belong to
 * the engine, not the window, so they also work while a widget's test runs
 * in the background (NovaEngine).
 */
object NovaChannels {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    fun register(context: Context, messenger: BinaryMessenger) {
        // What the home-screen widgets show (widget_bridge.dart), and the end
        // of the work a widget's button started (widget_links.dart).
        MethodChannel(messenger, "net_pulse/widgets").setMethodCallHandler { call, result ->
            when (call.method) {
                "update" -> {
                    val json = call.arguments as? String
                    if (json == null) {
                        result.error("arguments", "The snapshot comes as JSON text.", null)
                    } else {
                        NovaWidgets.save(context, json)
                        result.success(true)
                    }
                }
                "finished" -> {
                    NovaTasks.finished(call.arguments as? String)
                    result.success(true)
                }
                // Whether a widget of a kind ("network", …) is on the home screen.
                "has" -> result.success(NovaWidgets.has(context, call.arguments as? String))
                else -> result.notImplemented()
            }
        }

        MethodChannel(messenger, "net_pulse/traffic").setMethodCallHandler { call, result ->
            when (call.method) {
                // System-wide counters since the device booted. TrafficStats
                // needs no dedicated permission to read.
                "getCounters" -> result.success(
                    listOf(TrafficStats.getTotalRxBytes(), TrafficStats.getTotalTxBytes())
                )
                // This hour's, today's and this month's totals, which the
                // widgets show as well (TrafficBook).
                "usage" -> background(result) { TrafficBook.usage(context).toMap() }
                // What the app counted itself before TrafficBook existed.
                "seed" -> {
                    val days = HashMap<String, Long>()
                    call.argument<Map<*, *>>("days")?.forEach { (key, value) ->
                        if (key is String && value is Number) days[key] = value.toLong()
                    }
                    val hourKey = call.argument<String>("hourKey")
                    val hour = call.argument<Number>("hour")?.toLong() ?: 0L
                    background(result) {
                        TrafficBook.seed(context, days, hourKey, hour)
                        true
                    }
                }
                else -> result.notImplemented()
            }
        }

        // The automatic test skips metered connections: mobile data, hotspots.
        MethodChannel(messenger, "net_pulse/network").setMethodCallHandler { call, result ->
            val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            when (call.method) {
                "isMetered" -> result.success(connectivity?.isActiveNetworkMetered ?: false)
                // The DNS test compares the network's own DNS servers with
                // public ones.
                "dnsServers" -> {
                    val servers = connectivity?.getLinkProperties(connectivity.activeNetwork)
                        ?.dnsServers?.mapNotNull { it.hostAddress } ?: emptyList()
                    result.success(servers)
                }
                else -> result.notImplemented()
            }
        }

        // Which apps used the network (Monitor tab).
        AppTraffic(context).register(messenger)

        MethodChannel(messenger, "net_pulse/wifi").setMethodCallHandler { call, result ->
            if (call.method == "getInfo") {
                result.success(wifiInfo(context))
            } else {
                result.notImplemented()
            }
        }
    }

    /** Runs [work] off the main thread and answers with what it returns. */
    private fun background(result: MethodChannel.Result, work: () -> Any?) {
        worker.execute {
            val value = try {
                work()
            } catch (e: Exception) {
                null
            }
            main.post { result.success(value) }
        }
    }

    /**
     * Details about the current Wi-Fi link. Signal strength and link rate need
     * no permission; Android only reveals the SSID when location access has
     * been granted, otherwise returning a placeholder that we discard.
     */
    private fun wifiInfo(context: Context): Map<String, Any>? {
        val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        if (!wifi.isWifiEnabled) return null

        @Suppress("DEPRECATION")
        val info = wifi.connectionInfo ?: return null
        if (info.networkId == -1 && info.bssid == null) return null // not connected

        val map = mutableMapOf<String, Any>()
        @Suppress("DEPRECATION")
        val ssid = info.ssid?.trim('"')
        if (!ssid.isNullOrEmpty() && ssid != "<unknown ssid>" && ssid != "0x") {
            map["ssid"] = ssid
        }
        @Suppress("DEPRECATION")
        map["rssi"] = info.rssi
        @Suppress("DEPRECATION")
        map["txRate"] = info.linkSpeed // Mbps
        return map
    }
}
