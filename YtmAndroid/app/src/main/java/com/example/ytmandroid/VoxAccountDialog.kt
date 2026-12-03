package com.example.ytmandroid

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

internal class VoxAccountDialog(
    private val context: Context,
    background: Int = 0xff19171c.toInt(),
    foreground: Int = 0xfff5f3f7.toInt(),
    accent: Int = 0xffe45a72.toInt(),
) {
    val dialog = Dialog(context, android.R.style.Theme_Material_Dialog_NoActionBar)
    val body = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(22), dp(19), dp(22), dp(17))
    }
    private val panel = Color.rgb(Color.red(background), Color.green(background), Color.blue(background))
    private val ink = Color.rgb(Color.red(foreground), Color.green(foreground), Color.blue(foreground))
    private val tint = Color.rgb(Color.red(accent), Color.green(accent), Color.blue(accent))
    private val secondary = blend(ink, panel, 0.29f)
    private val fieldColor = blend(panel, ink, 0.12f)
    private val borderColor = blend(panel, ink, 0.16f)

    // This keeps native forms above the keyboard on Android 8 and 9 too.
    @Suppress("DEPRECATION")
    private fun configureKeyboard() {
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

    init {
        val scroll = ScrollView(context).apply {
            val glass = Color.argb(222, Color.red(panel), Color.green(panel), Color.blue(panel))
            this.background = rounded(glass, 24, borderColor)
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(body, LinearLayout.LayoutParams(-1, -2))
        }
        dialog.setContentView(scroll)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setDimAmount(0.32f)
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        configureKeyboard()
    }

    fun header(title: String, subtitle: String? = null, brand: Boolean = false, centered: Boolean = false) {
        if (brand) {
            val logo = ImageView(context).apply {
                setImageResource(R.drawable.vox_launcher_art)
                background = rounded(0xff101116.toInt(), 10)
                clipToOutline = true
                scaleType = ImageView.ScaleType.CENTER_CROP
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            body.addView(logo, LinearLayout.LayoutParams(dp(44), dp(44)).apply { bottomMargin = dp(12); if (centered) gravity = Gravity.CENTER_HORIZONTAL })
        }
        body.addView(text(title, 22f, ink, true).apply { if (centered) gravity = Gravity.CENTER })
        if (subtitle != null) {
            body.addView(text(subtitle, 13f, secondary).apply { setPadding(0, dp(5), 0, 0); if (centered) gravity = Gravity.CENTER })
        }
        space(17)
    }

    fun profilePhoto(): ImageView {
        val photo = ImageView(context).apply {
            setImageResource(android.R.drawable.ic_menu_myplaces)
            setColorFilter(secondary)
            background = rounded(fieldColor, 38)
            clipToOutline = true
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "Profile photo"
        }
        body.addView(photo, LinearLayout.LayoutParams(dp(76), dp(76)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(18)
        })
        return photo
    }

    fun fieldBackground() = rounded(fieldColor, 12, borderColor)
    fun textColor() = ink
    fun hintColor() = secondary

    fun fieldLabel(label: String) {
        body.addView(text(label, 13f, secondary, true).apply { setPadding(0, 0, 0, dp(6)) })
    }

    fun action(label: String, primary: Boolean = false, danger: Boolean = false, click: () -> Unit) {
        val fill = if (danger) blend(panel, 0xfff45b69.toInt(), 0.16f) else if (primary) tint else fieldColor
        val textColor = if (danger && Color.red(panel) < 128) 0xffffa0a8.toInt() else if (danger) 0xff8e2031.toInt() else if (primary) onAccent() else ink
        val item = text(label, 14f, textColor, true).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = RippleDrawable(ColorStateList.valueOf(blend(fill, textColor, 0.22f)),
                rounded(fill, 18, if (primary) null else borderColor), null)
            isFocusable = true
            setOnClickListener { click() }
            accessibilityDelegate = buttonRole
        }
        body.addView(item, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    }

    fun link(label: String, click: () -> Unit) {
        body.addView(text(label, 13f, secondary, true).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(44)
            isFocusable = true
            setOnClickListener { click() }
            accessibilityDelegate = buttonRole
        }, LinearLayout.LayoutParams(-1, -2))
    }

    fun space(value: Int) {
        body.addView(View(context), LinearLayout.LayoutParams(1, dp(value)))
    }

    fun show() {
        dialog.show()
        val width = (context.resources.displayMetrics.widthPixels - dp(32)).coerceIn(dp(180), dp(400))
        dialog.window?.setLayout(width, -2)
    }

    fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).roundToInt()

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun onAccent(): Int {
        val light = 0.2126f * Color.red(tint) + 0.7152f * Color.green(tint) + 0.0722f * Color.blue(tint)
        return if (light > 145) Color.BLACK else Color.WHITE
    }

    private fun rounded(color: Int, radius: Int, border: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (border != null) setStroke(dp(1), border)
    }

    private fun blend(a: Int, b: Int, weight: Float): Int = Color.rgb(
        (Color.red(a) * (1f - weight) + Color.red(b) * weight).roundToInt(),
        (Color.green(a) * (1f - weight) + Color.green(b) * weight).roundToInt(),
        (Color.blue(a) * (1f - weight) + Color.blue(b) * weight).roundToInt(),
    )

    private val buttonRole = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = "android.widget.Button"
        }
    }
}
