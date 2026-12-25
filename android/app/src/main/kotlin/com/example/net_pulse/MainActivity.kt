package com.example.net_pulse

import android.content.Context
import android.content.Intent
import android.os.Bundle
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

/**
 * Nova's window. The engine behind it, its channels included, is shared
 * with what the widgets run in the background (NovaEngine).
 */
class MainActivity : FlutterActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        NovaEngine.windowOpened()
        super.onCreate(savedInstanceState)
        // The widgets refresh on their own, whether or not Nova runs.
        NovaJob.schedule(this)
    }

    // The window shows the engine a widget's test may already be running
    // on, and leaves it to finish when it closes.
    override fun provideFlutterEngine(context: Context): FlutterEngine = NovaEngine.get(context)

    override fun shouldDestroyEngineWithHost(): Boolean = false

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        intent?.let { NovaEngine.takeLink(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        NovaEngine.takeLink(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        // A rotation brings the window straight back.
        if (!isChangingConfigurations) NovaEngine.windowClosed()
    }
}
