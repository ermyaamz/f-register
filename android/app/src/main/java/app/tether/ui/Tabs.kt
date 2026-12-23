package app.tether.ui

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import app.tether.R

/**
 * The app's four main pages and the floating bar that moves between them, as in the iPhone app: a rounded dark capsule
 * over the page, the page's own tab green on a lighter pill. Home stays under the others, so Back returns to it.
 */
object Tabs {
    enum class Tab(val icon: Int, val label: Int, val screen: Class<out Activity>) {
        HOME(R.drawable.ic_ui_home, R.string.ui_tab_home, MainActivity::class.java),
        KEYPAD(R.drawable.ic_ui_dialpad, R.string.call_keypad, DialerActivity::class.java),
        SETTINGS(R.drawable.ic_ui_settings, R.string.ui_settings, SettingsActivity::class.java),
        HELP(R.drawable.ic_ui_help, R.string.ui_tab_help, HelpActivity::class.java),
    }

    /** The room (dp) a page leaves free at its end, so its last line is not under the bar. */
    const val SPACE = 100

    /** [body] kept clear of the status and navigation bars (Android 15 draws apps edge to edge). */
    fun page(a: Activity, body: View) = FrameLayout(a).apply {
        setBackgroundColor(a.getColor(R.color.background))
        addView(body, FrameLayout.LayoutParams(-1, -1))
        setOnApplyWindowInsetsListener { v, insets ->
            val (top, bot) = if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
                b.top to b.bottom
            } else @Suppress("DEPRECATION") (insets.systemWindowInsetTop to insets.systemWindowInsetBottom)
            v.setPadding(0, top, 0, bot)
            insets
        }
    }

    /** The bar for the page [current]; a tap on its own tab calls [again] (the page goes back to its top). */
    fun bar(a: Activity, current: Tab, again: () -> Unit): View {
        fun dp(v: Int) = (v * a.resources.displayMetrics.density).toInt()
        fun round(colorId: Int, r: Int) = GradientDrawable().apply { setColor(a.getColor(colorId)); cornerRadius = dp(r).toFloat() }
        val bar = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(dp(4), dp(4), dp(4), dp(4))
            background = round(R.color.surface, 32).apply { setStroke(maxOf(1, dp(1) / 2), a.getColor(R.color.hairline)) }
            elevation = dp(8).toFloat(); isClickable = true
        }
        for (t in Tab.entries) {
            val on = t == current
            val color = a.getColor(if (on) R.color.accent else R.color.text)
            bar.addView(LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                if (on) background = round(R.color.raised, 28)
                isSelected = on
                addView(ImageView(a).apply {
                    setImageResource(t.icon); imageTintList = ColorStateList.valueOf(color)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(24), dp(24)))
                addView(TextView(a).apply {
                    text = a.getString(t.label); textSize = 11f; setTextColor(color); maxLines = 1; gravity = Gravity.CENTER
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
                setOnClickListener { if (on) again() else go(a, t) }
            }, LinearLayout.LayoutParams(0, dp(56), 1f))
        }
        // The page fades out behind the bar instead of showing in slices around it.
        val black = a.getColor(R.color.background)
        return FrameLayout(a).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(black and 0xFFFFFF, black, black))
            clipChildren = false
            addView(bar, FrameLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), dp(24), dp(16), dp(12)) })
            layoutParams = FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM)
        }
    }

    private fun go(a: Activity, t: Tab) {
        a.startActivity(Intent(a, t.screen).apply {
            if (t == Tab.HOME) addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        })
        if (a !is MainActivity) a.finish()
        @Suppress("DEPRECATION") a.overridePendingTransition(0, 0)
    }
}
