package app.fmaps

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityNodeInfo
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

/** The building blocks of every screen, so that they share one look. */
class Ui(private val activity: Activity) {
    val surface = activity.getColor(R.color.surface)
    val raised = activity.getColor(R.color.raised)
    val ink = activity.getColor(R.color.ink)
    val muted = activity.getColor(R.color.muted)
    val accent = activity.getColor(R.color.accent)
    val live = activity.getColor(R.color.live)
    val onLive = activity.getColor(R.color.on_live)
    val pin = activity.getColor(R.color.pin)
    val walkLine = activity.getColor(R.color.walk_line)
    val walkLineDark = activity.getColor(R.color.walk_line_dark)
    val ripple = TypedValue().also { activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true) }.resourceId
    private val notice = activity.getColor(R.color.notice)

    fun dp(v: Int) = (v * activity.resources.displayMetrics.density + 0.5f).toInt()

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

    fun icon(resource: Int, tint: Int): Drawable = activity.getDrawable(resource)!!.mutate().apply { setTint(tint) }

    private fun iconOf(mode: Mode) = when (mode) {
        Mode.BUS -> R.drawable.bus
        Mode.FERRY -> R.drawable.ferry
        else -> R.drawable.train
    }

    private fun TextView.startIcon(resource: Int, tint: Int, size: Int) {
        setCompoundDrawablesRelative(icon(resource, tint).apply { setBounds(0, 0, dp(size), dp(size)) }, null, null, null)
        compoundDrawablePadding = dp(size / 4)
    }

    private fun box(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    fun text(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(activity).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    fun column(margin: Int = 16) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(margin), dp(if (margin == 0) 0 else 12), dp(margin), dp(if (margin == 0) 0 else 16))
    }

    fun scroll(content: View) = ScrollView(activity).apply { addView(content) }

    /** Full width, with some room above. */
    fun spaced(top: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }

    private fun <T : View> T.tappable(action: () -> Unit) = apply {
        isClickable = true
        isFocusable = true
        foreground = activity.getDrawable(ripple)
        setOnClickListener { action() }
    }

    fun button(label: String, description: String? = null, action: () -> Unit) = text(label, 15f, accent, bold = true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(14), 0, dp(14), 0)
        background = box(raised, 10)
        contentDescription = description
        tappable(action)
    }

    fun heading(value: String) = text(value, 18f, ink, bold = true).apply { isAccessibilityHeading = true }

    /** One line of what comes to a stop: its sign, where it goes, the next time, and those after it. */
    class Arrival(val view: View, val next: TextView, val later: TextView)

    fun arrival(line: Line, towards: String, action: (() -> Unit)? = null): Arrival {
        val next = text("", 16f, ink, bold = true).apply { gravity = Gravity.END }
        val later = text("", 13f, muted).apply { gravity = Gravity.END }
        val row = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(if (action == null) 40 else 54)
            setPadding(0, dp(4), 0, dp(4))
            addView(chip(line))
            addView(text(towards, 13f, muted).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(8), 0, dp(8), 0)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(column(0).apply {
                addView(next)
                addView(later)
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            if (action != null) tappable(action)
        }
        return Arrival(row, next, later)
    }

    /** Wide button with an icon before its text. */
    fun iconButton(resource: Int, label: String, action: () -> Unit) = LinearLayout(activity).apply {
        gravity = Gravity.CENTER
        minimumHeight = dp(48)
        background = box(raised, 10)
        addView(text(label, 15f, accent, bold = true).apply {
            gravity = Gravity.CENTER_VERTICAL
            startIcon(resource, accent, 20)
        })
        tappable(action)
    }

    /** A labelled box that opens a search when tapped. */
    fun field(label: String, value: String?, labelWidth: Int = 44, action: () -> Unit) = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = box(raised, 10)
        addView(text(label, 13f, muted).apply { width = dp(labelWidth) })
        addView(text(value ?: activity.getString(R.string.choose), 16f, if (value == null) muted else ink).apply { maxLines = 2 })
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(6) }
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
        background = box(raised, 10)
    }

    /** A title with a smaller line below it. */
    fun row(title: String, detail: String, action: () -> Unit) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(54)
        setPadding(0, dp(7), 0, dp(7))
        addView(text(title, 16f, ink))
        addView(text(detail, 13f, muted))
        tappable(action)
    }

    /** A search result, with a sign in front that says what it is. */
    private fun signed(sign: View, title: String, detail: String, action: () -> Unit) = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(54)
        setPadding(0, dp(7), 0, dp(7))
        addView(FrameLayout(activity).apply { addView(sign, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER)) },
            LinearLayout.LayoutParams(dp(34), WRAP_CONTENT))
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, 0, 0)
            addView(text(title, 16f, ink))
            addView(text(detail, 13f, muted))
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        tappable(action)
    }

    private fun image(resource: Int, tint: Int) = ImageView(activity).apply { setImageDrawable(icon(resource, tint)) }

    fun stopRow(place: Search.Place, action: () -> Unit): View {
        val mode = place.main.mode
        val sign = if (mode == Mode.METRO) chip(place.main) else image(iconOf(mode), color(mode))
        return signed(sign, place.name, place.detail, action)
    }

    fun spotRow(spot: Spot, action: () -> Unit) =
        signed(image(R.drawable.place, muted), spot.name, listOf(spot.kind, spot.district).filter { it != "" }.joinToString(" · "), action)

    fun detailOf(row: LinearLayout) = row.getChildAt(1) as TextView

    fun lineRow(line: Line, action: () -> Unit) = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(54)
        setPadding(0, dp(7), 0, dp(7))
        addView(chip(line))
        addView(text(line.title, 15f, ink).apply { setPadding(dp(10), 0, 0, 0) })
        tappable(action)
    }

    /** A [marked] card has an edge in the colour of things that are chosen. */
    fun card(marked: Boolean = false, action: () -> Unit) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = box(raised, 12).apply { if (marked) setStroke(dp(2), accent) }
        tappable(action)
    }

    fun choice(label: String, chosen: Boolean, action: () -> Unit) =
        text(label, 14f, if (chosen) activity.getColor(R.color.on_accent) else ink, bold = chosen).apply {
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(44)
            setPadding(dp(14), dp(4), dp(14), dp(4))
            background = box(if (chosen) accent else raised, 10)
            isSelected = chosen
            tappable(action)
        }

    fun notice(message: String) = text(message, 13f, ink).apply {
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = box(notice, 8)
    }

    /** A notice that goes away for good when it has been read. */
    fun notice(message: String, action: () -> Unit) = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = box(notice, 8)
        addView(text(message, 13f, ink).apply { setPadding(dp(12), dp(8), 0, dp(8)) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(text(activity.getString(R.string.ok), 15f, accent, bold = true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            minWidth = dp(56)
            tappable(action)
        })
    }

    /** One of the names at the bottom. The one that is open has a bar above it. */
    fun tab(name: String, action: () -> Unit) = text(name, 15f, muted, bold = true).apply {
        gravity = Gravity.CENTER
        isClickable = true
        setBackgroundResource(ripple)
        setOnClickListener { action() }
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.extras.putCharSequence("AccessibilityNodeInfo.roleDescription", activity.getString(R.string.tab))
            }
        }
    }

    fun select(tab: TextView, chosen: Boolean) {
        tab.isSelected = chosen // screen readers say it
        tab.setTextColor(if (chosen) accent else muted)
        tab.foreground = if (!chosen) null else LayerDrawable(arrayOf(box(accent, 2))).apply {
            setLayerGravity(0, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            setLayerSize(0, dp(48), dp(4))
        }
    }

    /** Changes a text that changes often. A screen reader speaks it only if the change [matters]. */
    fun update(view: TextView, value: String, matters: Boolean) {
        if (view.text.toString() == value) return
        view.accessibilityLiveRegion = if (matters) View.ACCESSIBILITY_LIVE_REGION_POLITE else View.ACCESSIBILITY_LIVE_REGION_NONE
        view.text = value
    }

    /** The sign of a line: a round badge in the line's own colour for metro, otherwise its icon and number. */
    fun chip(line: Line, fill: Int = color(line)) = text(line.name, 14f, activity.getColor(R.color.on_mode), bold = true).apply {
        if (line.mode == Mode.METRO) {
            width = dp(32)
            height = dp(32)
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, if (line.name.length > 2) 12f else 14f)
            setTextColor(if (Color.luminance(fill) > 0.3f) Color.BLACK else Color.WHITE)
            background = box(fill, 16)
        } else {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(3), dp(8), dp(3))
            startIcon(iconOf(line.mode), activity.getColor(R.color.on_mode), 16)
            background = box(fill, 6)
        }
        contentDescription = "${line.mode.label} ${line.name}"
    }

    fun chips(lines: List<Line>) = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        val colors = colors(lines)
        lines.forEachIndexed { i, line ->
            if (i > 0) addView(text("›", 16f, muted).apply { setPadding(dp(6), 0, dp(6), 0) })
            addView(chip(line, colors[i]))
        }
    }

    /** One step of a journey, with a coloured bar on its left. */
    fun step(color: Int, dashed: Boolean = false) = object : LinearLayout(activity) {
        private val paint = android.graphics.Paint().apply {
            this.color = color
            strokeWidth = dp(4).toFloat()
            strokeCap = android.graphics.Paint.Cap.ROUND
            if (dashed) pathEffect = android.graphics.DashPathEffect(floatArrayOf(1f, dp(8).toFloat()), 0f)
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val x = dp(4).toFloat()
            canvas.drawLine(x, dp(4).toFloat(), x, height - dp(4).toFloat(), paint)
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        setWillNotDraw(false)
        setPadding(dp(20), dp(2), 0, dp(2))
    }

    /** The kind of a vehicle as a small picture, for the markers of live vehicles on the map. */
    fun markerIcon(mode: Mode) = icon(iconOf(mode), onLive)

    fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()

    private companion object {
        /** From Metro Istanbul's own line list; M11 is run by TCDD and comes from OpenStreetMap. */
        val METRO_COLORS = mapOf(
            "M1A" to 0xFFEE3124, "M1B" to 0xFFEE3124, "M2" to 0xFF009944, "M3" to 0xFF00A8E1, "M4" to 0xFFE91E76,
            "M5" to 0xFF683064, "M6" to 0xFFCAA977, "M7" to 0xFFF89ABA, "M8" to 0xFF447ABE, "M9" to 0xFFF0E514,
            "M11" to 0xFFAB548F, "M12" to 0xFFC1D32F,
        ).mapValues { it.value.toInt() }
    }
}
