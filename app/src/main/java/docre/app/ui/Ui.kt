package docre.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import docre.app.R

/** Small helpers shared by the screens: colours from res/values/colors.xml, sizes, text and rounded shapes. */
class Ui(val ctx: Context) {
    fun color(id: Int) = ContextCompat.getColor(ctx, id)
    val red get() = color(R.color.red)
    val redSoft get() = color(R.color.red_soft)
    val redDark get() = color(R.color.red_dark)
    val offWhite get() = color(R.color.off_white)
    val card get() = color(R.color.card)
    val ink get() = color(R.color.ink)
    val inkSoft get() = color(R.color.ink_soft)
    val line get() = color(R.color.line)
    val highlight get() = color(R.color.highlight)

    fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    fun text(s: CharSequence, size: Float = 15f, color: Int = ink, bold: Boolean = false) = TextView(ctx).apply {
        text = s; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setLineSpacing(0f, 1.15f)
    }

    fun title(s: String) = text(s, 26f, ink, bold = true).apply { setPadding(dp(20), dp(20), dp(20), dp(8)) }

    fun rounded(fill: Int, radius: Int = 16, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(radius).toFloat()
        stroke?.let { setStroke(dp(1), it) }
    }

    /** A small rounded label, e.g. "Direct match". */
    fun pill(s: String, filled: Boolean) = text(s, 11f, if (filled) card else red, bold = true).apply {
        background = rounded(if (filled) red else card, 20, if (filled) null else red)
        setPadding(dp(10), dp(3), dp(10), dp(3))
    }

    fun tint(v: View, color: Int) { v.backgroundTintList = ColorStateList.valueOf(color) }
}
