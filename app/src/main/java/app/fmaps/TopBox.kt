package app.fmaps

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Outline
import android.graphics.RectF
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import kotlin.math.max

/**
 * The box at the top. It is one line that opens the search or says where one is, or two lines with both ends of a
 * route, and it grows over the whole screen for typing. The view itself always fills the screen, and only the part
 * inside its outline can be seen and touched.
 */
@SuppressLint("ViewConstructor") // never made from XML
class TopBox(context: Context, private val ui: Ui) : FrameLayout(context) {
    private var content: View? = null

    /** Whether it fills the screen. */
    var full = false
        private set

    /** Where the small box ends, also while the search lies over it. */
    var edge = 0
        private set

    private val now = RectF()
    private var radius = ui.dp(26).toFloat()
    private val from = RectF()
    private val to = RectF()
    private var fromRadius = 0f
    private val morph = Play()

    /** What the clock covers above, and the keyboard or the system's buttons below. */
    private var above = 0
    private var below = 0

    init {
        setBackgroundColor(ui.surface)
        elevation = ui.dp(12).toFloat()
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) =
                outline.setRoundRect(now.left.toInt(), now.top.toInt(), now.right.toInt(), now.bottom.toInt(), radius)
        }
    }

    // ------------------------------------------------------------ its shape

    fun insets(above: Int, below: Int) {
        if (above == this.above && below == this.below) return
        this.above = above
        this.below = below
        content?.let { arrange(it) }
        requestLayout()
    }

    /** Puts [view] into the box, which changes its shape to fit around it. */
    fun show(view: View, full: Boolean) {
        val old = content
        for (i in childCount - 1 downTo 0) getChildAt(i).let { if (it !== old) removeView(it) }
        content = view
        this.full = full
        arrange(view)
        addView(view)
        if (old != null && Pace.moving && width > 0) {
            old.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            old.animate().alpha(0f).setDuration(Pace.OUT).setStartDelay(0).setInterpolator(Pace.EVEN).withEndAction { removeView(old) }.start()
            view.alpha = 0f
            view.animate().alpha(1f).setDuration(200).setStartDelay(90).setInterpolator(Pace.EVEN).start()
        } else if (old != null) removeView(old)
        change()
    }

    private fun change() {
        if (width == 0) return
        from.set(now)
        fromRadius = radius
        aim()
        morph.start(Pace.SHAPE) {
            shape(it)
            invalidateOutline()
        }
    }

    private fun goalRadius() = if (full) 0f else ui.dp(if (edge - above > ui.dp(80)) 22 else 26).toFloat()

    private fun aim() {
        if (full) to.set(0f, 0f, width.toFloat(), height.toFloat())
        else to.set(ui.dp(SIDE).toFloat(), (above + ui.dp(TOP)).toFloat(), (width - ui.dp(SIDE)).toFloat(), edge.toFloat())
    }

    private fun shape(part: Float) {
        fun between(a: Float, b: Float) = a + (b - a) * part
        now.set(between(from.left, to.left), between(from.top, to.top), between(from.right, to.right), between(from.bottom, to.bottom))
        radius = between(fromRadius, goalRadius())
    }

    /** Places the content where it belongs in the end, so that nothing has to be laid out while the shape changes. */
    private fun arrange(view: View) {
        if (full) {
            view.setPadding(0, above, 0, below)
            view.layoutParams = LayoutParams(MATCH_PARENT, MATCH_PARENT)
            return
        }
        val room = (if (width > 0) width else resources.displayMetrics.widthPixels) - 2 * ui.dp(SIDE)
        view.measure(MeasureSpec.makeMeasureSpec(room, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        val high = max(view.measuredHeight, ui.dp(52))
        edge = above + ui.dp(TOP) + high
        view.layoutParams = LayoutParams(MATCH_PARENT, high).apply { setMargins(ui.dp(SIDE), above + ui.dp(TOP), ui.dp(SIDE), 0) }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        aim()
        if (morph.on) return
        now.set(to)
        radius = goalRadius()
        invalidateOutline()
    }

    /** Follows the gesture for "back" out of the search, from 0 to 1. */
    fun peel(part: Float) {
        morph.stop()
        val gap = ui.dp(16) * part
        now.set(gap, gap, width - gap, height - gap)
        radius = ui.dp(26) * part
        invalidateOutline()
    }

    fun unpeel() = change()

    // ------------------------------------------------------------ fingers

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN && !now.contains(e.x, e.y)) return false
        super.dispatchTouchEvent(e)
        return true
    }

    /** Screen readers look for what is under a finger in this way. */
    override fun dispatchHoverEvent(e: MotionEvent) = now.contains(e.x, e.y) && super.dispatchHoverEvent(e)

    // ------------------------------------------------------------ what can be in it

    private fun line() = ui.row().apply { setPadding(ui.dp(2), 0, ui.dp(2), 0) }
    private fun rest() = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
    private fun back(action: () -> Unit) = ui.iconButton(R.drawable.back, context.getString(R.string.back), action = action)

    /** Looks like a search box, and opens the search. */
    fun home(hint: String, onSearch: () -> Unit, onSettings: () -> Unit): View = line().apply {
        addView(ui.row().apply {
            minimumHeight = ui.dp(52)
            setPadding(ui.dp(14), 0, 0, 0)
            addView(ImageView(context).apply { setImageDrawable(ui.icon(R.drawable.search, ui.muted)) })
            addView(ui.text(hint, 16f, ui.muted).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, rest().apply { leftMargin = ui.dp(12) })
            isClickable = true
            isFocusable = true
            contentDescription = hint
            setOnClickListener { onSearch() }
            accessibilityDelegate = As(EditText::class.java.name)
        }, rest())
        addView(ui.iconButton(R.drawable.settings, context.getString(R.string.settings), ui.muted, onSettings))
    }

    private class As(private val name: String) : AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = name
        }
    }

    /** Says where one is. With [onSearch], a tap on it opens the search. */
    fun title(title: String, onSearch: (() -> Unit)?, onBack: () -> Unit): View = line().apply {
        addView(back(onBack))
        addView(ui.row().apply {
            minimumHeight = ui.dp(52)
            setPadding(0, 0, ui.dp(14), 0)
            addView(ui.text(title, 16f, ui.ink, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, rest())
            if (onSearch == null) return@apply
            addView(ImageView(context).apply { setImageDrawable(ui.icon(R.drawable.search, ui.muted)) }, ui.after(10))
            isClickable = true
            isFocusable = true
            contentDescription = title
            setOnClickListener { onSearch() }
            accessibilityDelegate = As(EditText::class.java.name)
        }, rest())
    }

    /** One end of a route: its sign, its name or null, and what a screen reader says before the name. */
    class End(val sign: Int, val tint: Int, val name: String?, val hint: String, val label: String, val action: () -> Unit)

    fun ends(ends: List<End>, onBack: () -> Unit, onSwap: () -> Unit): View = line().apply {
        addView(back(onBack).apply { layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.TOP } })
        addView(ui.column().apply {
            ends.forEachIndexed { i, end ->
                if (i > 0) addView(ui.divider())
                addView(ui.row().apply {
                    minimumHeight = ui.dp(48)
                    addView(ImageView(context).apply { setImageDrawable(ui.icon(end.sign, end.tint)) }, LinearLayout.LayoutParams(ui.dp(18), ui.dp(18)))
                    addView(ui.text(end.name ?: end.hint, 15f, if (end.name == null) ui.muted else ui.ink).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }, rest().apply { leftMargin = ui.dp(10) })
                    contentDescription = end.label + ": " + (end.name ?: end.hint)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { end.action() }
                })
            }
        }, rest())
        addView(ui.iconButton(R.drawable.swap, context.getString(R.string.swap), ui.accent, onSwap))
    }

    /** What is needed to search: where to type, and where the results go. */
    class SearchView(val view: View, val input: EditText, val results: LinearLayout, val list: ScrollView)

    fun search(hint: String, start: String, onBack: () -> Unit, onType: (String) -> Unit): SearchView {
        val input = ui.input(hint).apply {
            background = null
            setPadding(0, 0, 0, 0)
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setText(start)
            setSelection(start.length)
        }
        val clear = ui.iconButton(R.drawable.close, context.getString(R.string.clear), ui.muted) { input.setText("") }
        clear.visibility = if (start == "") View.INVISIBLE else View.VISIBLE
        input.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable) {
                clear.visibility = if (s.isEmpty()) View.INVISIBLE else View.VISIBLE
                onType(s.toString())
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        })
        val results = ui.column().apply { setPadding(0, ui.dp(6), 0, ui.dp(24)) }
        val list = ui.scroll(results)
        val view = ui.column().apply {
            addView(line().apply {
                minimumHeight = ui.dp(60)
                addView(back(onBack))
                addView(input, rest())
                addView(clear)
            })
            addView(ui.divider())
            addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        return SearchView(view, input, results, list)
    }

    private companion object {
        const val SIDE = 12
        const val TOP = 8
    }
}
