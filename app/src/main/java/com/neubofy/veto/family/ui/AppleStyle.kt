package com.neubofy.veto.family.ui

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Shared Apple HIG design tokens & programmatic view helpers (Inset Grouped light style).
 * Avoids OEM theme tinting issues by explicitly assigning GradientDrawable backgrounds
 * and setting backgroundTintList = null.
 */
object AppleStyle {
    val BG_GROUPED: Int = Color.parseColor("#F2F2F7")
    val CARD_BG: Int = Color.parseColor("#FFFFFF")
    val BLUE: Int = Color.parseColor("#007AFF")
    val BLUE_DARK_BG: Int = Color.parseColor("#0A84FF")
    val BLUE_TEXT: Int = Color.parseColor("#0062CE") // 4.5:1+ on tinted/light surfaces
    val RED: Int = Color.parseColor("#FF3B30")
    val RED_TEXT: Int = Color.parseColor("#D70015")
    val GREEN: Int = Color.parseColor("#34C759")
    val GREEN_DARK: Int = Color.parseColor("#30D158")
    val GREEN_TEXT: Int = Color.parseColor("#1D7A3E")
    val ORANGE: Int = Color.parseColor("#FF9500")
    val ORANGE_TEXT: Int = Color.parseColor("#B25000")
    val LABEL: Int = Color.parseColor("#1C1C1E")
    val LABEL_SECONDARY: Int = Color.parseColor("#6C6C70")
    val LABEL_TERTIARY: Int = Color.parseColor("#8E8E93")
    val SEPARATOR: Int = Color.parseColor("#E5E5EA")
    val BORDER: Int = Color.parseColor("#D1D1D6")
    val CONTROL_GRAY: Int = Color.parseColor("#E5E5EA")
    val TINT_BLUE_BG: Int = Color.parseColor("#EAF3FF")
    val TINT_RED_BG: Int = Color.parseColor("#FFECEB")
    val TINT_GREEN_BG: Int = Color.parseColor("#E5F8EC")
    val TINT_ORANGE_BG: Int = Color.parseColor("#FFF3E0")

