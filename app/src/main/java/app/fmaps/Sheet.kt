package app.fmaps

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ScrollView
import app.fmaps.core.Spring
import app.fmaps.core.restingPlace
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The panel. It slides over the map and comes to rest at one of three heights. A finger moves it from everywhere,
 * and when it is all the way up, the same movement goes on through its list.
 */
@SuppressLint("ViewConstructor") // never made from XML
class Sheet(context: Context, private val ui: Ui) : FrameLayout(context) {
    enum class At(val label: Int) { LOW(R.string.panel_low), HALF(R.string.panel_half), FULL(R.string.panel_full) }

    /** Where it is, or where it is going to come to rest. */
    var at = At.LOW
        private set
    private var heights = listOf(0, 0, 0)

    /** Called with the height that can be seen, and whether it has come to rest. */
    var onMove: (shown: Int, resting: Boolean) -> Unit = { _, _ -> }

    private val spring = Spring()
    private val frames = Frames { seconds ->
        spring.step(seconds)
        place()
        !spring.resting
    }
    private val handle = Handle()
    private val views = FrameLayout(context)
    private var content: ScrollView? = null
    private val readers = context.getSystemService(AccessibilityManager::class.java)

    init {
        elevation = ui.dp(8).toFloat()
        background = GradientDrawable().apply {
            setColor(ui.surface)
            cornerRadius = ui.dp(26).toFloat() // the lower corners are always below the screen
        }
        addView(handle, LayoutParams(LayoutParams.MATCH_PARENT, ui.dp(HANDLE)))
        addView(views, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply { topMargin = ui.dp(HANDLE) })
    }

    // ------------------------------------------------------------ heights

    fun heightOf(at: At) = heights[at.ordinal]

    /** Sets the three heights. The panel goes along if the one that it is at has changed. */
    fun heights(low: Int, half: Int, full: Int) {
        val new = listOf(low, half, full)
        if (new == heights) return
        heights = new
        if (!dragging) settle(at)
    }

    fun settle(to: At, speed: Double = 0.0) {
        at = to
        handle.stateDescription = context.getString(to.label)
        fitList()
        spring.target = heightOf(to).toDouble()
        if (!Pace.moving || height == 0) {
            frames.stop()
            spring.rest()
            place()
        } else {
            spring.speed = if (speed == 0.0) spring.speed else speed
            frames.start()
        }
    }

    /**
     * The list is as high as the panel can be, so that nothing has to be laid out while it moves. Screen readers go
     * from row to row instead of dragging, so for them it is as high as what can be seen.
     */
    private fun fitList() {
        val want = (if (readers.isTouchExplorationEnabled) heightOf(at) else heightOf(At.FULL)) - ui.dp(HANDLE)
        if (views.layoutParams.height == want || want <= 0) return
        views.layoutParams.height = want
        post { views.requestLayout() } // not in the middle of another layout
    }

    private fun place() {
        translationY = (height - spring.at).toFloat()
        onMove(spring.at.roundToInt(), spring.resting && !dragging)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (changed) place()
    }

    // ------------------------------------------------------------ what is in it

    /** Shows another list. It comes from the right if [way] is 1, from the left if it is -1, and in place if it is 0. */
    fun show(new: ScrollView, way: Int) {
        val old = content
        if (old === new) return
        content = new
        // Whoever taps quickly may still see the list before the old one leave.
        for (i in views.childCount - 1 downTo 0) views.getChildAt(i).let { if (it !== old) drop(it) }
        views.addView(new, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        if (old == null || !Pace.moving) {
            old?.let(::drop)
            return
        }
        old.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        old.animate().alpha(0f).translationX(old.translationX - ui.dp(24) * way).setDuration(Pace.OUT).setStartDelay(0)
            .setInterpolator(Pace.EVEN).withLayer().withEndAction { if (content !== old) drop(old) }.start()
        new.alpha = 0f
        new.translationX = (ui.dp(36) * way).toFloat()
        new.animate().alpha(1f).translationX(0f).setDuration(Pace.IN).setStartDelay(60).setInterpolator(Pace.SETTLE).withLayer().start()
    }

    /** Takes a list away and makes it ready to come back. */
    private fun drop(view: View) {
        view.animate().cancel()
        views.removeView(view)
        view.alpha = 1f
        view.translationX = 0f
        view.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }

    /** Follows the gesture for "back", from 0 to 1. */
    fun peel(part: Float) {
        val view = content ?: return
        view.animate().cancel()
        view.translationX = ui.dp(48) * part
        view.alpha = 1 - 0.5f * part
    }

    fun unpeel() {
        content?.animate()?.alpha(1f)?.translationX(0f)?.setDuration(Pace.IN)?.setStartDelay(0)?.setInterpolator(Pace.SETTLE)?.start()
    }

    // ------------------------------------------------------------ fingers

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val fastest = ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat()
    private var tracker: VelocityTracker? = null
    private var dragging = false
    private var onHandle = false
    private var finger = 0
    private var start = 0f
    private var last = 0f
    private var carry = 0f

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        follow(e)
        return dragging
    }

