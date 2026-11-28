package com.kidslauncher.mdm.lock

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.TextView

/**
 * Design 144 rev 4's probe (debug only, never merged): a `showWhenLocked` screen in a task of its own, started with
 * `adb shell am start -n` over the locked glance. The floating entry (a dialog theme) stands in for an emergency alert;
 * the full entry for a full-screen cover. A tap closes it. Logged under `FrontProbe`.
 */
open class FloatingProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setContentView(TextView(this).apply { text = "probe cover"; textSize = 28f; setPadding(48, 48, 48, 48); setOnClickListener { finish() } })
        Log.i("FrontProbe", "M cover ${javaClass.simpleName} created")
    }

    override fun onResume() {
        super.onResume()
        Log.i("FrontProbe", "M cover ${javaClass.simpleName} resumed")
    }

    override fun onStop() {
        super.onStop()
        Log.i("FrontProbe", "M cover ${javaClass.simpleName} stopped")
    }
}

class FullProbeActivity : FloatingProbeActivity()
