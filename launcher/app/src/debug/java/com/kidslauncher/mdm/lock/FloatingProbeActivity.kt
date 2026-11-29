package com.kidslauncher.mdm.lock

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.widget.TextView

/**
 * Design 144's probe (debug only, never merged): `showWhenLocked` screens in tasks of their own, started with
 * `adb shell am start -n` over the locked glance. The floating entry (a dialog theme) stands in for an emergency alert;
 * the full entry for a full-screen cover. A tap closes it. Logged under `FrontProbe`.
 *
 * Rev 10's rows (E16, E20): `--es hop normal|tramp|finishfirst|self --ei hopDelay MS` hops once after the first
 * resume - `normal` starts [HopProbeActivity] (a cold process of its own) and stays, `tramp` starts it then finishes,
 * `finishfirst` finishes then starts it, `self` starts a new instance of its own class then finishes. `--ei life MS`
 * closes the screen after MS (passed on to the hop's screen as `hopLife`).
 */
open class FloatingProbeActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var hopped = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setContentView(TextView(this).apply { text = "probe cover"; textSize = 28f; setPadding(48, 48, 48, 48); setOnClickListener { finish() } })
        log("created")
        val life = intent.getIntExtra("life", 0)
        if (life > 0) handler.postDelayed({ log("life end, finish"); finish() }, life.toLong())
    }

    override fun onResume() {
        super.onResume()
        log("resumed")
        val hop = intent.getStringExtra("hop")
        if (hop != null && !hopped) {
            hopped = true
            handler.postDelayed({ hop(hop) }, intent.getIntExtra("hopDelay", 2000).toLong())
        }
    }

    private fun hop(mode: String) {
        val next = Intent(this, HopProbeActivity::class.java).putExtra("life", intent.getIntExtra("hopLife", 0))
        log("hop $mode")
        when (mode) {
            "normal" -> startActivity(next)
            "tramp" -> { startActivity(next); finish() }
            "finishfirst" -> { finish(); startActivity(next) }
            "self" -> {
                startActivity(Intent(this, javaClass).putExtra("life", intent.getIntExtra("hopLife", 0)))
                finish()
            }
        }
        log("hop $mode sent")
    }

    override fun onPause() {
        super.onPause()
        log("paused finishing=$isFinishing")
    }

    override fun onStop() {
        super.onStop()
        log("stopped finishing=$isFinishing")
    }

    protected fun log(what: String) {
        Log.i(
            "FrontProbe",
            "M cover ${javaClass.simpleName}@${Integer.toHexString(System.identityHashCode(this))} pid=${Process.myPid()} " +
                "$what el=${SystemClock.elapsedRealtime()} w=${System.currentTimeMillis()}",
        )
    }
}

class FullProbeActivity : FloatingProbeActivity()

/** The full cover with `resumeWhilePausing` (E20). */
class RwpProbeActivity : FloatingProbeActivity()

/** The hop's next screen, in a process of its own (`:probehop`), killed when it closes so the next hop starts cold. */
class HopProbeActivity : FloatingProbeActivity() {
    override fun onDestroy() {
        super.onDestroy()
        log("destroyed, killing the process")
        Handler(Looper.getMainLooper()).postDelayed({ Process.killProcess(Process.myPid()) }, 300L)
    }
}