    @SuppressLint("ClickableViewAccessibility") // it is dragged, not clicked
    override fun onTouchEvent(e: MotionEvent): Boolean {
        follow(e)
        return true
    }

    /** The list asks for this when it starts to scroll. But the panel moves it, so it never does. */
    override fun requestDisallowInterceptTouchEvent(disallow: Boolean) = Unit

    /** The panel moves under the finger, so only places on the screen tell how far the finger went. */
    private fun follow(e: MotionEvent) {
        val moved = MotionEvent.obtain(e).apply { offsetLocation(e.rawX - e.x, e.rawY - e.y) }
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            tracker?.recycle()
            tracker = VelocityTracker.obtain()
            finger = e.getPointerId(0)
            start = e.rawY
            last = start
            carry = 0f
            dragging = false
            onHandle = e.y < handle.bottom
        }
        tracker?.addMovement(moved)
        moved.recycle()
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val i = e.findPointerIndex(finger)
                if (i < 0) return
                val y = e.getRawY(i)
                if (!dragging && abs(y - start) > slop) {
                    dragging = true
                    frames.stop()
                    last = if (y > start) start + slop else start - slop
                }
                if (dragging) drag(y - last)
                last = y
            }
            MotionEvent.ACTION_POINTER_UP -> if (e.getPointerId(e.actionIndex) == finger) {
                val other = if (e.actionIndex == 0) 1 else 0
                finger = e.getPointerId(other)
                last = e.getRawY(other)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val t = tracker
                tracker = null
                if (dragging) {
                    dragging = false
                    t?.computeCurrentVelocity(1000, fastest)
                    release(if (e.actionMasked == MotionEvent.ACTION_UP) -(t?.getYVelocity(finger) ?: 0f).toDouble() else 0.0)
                }
                t?.recycle()
            }
        }
    }

    /** Moves the panel, and the list where the panel cannot go on. [down] is negative on the way up. */
    private fun drag(down: Float) {
        val list = content
        val full = heightOf(At.FULL).toDouble()
        val low = heightOf(At.LOW).toDouble()
        var rest = down.toDouble()
        if (list != null && !onHandle) {
            val forList = if (rest > 0) min(rest, list.scrollY.toDouble()) else -max(0.0, -rest - max(0.0, full - spring.at))
            rest -= forList
            carry -= forList.toFloat()
            val whole = carry.toInt()
            carry -= whole
            if (whole != 0) list.scrollBy(0, whole)
        }
        if (rest == 0.0) return
        var to = spring.at - rest
        if (to > full && rest < 0) to = max(spring.at, full) + (to - max(spring.at, full)) * 0.2
        if (to < low && rest > 0) to = min(spring.at, low) - (min(spring.at, low) - to) * 0.35
        spring.at = to
        spring.speed = 0.0
        place()
    }

    /** The finger has let go with a [speed], which is positive on the way up. */
    private fun release(speed: Double) {
        val list = content
        if (list != null && !onHandle && spring.at >= heightOf(At.FULL) - 1 && (list.scrollY > 0 || speed > 0)) {
            list.fling(speed.toInt())
            return settle(At.FULL)
        }
        settle(At.entries[restingPlace(heights, spring.at, speed, ui.dp(350).toDouble())], speed)
    }

    // ------------------------------------------------------------ the handle

    private inner class Handle : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ui.muted; alpha = 140 }

        init {
            contentDescription = context.getString(R.string.panel)
            isFocusable = true
            setOnClickListener { settle(if (at == At.FULL) At.HALF else At.entries[at.ordinal + 1]) }
            accessibilityDelegate = object : AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    if (at != At.FULL) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_EXPAND)
                    if (at != At.LOW) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_COLLAPSE)
                }

                override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                    when (action) {
                        AccessibilityNodeInfo.ACTION_EXPAND -> settle(At.entries[min(at.ordinal + 1, 2)])
                        AccessibilityNodeInfo.ACTION_COLLAPSE -> settle(At.entries[max(at.ordinal - 1, 0)])
                        else -> return super.performAccessibilityAction(host, action, args)
                    }
                    return true
                }
            }
        }

        override fun onDraw(canvas: Canvas) {
            val x = width / 2f
            val y = height / 2f
            canvas.drawRoundRect(x - ui.dp(18), y - ui.dp(2), x + ui.dp(18), y + ui.dp(2), ui.dp(2).toFloat(), ui.dp(2).toFloat(), paint)
        }
    }

    companion object {
        /** How high the handle is. */
        const val HANDLE = 22
    }
}
