package com.garickbox.igruxapsp.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.widget.TextView

object UiKit {
    const val BG_CHASSIS = "#080A10"
    const val SURFACE_PANEL = "#121623"
    const val SURFACE_KEY = "#181E30"
    const val SURFACE_KEY_ALT = "#0F131E"
    const val BORDER_SUBTLE = "#242C42"
    const val BORDER_ACTIVE = "#3E4C73"
    const val TEXT_MAIN = "#F1F5F9"
    const val TEXT_MUTED = "#8E99AD"

    const val PS_BLUE = "#3B82F6"
    const val PS_INDIGO = "#4F46E5"
    const val CORAL_RED = "#EF4444"
    const val AMBER = "#F59E0B"
    const val EMERALD = "#10B981"

    fun dp(ctx: Context, value: Int): Int = (value * ctx.resources.displayMetrics.density).toInt()

    fun makeKeyDrawable(
        ctx: Context,
        fillHex: String = SURFACE_KEY,
        strokeHex: String = BORDER_SUBTLE,
        radiusDp: Int = 7,
        strokeDp: Int = 1,
        rippleHex: String = "#33FFFFFF"
    ): RippleDrawable {
        val base = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(dp(ctx, strokeDp).coerceAtLeast(1), Color.parseColor(strokeHex))
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, radiusDp).toFloat()
            setColor(Color.parseColor("#232E4A"))
            setStroke(dp(ctx, 2).coerceAtLeast(2), Color.parseColor(AMBER))
        }
        val states = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), base)
        }
        return RippleDrawable(ColorStateList.valueOf(Color.parseColor(rippleHex)), states, null)
    }

    fun makeCardDrawable(
        ctx: Context,
        accentHex: String? = null,
        fillHex: String = SURFACE_PANEL,
        strokeHex: String = BORDER_SUBTLE,
        radiusDp: Int = 9
    ): LayerDrawable {
        val outer = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(dp(ctx, 1).coerceAtLeast(1), Color.parseColor(strokeHex))
        }
        if (accentHex == null) return LayerDrawable(arrayOf(outer))
        val strip = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(
                dp(ctx, radiusDp).toFloat(), dp(ctx, radiusDp).toFloat(),
                0f, 0f,
                0f, 0f,
                dp(ctx, radiusDp).toFloat(), dp(ctx, radiusDp).toFloat()
            )
            setColor(Color.parseColor(accentHex))
        }
        val layers = LayerDrawable(arrayOf(outer, strip))
        layers.setLayerInset(1, 0, dp(ctx, 1), 0, dp(ctx, 1))
        layers.setLayerWidth(1, dp(ctx, 3))
        layers.setLayerGravity(1, Gravity.START or Gravity.FILL_VERTICAL)
        return layers
    }

    fun makeHardwareButton(
        ctx: Context,
        label: String,
        fillHex: String = SURFACE_KEY,
        strokeHex: String = BORDER_SUBTLE,
        textHex: String = TEXT_MAIN,
        textSizeSp: Float = 13f,
        bold: Boolean = true,
        radiusDp: Int = 7,
        padH: Int = 12,
        padV: Int = 9
    ): TextView {
        return TextView(ctx).apply {
            text = label
            textSize = textSizeSp
            setTextColor(Color.parseColor(textHex))
            if (bold) setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            isSingleLine = true
            isClickable = true
            isFocusable = true
            background = makeKeyDrawable(ctx, fillHex, strokeHex, radiusDp)
            setPadding(dp(ctx, padH), dp(ctx, padV), dp(ctx, padH), dp(ctx, padV))
        }
    }

    fun styleHardwareButton(
        btn: TextView,
        selected: Boolean,
        accentFill: String,
        accentStroke: String,
        accentText: String = TEXT_MAIN,
        idleFill: String = SURFACE_KEY_ALT,
        idleStroke: String = BORDER_SUBTLE,
        idleText: String = TEXT_MUTED,
        radiusDp: Int = 7
    ) {
        btn.background = makeKeyDrawable(
            ctx = btn.context,
            fillHex = if (selected) accentFill else idleFill,
            strokeHex = if (selected) accentStroke else idleStroke,
            radiusDp = radiusDp
        )
        btn.setTextColor(Color.parseColor(if (selected) accentText else idleText))
    }
}
