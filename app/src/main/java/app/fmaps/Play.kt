package app.fmaps

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.view.Choreographer
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator

/** How long things take, in milliseconds, and how they move. The same everywhere, so that the app feels like one piece. */
object Pace {
    const val OUT = 90L
    const val IN = 240L
    const val SHAPE = 300L
    const val DRAW = 650L
    const val GLIDE = 1300L

    /** Quick at first, and then a gentle end. */
    val SETTLE: TimeInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
    val EVEN: TimeInterpolator = LinearInterpolator()

    /** False if someone has turned animations off in Android's settings. Then everything changes at once. */
    val moving get() = ValueAnimator.areAnimatorsEnabled()
}

/** One thing that changes over time, from 0 to 1. Starting it again takes the place of what was running. */
class Play {
    private var running: ValueAnimator? = null
    val on get() = running != null

    fun start(millis: Long, delay: Long = 0, curve: TimeInterpolator = Pace.SETTLE, then: () -> Unit = {}, step: (Float) -> Unit) {
        stop()
        if (!Pace.moving) {
            step(1f)
            return then()
        }
        val new = ValueAnimator.ofFloat(0f, 1f)
        running = new
        new.duration = millis
        new.startDelay = delay
        new.interpolator = curve
        new.addUpdateListener { if (running === new) step(it.animatedValue as Float) }
        new.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (running !== new) return // stopped, or replaced
                running = null
                then()
            }
        })
        new.start()
    }

    /** Leaves everything as it is now. */
    fun stop() {
        val old = running
        running = null
        old?.cancel()
    }
}

/** Calls [step] once for each picture on the screen, with the seconds since the last one, until it returns false. */
class Frames(private val step: (Double) -> Boolean) {
    private var last = 0L
    private var on = false
    private val callback = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            if (!on) return
            val seconds = if (last == 0L) 0.016 else (now - last) / 1e9
            last = now
            on = step(seconds)
            if (on) Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun start() {
        if (on) return
        on = true
        last = 0
        Choreographer.getInstance().postFrameCallback(callback)
    }

    fun stop() {
        on = false
        Choreographer.getInstance().removeFrameCallback(callback)
    }
}
