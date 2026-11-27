package app.termsail

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

class HotkeyBar(context: Context, attrs: AttributeSet? = null) : HorizontalScrollView(context, attrs) {

    private val strip = LinearLayout(context)
    private val chips = HashMap<String, TextView>()
    var terminal: TerminalView? = null

    init {
        isHorizontalScrollBarEnabled = false
        addView(strip, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        strip.gravity = Gravity.CENTER_VERTICAL
        rebuild()
    }

    fun bind(t: TerminalView?) {
        terminal = t
        t?.onCtrlToggled = { armed -> chips["ctrl"]?.isSelected = armed }
    }

    fun rebuild() {
        strip.removeAllViews()
        chips.clear()
        val density = context.resources.displayMetrics.density
        val tokens = Prefs.hotkeysOrder.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        for (token in tokens) {
            val chip = TextView(context)
            chip.text = label(token)
            chip.textSize = 12f
            chip.setTextColor(0xFFE7EAF3.toInt())
            chip.setBackgroundResource(R.drawable.bg_chip)
            chip.setPadding(
                (12 * density).toInt(), (7 * density).toInt(),
                (12 * density).toInt(), (7 * density).toInt()
            )
            chip.gravity = Gravity.CENTER
            chip.isClickable = true
            chip.isFocusable = false
            chip.setOnClickListener { terminal?.hotkey(token) }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins((3 * density).toInt(), 0, (3 * density).toInt(), 0)
            strip.addView(chip, lp)
            chips[token] = chip
        }
    }

    private fun label(token: String): String = when (token) {
        "ctrl" -> "Ctrl"
        "esc" -> "Esc"
        "tab" -> "Tab"
        "copy" -> "Copy"
        "paste" -> "Paste"
        "ctrlc" -> "^C"
        "ctrld" -> "^D"
        "tilde" -> "~"
        "pipe" -> "|"
        "left" -> "\u2190"
        "right" -> "\u2192"
        "up" -> "\u2191"
        "down" -> "\u2193"
        "kbd" -> "Abc"
        else -> token
    }
}
