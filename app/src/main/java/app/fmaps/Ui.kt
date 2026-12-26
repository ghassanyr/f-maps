package app.fmaps

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import app.fmaps.core.Line
import app.fmaps.core.Mode
import app.fmaps.core.Search
import app.fmaps.core.Spot
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** The building blocks of every screen, so that they share one look. */
class Ui(private val activity: Activity) {
    val surface = activity.getColor(R.color.surface)
    val raised = activity.getColor(R.color.raised)
    val ink = activity.getColor(R.color.ink)
    val muted = activity.getColor(R.color.muted)
    val accent = activity.getColor(R.color.accent)
    private val onAccent = activity.getColor(R.color.on_accent)
    val live = activity.getColor(R.color.live)
    val onLive = activity.getColor(R.color.on_live)
    val pin = activity.getColor(R.color.pin)
    val walkLine = activity.getColor(R.color.walk_line)
    val walkLineDark = activity.getColor(R.color.walk_line_dark)
    private val onMode = activity.getColor(R.color.on_mode)
    private val notice = activity.getColor(R.color.notice)
    private val ripple = attribute(android.R.attr.selectableItemBackground)
    private val roundRipple = attribute(android.R.attr.selectableItemBackgroundBorderless)
    private val density = activity.resources.displayMetrics.density

    private fun attribute(id: Int) = TypedValue().also { activity.theme.resolveAttribute(id, it, true) }.resourceId

    fun dp(v: Int) = (v * density + 0.5f).toInt()

    // ------------------------------------------------------------ colours and icons

    fun color(mode: Mode) = activity.getColor(
        when (mode) {
            Mode.BUS -> R.color.bus
            Mode.METRO -> R.color.metro
            Mode.RAIL -> R.color.rail
            Mode.FERRY -> R.color.ferry
        },
    )

    /** Metro lines have their own colour; everything else has the colour of its kind. */
    fun color(line: Line) = METRO_COLORS[line.name]?.takeIf { line.mode == Mode.METRO } ?: color(line.mode)

    /** The colours of rides that follow each other. One that looks like the ride before it gets a much darker shade. */
    fun colors(lines: List<Line>): List<Int> {
        val out = ArrayList<Int>()
        for (line in lines) {
            val own = color(line)
            out += if (out.lastOrNull() == own) shade(own) else own
        }
        return out
    }

    private fun shade(c: Int): Int {
        fun part(v: Int) = (v * 0.52f).toInt()
        return Color.rgb(part(Color.red(c)), part(Color.green(c)), part(Color.blue(c)))
    }

    /** What can be read on a sign of this colour. */
    private fun inkOn(fill: Int) = if (Color.luminance(fill) > 0.3f) Color.BLACK else onMode

    fun icon(resource: Int, tint: Int): Drawable = activity.getDrawable(resource)!!.mutate().apply { setTint(tint) }

    private fun iconOf(mode: Mode) = when (mode) {
        Mode.BUS -> R.drawable.bus
        Mode.FERRY -> R.drawable.ferry
        else -> R.drawable.train
    }

    /** The kind of a stop or a vehicle as a small picture, for the map. */
    fun markerIcon(mode: Mode, tint: Int) = icon(iconOf(mode), tint)

    private fun TextView.startIcon(resource: Int, tint: Int, size: Int, gap: Int = size / 4) {
        setCompoundDrawablesRelative(icon(resource, tint).apply { setBounds(0, 0, dp(size), dp(size)) }, null, null, null)
        compoundDrawablePadding = dp(gap)
    }

    private fun box(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    // ------------------------------------------------------------ texts and where they go

    fun text(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(activity).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(color)
        if (bold) typeface = MEDIUM
    }

    /** Facts in one line. If it breaks, the dot stays at its end. */
    fun join(facts: List<String>) = facts.joinToString("\u00A0· ")

    private fun TextView.oneLine() = apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    /** What the panel shows, from its left edge to its right one. */
    fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

    fun row() = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }

    fun scroll(content: View) = ScrollView(activity).apply {
        isVerticalScrollBarEnabled = false
        addView(content)
    }

