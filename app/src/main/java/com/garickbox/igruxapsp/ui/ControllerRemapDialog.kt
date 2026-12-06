package com.garickbox.igruxapsp.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.garickbox.igruxapsp.core.GamepadButtonSpec
import com.garickbox.igruxapsp.core.HardwareControllerConfig

object ControllerRemapDialog {

    fun show(context: Context) {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        var waitingSpec: GamepadButtonSpec? = null
        val rowValueViews = mutableMapOf<String, TextView>()

        lateinit var statusText: TextView

        fun refreshValues() {
            for (spec in HardwareControllerConfig.specs()) {
                val bound = HardwareControllerConfig.getBoundKeyCode(context, spec)
                val v = rowValueViews[spec.prefKey] ?: continue
                if (waitingSpec?.prefKey == spec.prefKey) {
                    v.text = "Нажмите кнопку..."
                    v.setTextColor(Color.parseColor(UiKit.AMBER))
                } else {
                    v.text = HardwareControllerConfig.keyCodeLabel(bound)
                    v.setTextColor(Color.parseColor(UiKit.EMERALD))
                }
            }
            val gpName = HardwareControllerConfig.getPrimaryGamepadName()
            statusText.text = if (gpName != null) {
                "Подключён: $gpName · стики L/R и L2/R2 работают автоматически"
            } else {
                "Подключите DualSense / DualShock / Xbox / BT геймпад"
            }
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.makeCardDrawable(
                context,
                accentHex = UiKit.PS_BLUE,
                fillHex = UiKit.SURFACE_PANEL,
                strokeHex = UiKit.BORDER_ACTIVE,
                radiusDp = 10
            )
            setPadding(UiKit.dp(context, 16), UiKit.dp(context, 14), UiKit.dp(context, 16), UiKit.dp(context, 14))
        }

        root.addView(TextView(context).apply {
            text = "Настройка кнопок PS1 DualShock"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(UiKit.TEXT_MAIN))
        })

        statusText = TextView(context).apply {
            textSize = 11f
            setTextColor(Color.parseColor(UiKit.TEXT_MUTED))
            setPadding(0, UiKit.dp(context, 3), 0, UiKit.dp(context, 10))
        }
        root.addView(statusText)

        val listCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(context).apply {
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            addView(listCol)
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val gap = UiKit.dp(context, 6)
        var firstRow: View? = null
        for (spec in HardwareControllerConfig.specs()) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                isFocusable = true
                isClickable = true
                background = UiKit.makeKeyDrawable(context)
                setPadding(UiKit.dp(context, 12), UiKit.dp(context, 10), UiKit.dp(context, 12), UiKit.dp(context, 10))
                setOnClickListener {
                    waitingSpec = spec
                    refreshValues()
                }
            }
            row.addView(TextView(context).apply {
                text = spec.label
                textSize = 13f
                setTextColor(Color.parseColor(UiKit.TEXT_MAIN))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val valView = TextView(context).apply {
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
            }
            rowValueViews[spec.prefKey] = valView
            row.addView(valView)

            if (firstRow == null) firstRow = row
            listCol.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = gap
                }
            )
        }

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, UiKit.dp(context, 8), 0, 0)
        }
        btnRow.addView(
            UiKit.makeHardwareButton(context, "Сбросить", fillHex = UiKit.SURFACE_KEY_ALT, textHex = UiKit.TEXT_MUTED, textSizeSp = 12f).apply {
                setOnClickListener {
                    waitingSpec = null
                    HardwareControllerConfig.resetBindings(context)
                    refreshValues()
                    Toast.makeText(context, "Раскладка сброшена", Toast.LENGTH_SHORT).show()
                }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = UiKit.dp(context, 8) }
        )
        btnRow.addView(
            UiKit.makeHardwareButton(context, "Готово", fillHex = "#1E293B", strokeHex = UiKit.PS_BLUE, textSizeSp = 12f).apply {
                setOnClickListener { dialog.dismiss() }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(btnRow)

        dialog.setOnKeyListener { _, keyCode, event ->
            val target = waitingSpec ?: return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (keyCode == KeyEvent.KEYCODE_BACK) {
                    waitingSpec = null
                    refreshValues()
                    return@setOnKeyListener true
                }
                HardwareControllerConfig.saveBinding(context, target, keyCode)
                waitingSpec = null
                refreshValues()
                return@setOnKeyListener true
            }
            false
        }

        refreshValues()
        dialog.setContentView(root)
        val dm = context.resources.displayMetrics
        dialog.window?.setLayout(
            (dm.widthPixels * 0.88f).toInt().coerceAtMost(UiKit.dp(context, 520)),
            (dm.heightPixels * 0.84f).toInt().coerceAtMost(UiKit.dp(context, 580))
        )
        dialog.show()
        firstRow?.let { v -> v.post { v.requestFocus() } }
    }
}