    val MEDIUM_TYPEFACE: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density + 0.5f).toInt()

    fun roundRect(
        context: Context,
        bgColor: Int,
        radiusDp: Float,
        strokeColor: Int? = null,
        strokeWidthDp: Int = 1
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(bgColor)
        cornerRadius = radiusDp * context.resources.displayMetrics.density
        if (strokeColor != null) setStroke(dp(context, strokeWidthDp), strokeColor)
    }

    fun circleDrawable(context: Context, bgColor: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(bgColor)
        }

    enum class BtnStyle { PRIMARY, DANGER, SUCCESS, WARNING, NEUTRAL, TINTED_BLUE, TINTED_RED, TINTED_GREEN, TINTED_ORANGE, DARK_CARD }

    fun styleButton(b: Button, style: BtnStyle) {
        val ctx = b.context
        val bg: Int
        val fg: Int
        when (style) {
            BtnStyle.PRIMARY -> { bg = BLUE; fg = Color.WHITE }
            BtnStyle.DANGER -> { bg = RED; fg = Color.WHITE }
            BtnStyle.SUCCESS -> { bg = GREEN; fg = Color.WHITE }
            BtnStyle.WARNING -> { bg = ORANGE; fg = Color.WHITE }
            BtnStyle.NEUTRAL -> { bg = CONTROL_GRAY; fg = LABEL }
            BtnStyle.TINTED_BLUE -> { bg = TINT_BLUE_BG; fg = BLUE_TEXT }
            BtnStyle.TINTED_RED -> { bg = TINT_RED_BG; fg = RED_TEXT }
            BtnStyle.TINTED_GREEN -> { bg = TINT_GREEN_BG; fg = GREEN_TEXT }
            BtnStyle.TINTED_ORANGE -> { bg = TINT_ORANGE_BG; fg = ORANGE_TEXT }
            BtnStyle.DARK_CARD -> { bg = Color.parseColor("#2C2C2E"); fg = Color.WHITE }
        }
        b.backgroundTintList = null
        b.background = roundRect(ctx, bg, 12f)
        b.setTextColor(fg)
        b.textSize = 14f
        b.typeface = MEDIUM_TYPEFACE
        b.gravity = Gravity.CENTER
        b.minHeight = dp(ctx, 48)
        b.minimumHeight = dp(ctx, 48)
        b.minWidth = dp(ctx, 132)
        b.minimumWidth = dp(ctx, 132)
        b.maxLines = 2
        b.ellipsize = null
        b.isAllCaps = false
        b.setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8))
        b.elevation = 0f
        b.stateListAnimator = null
        b.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().alpha(0.72f).scaleX(0.975f).scaleY(0.975f).setDuration(100).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(120).start()
            }
            false
        }
    }

    fun makeButton(context: Context, label: String, style: BtnStyle, onClick: () -> Unit): Button {
        val b = Button(context)
        b.text = label
        styleButton(b, style)
        b.setOnClickListener { onClick() }
        return b
    }

    fun makeInput(context: Context, hint: String, value: String = "", numeric: Boolean = false, password: Boolean = false): EditText {
        val e = EditText(context)
        e.hint = hint
        e.setText(value)
        e.textSize = 14f
        e.setTextColor(LABEL)
        e.setHintTextColor(LABEL_TERTIARY)
        e.backgroundTintList = null
        e.background = roundRect(context, BG_GROUPED, 10f, BORDER, 1)
        e.minHeight = dp(context, 44)
        e.minimumHeight = dp(context, 44)
        if (numeric) {
            e.inputType = InputType.TYPE_CLASS_NUMBER
        } else if (password) {
            e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        e.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        e.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(context, 4)
            bottomMargin = dp(context, 8)
        }
        return e
    }

    fun makeCheckBox(context: Context, label: String, checked: Boolean): CheckBox {
        return CheckBox(context).apply {
            text = label
            isChecked = checked
            textSize = 14f
            setTextColor(LABEL)
            buttonTintList = ColorStateList.valueOf(BLUE)
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(context, 44)
            setPadding(0, dp(context, 4), 0, dp(context, 4))
        }
    }

    fun makeBadge(context: Context, text: String, bgColor: Int, fgColor: Int, bold: Boolean = true): TextView {
        return TextView(context).apply {
            this.text = text
            textSize = 12f
            setTextColor(fgColor)
            if (bold) typeface = MEDIUM_TYPEFACE
            gravity = Gravity.CENTER
            background = roundRect(context, bgColor, 20f)
            setPadding(dp(context, 10), dp(context, 4), dp(context, 10), dp(context, 4))
        }
    }

    fun makeCard(context: Context, bottomMarginDp: Int = 12): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(context, CARD_BG, 16f)
            setPadding(dp(context, 16), dp(context, 16), dp(context, 16), dp(context, 16))
            elevation = dp(context, 1).toFloat()
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.setMargins(dp(context, 16), 0, dp(context, 16), dp(context, bottomMarginDp))
            layoutParams = lp
        }
    }

    fun makeSeparator(context: Context): View {
        return View(context).apply {
            setBackgroundColor(SEPARATOR)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 1)).apply {
                topMargin = dp(context, 8)
                bottomMargin = dp(context, 8)
            }
        }
    }

    fun appleDialogBuilder(context: Context): AlertDialog.Builder =
        AlertDialog.Builder(context, android.R.style.Theme_Material_Light_Dialog_Alert)

    /** Call right after dialog.show() so framework buttons & window match Apple light palette. */
    fun styleDialog(dialog: AlertDialog, positiveColor: Int = BLUE) {
        try {
            dialog.window?.setBackgroundDrawable(roundRect(dialog.context, CARD_BG, 20f))
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(positiveColor)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(LABEL_SECONDARY)
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(BLUE)
        } catch (_: Exception) {}
    }
}

/**
 * Flow container: 2 columns by default, long-label buttons (or MATCH_PARENT children)
 * automatically span a full row. Never truncates button labels with ellipses.
 */
class AppleFlowLayout(context: Context) : ViewGroup(context) {
    private val hGap = AppleStyle.dp(context, 8)
    private val vGap = AppleStyle.dp(context, 8)

    override fun generateDefaultLayoutParams(): LayoutParams =
        LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)

    private fun isFullWidth(c: View): Boolean =
        c.layoutParams.width == LayoutParams.MATCH_PARENT

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val avail = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val halfW = (avail - hGap) / 2
        var x = 0
        var y = 0
        var rowH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            measureChild(c, MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            val full = isFullWidth(c) || c.measuredWidth > halfW + hGap / 2
            val cw = if (full) avail else halfW
            measureChild(c, MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            if (x > 0 && x + cw > avail) {
                y += rowH + vGap
                x = 0
                rowH = 0
            }
            x += cw + hGap
            if (c.measuredHeight > rowH) rowH = c.measuredHeight
        }
        val h = y + rowH + paddingTop + paddingBottom
        setMeasuredDimension(resolveSize(avail + paddingLeft + paddingRight, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val avail = r - l - paddingLeft - paddingRight
        var x = paddingLeft
        var y = paddingTop
        var rowH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            val cw = c.measuredWidth
            if (x > paddingLeft && (x - paddingLeft) + cw > avail) {
                y += rowH + vGap
                x = paddingLeft
                rowH = 0
            }
            c.layout(x, y, x + cw, y + c.measuredHeight)
            x += cw + hGap
            if (c.measuredHeight > rowH) rowH = c.measuredHeight
        }
    }
}