    /** Full width without the margins at the sides, with some room above. */
    fun inset(top: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(dp(SIDE), dp(top), dp(SIDE), 0) }

    /** Full width, with some room above. */
    fun spaced(top: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }

    fun after(left: Int) = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(left) }

    private fun rest() = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)

    private fun <T : View> T.tappable(action: () -> Unit) = apply {
        isClickable = true
        isFocusable = true
        foreground = activity.getDrawable(ripple)
        setOnClickListener { action() }
    }

    fun heading(value: String) = text(value, 18f, ink, bold = true).apply { isAccessibilityHeading = true }

    /** A heading with a word at its right that does something. */
    fun heading(value: String, word: TextView) = row().apply {
        minimumHeight = dp(44)
        setPadding(dp(SIDE), 0, 0, 0)
        addView(heading(value), rest())
        addView(word)
    }

    /** A word to tap. */
    fun word(label: String, action: () -> Unit) = text(label, 15f, accent, bold = true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(SIDE), 0, dp(SIDE), 0)
        tappable(action)
    }

    fun divider() = View(activity).apply {
        setBackgroundColor(activity.getColor(R.color.line))
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(1))
    }

    /** An icon to tap. */
    fun iconButton(resource: Int, description: String, tint: Int = ink, action: () -> Unit) = ImageView(activity).apply {
        setImageDrawable(icon(resource, tint))
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = description
        minimumWidth = dp(48)
        minimumHeight = dp(48)
        isClickable = true
        isFocusable = true
        setBackgroundResource(roundRipple)
        setOnClickListener { action() }
    }

    /** The round button over the map. */
    fun mapButton(resource: Int, description: String, action: () -> Unit) = iconButton(resource, description, accent, action).apply {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(surface) }
        foreground = activity.getDrawable(roundRipple)
        elevation = dp(4).toFloat()
    }

    /** A few words on the map. [note] fills it. */
    fun mapNote() = text("", 13f, ink).apply {
        setPadding(dp(14), dp(8), dp(14), dp(8))
        minHeight = dp(40)
        gravity = Gravity.CENTER_VERTICAL
        background = box(surface, 20)
        elevation = dp(4).toFloat()
        alpha = 0f
        visibility = View.INVISIBLE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    /** Fades a note on the map in and out. A tap on it does [action], if there is one. */
    fun note(view: TextView, value: String, action: (() -> Unit)?) {
        if (value != "" && view.text.toString() != value) view.text = value
        if (action == null) view.setOnClickListener(null) else view.setOnClickListener { action() }
        view.isClickable = action != null
        val goal = if (value == "") 0f else 1f
        if (view.tag == goal) return
        view.tag = goal
        view.animate().cancel()
        if (goal > 0) view.visibility = View.VISIBLE
        // It waits a moment, because most places are certain before anyone can read this.
        val wait = if (goal > 0 && view.alpha == 0f) 500L else 0L
        view.animate().alpha(goal).setStartDelay(wait).setDuration(200).withEndAction { if (goal == 0f) view.visibility = View.INVISIBLE }.start()
    }

    /** A round button with text. The [main] one of a screen has the strong colour. */
    fun pill(label: String, icon: Int = 0, main: Boolean = false, description: String? = null, action: () -> Unit) = text(label, 15f, accent, bold = true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(44)
        setPadding(dp(if (icon == 0) 16 else 13), dp(4), dp(16), dp(4))
        contentDescription = description
        tappable(action)
        clipToOutline = true
        paint(this, icon, main)
    }

    fun paint(pill: TextView, icon: Int, main: Boolean) {
        pill.background = box(if (main) accent else raised, 22)
        pill.setTextColor(if (main) onAccent else accent)
        if (icon != 0) pill.startIcon(icon, if (main) onAccent else accent, 18, gap = 6)
    }

    /** Things in a row that go on in the next one when there is no room left. */
    fun flow(gap: Int = 6) = object : ViewGroup(activity) {
        private fun arrange(room: Int, place: (View, Int, Int) -> Unit): Int {
            var x = 0
            var y = 0
            var line = 0
            for (i in 0 until childCount) {
                val c = getChildAt(i)
                if (c.visibility == GONE) continue
                if (x > 0 && x + c.measuredWidth > room) {
                    x = 0
                    y += line + dp(gap)
                    line = 0
                }
                place(c, x, y)
                x += c.measuredWidth + dp(gap)
                line = max(line, c.measuredHeight)
            }
            return y + line
        }

        override fun onMeasure(w: Int, h: Int) {
            measureChildren(MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(w), MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            setMeasuredDimension(MeasureSpec.getSize(w), arrange(MeasureSpec.getSize(w)) { _, _, _ -> })
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            arrange(r - l) { c, x, y -> c.layout(x, y, x + c.measuredWidth, y + c.measuredHeight) }
        }
    }

    // ------------------------------------------------------------ signs of lines

    /** The sign of a line: its number in its own colour, with a picture of what drives there. Metro lines are known by their colour. */
    fun chip(line: Line, fill: Int = color(line)) = text(line.name, 14f, inkOn(fill), bold = true).oneLine().apply {
        gravity = Gravity.CENTER
        if (line.mode == Mode.METRO) setPadding(dp(8), dp(3), dp(8), dp(3)) else {
            setPadding(dp(6), dp(3), dp(8), dp(3))
            startIcon(iconOf(line.mode), inkOn(fill), 15)
        }
        background = box(fill, 6)
        contentDescription = "${line.mode.label} ${line.name}"
    }

    /** The sign of a line and where it goes. A tap opens its timetable, which the clock at the end tells. */
    fun lineButton(line: Line, fill: Int, towards: String, action: () -> Unit) = row().apply {
        minimumHeight = dp(44)
        addView(chip(line, fill))
        addView(text(towards, 13f, muted).apply { maxLines = 2 }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = dp(8) })
        addView(ImageView(activity).apply { setImageDrawable(icon(R.drawable.clock, accent)) }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { leftMargin = dp(8) })
        contentDescription = activity.getString(R.string.timetable_of, "${line.mode.label} ${line.name}") + ", " + towards
        tappable(action)
    }

    /** Stands between two rides that follow each other. */
    fun then() = ImageView(activity).apply {
        setImageDrawable(icon(R.drawable.chevron, muted))
        layoutParams = ViewGroup.LayoutParams(dp(14), dp(24))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** One part of the bar of a journey. Someone walks if it has no [color]. [others] are lines that do as well. */
    class Part(val minutes: Int, val name: String, val color: Int?, val others: List<String> = emptyList())

    /**
     * A journey from left to right. Only rides are blocks, so that a walk between two of them looks like the way to
     * another place, and an arrow leads from each part to the next. A longer ride has a longer block, but each is at
     * least as long as its name, and none fills the whole width. If there is no room for everything, walks go
     * without their minutes, and then rides without the other lines that could be taken. If that is not enough,
     * everything moves closer together.
     */
    inner class Ribbon(private val parts: List<Part>) : View(activity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = MEDIUM
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics)
        }
        private val letters = paint.textSize
        private val walk = icon(R.drawable.walk, muted)
        private val arrow = icon(R.drawable.chevron, muted)
        private val starts = FloatArray(parts.size)
        private val ends = FloatArray(parts.size)
        private var slim = false
        private var alone = false
        private val rect = RectF()
        private var gap = 0f
        private var edge = 0
        private val iconSize = dp(15)

        /** The part that stands out, or -1. */
        var chosen = -1
            set(v) {
                val old = field
                field = v
                if (v < 0 && old < 0) return
                val from = dimmed
                if (v >= 0) shown = v
                dimming.start(200) { dimmed = from + ((if (v < 0) 0f else 1f) - from) * it; invalidate() }
            }
        private var shown = -1
        private var dimmed = 0f
        private val dimming = Play()

        init {
            contentDescription = parts.joinToString(", ") { p ->
                val time = activity.getString(R.string.minutes, p.minutes)
                val names = p.others.fold(p.name) { a, b -> activity.getString(R.string.or_lines, a, b) }
                if (p.color == null) activity.getString(R.string.walking, time) else "$names $time"
            }
        }

        /** The names on a block. If there are many lines, the last one says how many more. */
        private fun names(p: Part) = when {
            alone || p.others.isEmpty() -> listOf(p.name)
            p.others.size <= OTHERS -> listOf(p.name) + p.others
            else -> listOf(p.name) + p.others.take(OTHERS - 1) + "+${p.others.size - OTHERS + 1}"
        }

        private fun long(names: List<String>) = names.sumOf { paint.measureText(it).toDouble() }.toFloat() + (names.size - 1) * paint.measureText(SLASH)

        private fun wanted(p: Part) = when {
            p.color != null -> long(names(p)) + 2 * edge
            slim -> iconSize.toFloat()
            else -> paint.measureText(p.name) + iconSize + dp(2)
        }

        override fun onMeasure(w: Int, h: Int) {
            val line = paint.fontMetrics.run { descent - ascent }
            setMeasuredDimension(MeasureSpec.getSize(w), max(dp(28), ceil(line + dp(8)).toInt()))
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            fun room() = w - gap * (parts.size - 1)
            fun sum() = parts.sumOf { wanted(it).toDouble() }.toFloat()
            slim = false
            alone = false
            gap = dp(15).toFloat()
            edge = dp(8)
            paint.textSize = letters
            if (sum() > room()) slim = true
            if (sum() > room()) alone = true
            if (sum() > room()) { // four vehicles or very large letters
                gap = dp(12).toFloat()
                edge = dp(4)
                paint.textSize = letters * (room() / sum()).coerceIn(0.75f, 1f)
            }
            val room = room()
            val sum = sum()
            val ridden = max(1, parts.sumOf { if (it.color == null) 0 else it.minutes })
            var x = 0f
            parts.forEachIndexed { i, p ->
                starts[i] = x
                x += if (sum > room) wanted(p) * room / sum else max(wanted(p), if (p.color == null) 0f else min(dp(WIDEST).toFloat(), wanted(p) + (room - sum) * p.minutes / ridden))
                ends[i] = x
                x += gap
            }
        }

        /** Which part is at a place from the left. */
        fun partAt(x: Float) = ends.indexOfFirst { x <= it + gap / 2 }.let { if (it < 0) parts.size - 1 else it }

        override fun onDraw(canvas: Canvas) {
            val base = height / 2f - paint.fontMetrics.run { ascent + descent } / 2
            parts.forEachIndexed { i, p ->
                rect.set(starts[i], 0f, ends[i], height.toFloat())
                if (i > 0) {
                    val half = dp(8)
                    val x = (rect.left - gap / 2).toInt()
                    arrow.setBounds(x - half, height / 2 - half, x + half, height / 2 + half)
                    arrow.draw(canvas)
                }
                val alpha = (255 * (if (i == shown) 1f else 1 - 0.65f * dimmed)).toInt()
                if (p.color == null) {
                    val left = rect.left.toInt()
                    walk.setBounds(left, (height - iconSize) / 2, left + iconSize, (height + iconSize) / 2)
                    walk.alpha = alpha
                    walk.draw(canvas)
                    paint.color = muted
                    paint.alpha = alpha
                    if (!slim) canvas.drawText(p.name, rect.left + iconSize + dp(1), base, paint)
                    return@forEachIndexed
                }
                paint.color = p.color
                paint.alpha = alpha
                canvas.drawRoundRect(rect, dp(7).toFloat(), dp(7).toFloat(), paint)
                paint.color = inkOn(p.color)
                canvas.save()
                canvas.clipRect(rect)
                val names = names(p)
                var x = max(rect.left + dp(3), rect.centerX() - long(names) / 2)
                names.forEachIndexed { n, name ->
                    if (n > 0) {
                        paint.alpha = alpha * 6 / 10
                        canvas.drawText(SLASH, x, base, paint)
                        x += paint.measureText(SLASH)
                    }
                    paint.alpha = alpha
                    canvas.drawText(name, x, base, paint)
                    x += paint.measureText(name)
                }
                canvas.restore()
            }
        }
    }

    // ------------------------------------------------------------ rows

    /** What stands in for things that are still being looked for. It is as high as they will be, so that nothing jumps. */
    fun placeholder(height: Int, width: Int = MATCH_PARENT) = object : View(activity) {
        private var beat: ValueAnimator? = null

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (Pace.moving) beat = ValueAnimator.ofFloat(1f, 0.45f).apply {
                duration = 1100
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener { alpha = it.animatedValue as Float }
                start()
            }
        }

        override fun onDetachedFromWindow() {
            beat?.cancel()
            super.onDetachedFromWindow()
        }
    }.apply {
        background = box(raised, 6)
        layoutParams = LinearLayout.LayoutParams(if (width == MATCH_PARENT) width else dp(width), dp(height))
    }

    /** A picture in a circle. */
    private fun sign(resource: Int, tint: Int) = ImageView(activity).apply {
        setImageDrawable(icon(resource, tint))
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(8), dp(8), dp(8), dp(8))
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(raised) }
        layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
    }

    /** A row from edge to edge: something at the left, texts, and something at the right. */
    private fun wide(left: View?, middle: View, right: View?, height: Int, action: (() -> Unit)?) = row().apply {
        minimumHeight = dp(height)
        setPadding(dp(SIDE), dp(8), dp(SIDE), dp(8))
        if (left != null) addView(left)
        addView(middle, rest().apply { if (left != null) leftMargin = dp(12) })
        if (right != null) addView(right, after(12))
        if (action != null) tappable(action)
    }

    private fun texts(title: String, detail: String) = column().apply {
        addView(text(title, 16f, ink, bold = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        if (detail != "") addView(text(detail, 13f, muted).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
    }

    /** Two texts at the right edge: when, and what else there is to say about it. */
    class Times(val view: View, val first: TextView, val second: TextView)

    private fun times(): Times {
        val first = text("", 16f, ink, bold = true).apply { gravity = Gravity.END }
        val second = text("", 13f, muted).apply { gravity = Gravity.END }
        val view = column().apply {
            gravity = Gravity.END
            // As wide as its words, or the sign of a live time would stand at the far left.
            addView(first, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(second, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        return Times(view, first, second)
    }

    /** A trip to make again: its name, the lines that it takes now, and when. */
    class TripRow(val view: View, val lines: ViewGroup, val times: Times)

    fun tripRow(name: String, saved: Boolean, action: () -> Unit, remove: Pair<String, () -> Unit>?): TripRow {
        val lines = flow()
        val times = times()
        val texts = column().apply {
            addView(text(name, 16f, ink, bold = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
            addView(lines, spaced(5))
        }
        val right = if (remove == null) times.view else iconButton(R.drawable.close, remove.first, muted, remove.second)
        return TripRow(wide(sign(if (saved) R.drawable.star else R.drawable.clock, if (saved) accent else muted), texts, right, 64, action), lines, times)
    }

    /** One line of what comes to a stop: its sign, where it goes, the next time, and those after it. */
    class Arrival(val view: View, val times: Times)

    fun arrival(line: Line, towards: String, action: () -> Unit): Arrival {
        val times = times()
        val sign = FrameLayout(activity).apply {
            minimumWidth = dp(66)
            addView(chip(line), FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER_VERTICAL))
        }
        return Arrival(wide(sign, text(towards, 15f, ink).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, times.view, 52, action), times)
    }

    /** Writes when something comes. A [live] time has a sign of its own, because it is counted from where the bus is. */
    fun show(times: Times, first: String, live: Boolean, second: String) {
        times.first.text = first
        times.first.setTextColor(if (live) this.live else ink)
        if (live) times.first.startIcon(R.drawable.live, this.live, 13) else times.first.setCompoundDrawablesRelative(null, null, null, null)
        times.first.contentDescription = if (live) activity.getString(R.string.live_time, first) else null
        times.second.text = second
        times.second.visibility = if (second == "") View.GONE else View.VISIBLE
    }

    /** The name of a stop above its lines. */
    fun stopHead(name: String, detail: String, action: () -> Unit) = wide(null, texts(name, detail), null, 52, action)

    /** A search result, with a sign in front that says what it is. */
    fun lineResult(line: Line, action: () -> Unit) = wide(
        FrameLayout(activity).apply {
            minimumWidth = dp(66)
            addView(chip(line), FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER_VERTICAL))
        },
        text(line.title, 15f, ink).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, null, 56, action,
    )

    fun stopResult(place: Search.Place, action: () -> Unit) =
        wide(sign(iconOf(place.main.mode), color(place.main)), texts(place.name, place.detail), null, 60, action)

    fun spotResult(spot: Spot, action: () -> Unit) =
        placeResult(spot.name, listOf(spot.kind, spot.district).filter { it != "" }.let(::join), action)

    fun placeResult(name: String, detail: String, action: () -> Unit) = wide(sign(R.drawable.place, muted), texts(name, detail), null, 60, action)

    fun mineResult(name: String, detail: String, action: () -> Unit) = wide(sign(R.drawable.locate, accent), texts(name, detail), null, 60, action)

    /** One step of a journey, with its times at the left of a coloured line. A tap shows it on the map. */
    inner class Step(from: String, to: String, color: Int?, action: () -> Unit) : LinearLayout(activity) {
        val texts = column()

        init {
            val width = ceil(text("", 14f, ink).paint.measureText("~00:00")).toInt() + dp(4) // some times are approximate
            setPadding(dp(SIDE), 0, dp(SIDE), 0)
            addView(FrameLayout(activity).apply {
                addView(text(from, 14f, ink), FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP))
                if (to != "") addView(text(to, 14f, ink), FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM))
                setPadding(0, dp(9), 0, dp(12))
            }, LayoutParams(width, MATCH_PARENT))
            addView(Rail(color ?: muted, dashed = color == null), LayoutParams(dp(14), MATCH_PARENT))
            addView(texts.apply { setPadding(dp(12), dp(8), 0, dp(12)) }, rest())
            tappable(action)
        }

        var chosen = false
            set(v) {
                field = v
                isSelected = v // screen readers say it
                setBackgroundColor(if (v) raised else Color.TRANSPARENT)
            }
    }

    private inner class Rail(color: Int, private val dashed: Boolean) : View(activity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            strokeWidth = dp(if (dashed) 5 else 6).toFloat()
            strokeCap = Paint.Cap.ROUND
            if (dashed) pathEffect = DashPathEffect(floatArrayOf(0.1f, dp(10).toFloat()), 0f)
        }

        override fun onDraw(canvas: Canvas) {
            val x = width / 2f
            canvas.drawLine(x, dp(14).toFloat(), x, max(dp(15), height - dp(12)).toFloat(), paint)
        }
    }

    /** One stop of a line, on a line in its colour. */
    class StopRow(val view: View, val detail: TextView)

    fun stopRow(name: String, color: Int, first: Boolean, last: Boolean, action: () -> Unit): StopRow {
        val detail = text("", 13f, muted)
        val dot = object : View(activity) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: Canvas) {
                val x = width / 2f
                val y = dp(18).toFloat()
                paint.color = color
                canvas.drawRect(x - dp(2), if (first) y else 0f, x + dp(2), if (last) y else height.toFloat(), paint)
                canvas.drawCircle(x, y, dp(6).toFloat(), paint)
                paint.color = surface
                canvas.drawCircle(x, y, dp(3).toFloat(), paint)
            }
        }
        val view = LinearLayout(activity).apply {
            minimumHeight = dp(56)
            setPadding(dp(SIDE), 0, dp(SIDE), 0)
            addView(dot, LinearLayout.LayoutParams(dp(14), MATCH_PARENT))
            addView(column().apply {
                setPadding(dp(12), dp(7), 0, dp(7))
                addView(text(name, 15f, ink))
                addView(detail)
            }, rest())
            tappable(action)
        }
        return StopRow(view, detail)
    }

    /** A journey to choose. The [marked] one is on the map. */
    fun card(marked: Boolean, action: () -> Unit) = column().apply {
        setPadding(dp(SIDE), dp(13), dp(SIDE), dp(13))
        if (marked) setBackgroundColor(raised)
        tappable(action)
    }

    // ------------------------------------------------------------ choices, notices and inputs

    /** A labelled box that opens a list when tapped. */
    fun field(label: String, value: String, action: () -> Unit) = row().apply {
        minimumHeight = dp(48)
        setPadding(dp(14), dp(6), dp(14), dp(6))
        background = box(raised, 12)
        clipToOutline = true
        addView(text(label, 13f, muted))
        addView(text(value, 16f, ink).apply { maxLines = 2 }, rest().apply { leftMargin = dp(12) })
        tappable(action)
    }

    fun input(hint: String) = EditText(activity).apply {
        this.hint = hint
        setHintTextColor(muted)
        setTextColor(ink)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        setPadding(dp(14), 0, dp(14), 0)
        minHeight = dp(50)
        background = box(raised, 12)
    }

    fun choice(label: String, chosen: Boolean, action: () -> Unit) =
        text(label, 14f, if (chosen) onAccent else ink, bold = chosen).apply {
            gravity = Gravity.CENTER
            minHeight = dp(44)
            setPadding(dp(14), dp(4), dp(14), dp(4))
            background = box(if (chosen) accent else raised, 22)
            clipToOutline = true
            isSelected = chosen
            tappable(action)
        }

    fun notice(message: String) = text(message, 13f, ink).apply {
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = box(notice, 12)
    }

    /** A notice that goes away for good when it has been read. */
    fun notice(message: String, action: () -> Unit) = row().apply {
        background = box(notice, 12)
        addView(text(message, 13f, ink).apply { setPadding(dp(12), dp(8), 0, dp(8)) }, rest())
        addView(word(activity.getString(R.string.ok), action))
    }

    /** Changes a text that changes often. A screen reader speaks it only if the change [matters]. */
    fun update(view: TextView, value: String, matters: Boolean) {
        if (view.text.toString() == value) return
        view.accessibilityLiveRegion = if (matters) View.ACCESSIBILITY_LIVE_REGION_POLITE else View.ACCESSIBILITY_LIVE_REGION_NONE
        view.text = value
    }

    /** Something new in the place of placeholders. */
    fun appear(view: View) {
        view.alpha = 0f
        view.animate().alpha(1f).setDuration(200).setInterpolator(Pace.EVEN).start()
    }

    /** Where a view was touched last, for views that show more than one thing. */
    @android.annotation.SuppressLint("ClickableViewAccessibility") // the clicks go to the usual listener
    fun tapAt(view: View, action: (Float) -> Unit) {
        var x = 0f
        view.setOnTouchListener { _, e -> if (e.actionMasked == MotionEvent.ACTION_DOWN) x = e.x; false }
        view.setOnClickListener { action(min(x, view.width.toFloat())) }
    }

    fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()

    private companion object {
        /** The room at both sides of the panel. */
        const val SIDE = 16

        /** What stands between lines of which any one can be taken, and how many of them there is room for beside the first. */
        const val SLASH = "  /  "
        const val OTHERS = 2

        /** How long the block of a ride may become, unless its names need more. */
        const val WIDEST = 104
        val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

        /** From Metro Istanbul's own line list; M11 is run by TCDD and comes from OpenStreetMap. */
        val METRO_COLORS = mapOf(
            "M1A" to 0xFFEE3124, "M1B" to 0xFFEE3124, "M2" to 0xFF009944, "M3" to 0xFF00A8E1, "M4" to 0xFFE91E76,
            "M5" to 0xFF683064, "M6" to 0xFFCAA977, "M7" to 0xFFF89ABA, "M8" to 0xFF447ABE, "M9" to 0xFFF0E514,
            "M11" to 0xFFAB548F, "M12" to 0xFFC1D32F,
        ).mapValues { it.value.toInt() }
    }
}
