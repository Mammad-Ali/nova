package com.example.net_pulse

import android.content.Context
import android.content.Intent
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.MethodChannel

/**
 * The one Flutter engine — one Dart isolate, one copy of Nova's state —
 * that the app's window (MainActivity) and the work a widget starts in the
 * background (NovaTasks) share. Two engines would each keep a test history
 * of their own and write over each other's.
 *
 * The engine lives while the window is open or a task runs, and goes when
 * neither does, as it did when the window owned it. Main thread only.
 */
object NovaEngine {
    private var engine: FlutterEngine? = null
    private var windowOpen = false
    private var taskRunning = false

    // nova:// links for Dart (widget_links.dart). A link can come before
    // Dart listens, so it waits until Dart asks for it ("take") and goes
    // straight through ("open") after that — as on the Mac (NovaLinks).
    private var links: MethodChannel? = null
    private val pendingLinks = mutableListOf<String>()
    private var dartListening = false

    /** The engine, made on first use with Nova's channels and plugins. */
    fun get(context: Context): FlutterEngine {
        engine?.let { return it }
        val app = context.applicationContext
        // Plugins register themselves with a new engine.
        val created = FlutterEngine(app)
        NovaChannels.register(app, created.dartExecutor.binaryMessenger)
        links = MethodChannel(created.dartExecutor.binaryMessenger, "net_pulse/links").also {
            it.setMethodCallHandler { call, result ->
                if (call.method == "take") {
                    dartListening = true
                    result.success(pendingLinks.toList())
                    pendingLinks.clear()
                } else {
                    result.notImplemented()
                }
            }
        }
        created.addEngineLifecycleListener(object : FlutterEngine.EngineLifecycleListener {
            // A hot restart (debug builds) starts Dart over, and it asks again.
            override fun onPreEngineRestart() {
                dartListening = false
            }

            override fun onEngineWillDestroy() {
                if (engine === created) forget()
            }
        })
        engine = created
        return created
    }

    /** Starts Nova's Dart code without a window, for a task (NovaTasks). */
    fun runInBackground(context: Context) {
        val engine = get(context)
        if (engine.dartExecutor.isExecutingDart) return
        // Off screen: Flutter draws nothing and the animations stand still
        // until a window shows the app.
        engine.lifecycleChannel.appIsPaused()
        engine.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint.createDefault())
    }

    fun windowOpened() {
        windowOpen = true
    }

    fun windowClosed() {
        windowOpen = false
        destroyIfIdle()
    }

    fun taskStarted() {
        taskRunning = true
    }

    fun taskEnded() {
        taskRunning = false
        destroyIfIdle()
    }

    /** Hands [intent]'s nova:// link, if it has one, to Dart. */
    fun takeLink(intent: Intent) {
        val data = intent.data ?: return
        if (data.scheme != "nova") return
        // Handled once: the activity keeps its intent across rotations.
        intent.data = null
        open(data.toString())
    }

    fun open(link: String) {
        val channel = links
        if (dartListening && channel != null) channel.invokeMethod("open", link) else pendingLinks.add(link)
    }

    private fun destroyIfIdle() {
        if (windowOpen || taskRunning) return
        val current = engine ?: return
        forget()
        current.destroy()
    }

    private fun forget() {
        engine = null
        links = null
        dartListening = false
        pendingLinks.clear()
    }
}
