package app.fmaps

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import app.fmaps.core.Line
import app.fmaps.core.Mode

/** The building blocks of every screen, so that they share one look. */
class Ui(private val activity: Activity) {
    val surface = activity.getColor(R.color.surface)
    val raised = activity.getColor(R.color.raised)
    val ink = activity.getColor(R.color.ink)
    val muted = activity.getColor(R.color.muted)
    val accent = activity.getColor(R.color.accent)
    val live = activity.getColor(R.color.live)
    val walkLine = activity.getColor(R.color.walk_line)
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

    /** A labelled box that opens a search when tapped. */
    fun field(label: String, value: String?, action: () -> Unit) = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(48)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = box(raised, 10)
        addView(text(label, 13f, muted).apply { width = dp(44) })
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

    fun detailOf(row: LinearLayout) = row.getChildAt(1) as TextView

    fun lineRow(line: Line, action: () -> Unit) = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(54)
        setPadding(0, dp(7), 0, dp(7))
        addView(chip(line))
        addView(text(line.title, 15f, ink).apply { setPadding(dp(10), 0, 0, 0) })
        tappable(action)
    }

    fun card(action: () -> Unit) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = box(raised, 12)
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

    /** A line's number on the colour of its kind. */
    fun chip(line: Line) = text(line.name, 14f, activity.getColor(R.color.on_mode), bold = true).apply {
        setPadding(dp(8), dp(2), dp(8), dp(3))
        background = box(color(line.mode), 6)
        contentDescription = "${line.mode.label} ${line.name}"
    }

    fun chips(lines: List<Line>) = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        lines.forEachIndexed { i, line ->
            if (i > 0) addView(text("›", 16f, muted).apply { setPadding(dp(6), 0, dp(6), 0) })
            addView(chip(line))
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

    fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
}
