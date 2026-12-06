package com.garickbox.igruxapsp.core

import android.content.Context
import android.view.InputDevice
import android.view.KeyEvent

data class GamepadButtonSpec(
    val prefKey: String,
    val label: String,
    val targetRetroKey: Int,
    val defaultAndroidKeys: List<Int>
)

object HardwareControllerConfig {

    private const val PREFS_NAME = "igruxa_psp_controller_map"
    const val KEY_MENU_ACTION = -9999

    val MENU_SPEC = GamepadButtonSpec(
        prefKey = "MENU",
        label = "Меню паузы (Save / Шейдер / Диск)",
        targetRetroKey = KEY_MENU_ACTION,
        defaultAndroidKeys = listOf(KeyEvent.KEYCODE_BUTTON_MODE)
    )

    val PS1_BUTTON_SPECS: List<GamepadButtonSpec> = listOf(
        GamepadButtonSpec("CROSS", "✕ Cross (Подтвердить / Прыжок)", KeyEvent.KEYCODE_BUTTON_B, listOf(KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)),
        GamepadButtonSpec("CIRCLE", "○ Circle (Отмена / Назад)", KeyEvent.KEYCODE_BUTTON_A, listOf(KeyEvent.KEYCODE_BUTTON_A)),
        GamepadButtonSpec("TRIANGLE", "△ Triangle", KeyEvent.KEYCODE_BUTTON_X, listOf(KeyEvent.KEYCODE_BUTTON_X)),
        GamepadButtonSpec("SQUARE", "□ Square", KeyEvent.KEYCODE_BUTTON_Y, listOf(KeyEvent.KEYCODE_BUTTON_Y)),
        GamepadButtonSpec("L1", "L1 (Левый бампер)", KeyEvent.KEYCODE_BUTTON_L1, listOf(KeyEvent.KEYCODE_BUTTON_L1)),
        GamepadButtonSpec("R1", "R1 (Правый бампер)", KeyEvent.KEYCODE_BUTTON_R1, listOf(KeyEvent.KEYCODE_BUTTON_R1)),
        GamepadButtonSpec("L2", "L2 (Левый триггер)", KeyEvent.KEYCODE_BUTTON_L2, listOf(KeyEvent.KEYCODE_BUTTON_L2)),
        GamepadButtonSpec("R2", "R2 (Правый триггер)", KeyEvent.KEYCODE_BUTTON_R2, listOf(KeyEvent.KEYCODE_BUTTON_R2)),
        GamepadButtonSpec("L3", "L3 (Нажатие левого стика)", KeyEvent.KEYCODE_BUTTON_THUMBL, listOf(KeyEvent.KEYCODE_BUTTON_THUMBL)),
        GamepadButtonSpec("R3", "R3 (Нажатие правого стика)", KeyEvent.KEYCODE_BUTTON_THUMBR, listOf(KeyEvent.KEYCODE_BUTTON_THUMBR)),
        GamepadButtonSpec("START", "START", KeyEvent.KEYCODE_BUTTON_START, listOf(KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MENU)),
        GamepadButtonSpec("SELECT", "SELECT", KeyEvent.KEYCODE_BUTTON_SELECT, listOf(KeyEvent.KEYCODE_BUTTON_SELECT)),
        GamepadButtonSpec("UP", "Вверх (D-Pad)", KeyEvent.KEYCODE_DPAD_UP, listOf(KeyEvent.KEYCODE_DPAD_UP)),
        GamepadButtonSpec("DOWN", "Вниз (D-Pad)", KeyEvent.KEYCODE_DPAD_DOWN, listOf(KeyEvent.KEYCODE_DPAD_DOWN)),
        GamepadButtonSpec("LEFT", "Влево (D-Pad)", KeyEvent.KEYCODE_DPAD_LEFT, listOf(KeyEvent.KEYCODE_DPAD_LEFT)),
        GamepadButtonSpec("RIGHT", "Вправо (D-Pad)", KeyEvent.KEYCODE_DPAD_RIGHT, listOf(KeyEvent.KEYCODE_DPAD_RIGHT)),
        MENU_SPEC
    )

    fun specs(): List<GamepadButtonSpec> = PS1_BUTTON_SPECS

    fun isRealGamepadEvent(event: KeyEvent): Boolean {
        val dev = event.device
        if (dev != null && dev.isVirtual) return false
        val src = event.source
        if ((src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD) return true
        if ((src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) return true
        return event.keyCode in setOf(
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B,
            KeyEvent.KEYCODE_BUTTON_C, KeyEvent.KEYCODE_BUTTON_X,
            KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_Z,
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1,
            KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2,
            KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_SELECT,
            KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.KEYCODE_BUTTON_THUMBL,
            KeyEvent.KEYCODE_BUTTON_THUMBR
        )
    }

    fun resolvePort(event: KeyEvent?): Int {
        val dev = event?.device ?: return 0
        if (!isRealGamepadEvent(event)) return 0
        val ids = InputDevice.getDeviceIds()
        val realGamepads = ids.map { InputDevice.getDevice(it) }
            .filterNotNull()
            .filter {
                !it.isVirtual &&
                    ((it.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                        (it.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK)
            }
            .sortedBy { it.id }
        val idx = realGamepads.indexOfFirst { it.id == dev.id }
        return if (idx in 0..1) idx else 0
    }

    fun countConnectedGamepads(): Int {
        return InputDevice.getDeviceIds().map { InputDevice.getDevice(it) }.filterNotNull().count {
            !it.isVirtual &&
                ((it.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                    (it.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK)
        }
    }

    fun getPrimaryGamepadName(): String? {
        return InputDevice.getDeviceIds().map { InputDevice.getDevice(it) }.filterNotNull().firstOrNull {
            !it.isVirtual &&
                ((it.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                    (it.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK)
        }?.name
    }

    fun getBoundKeyCode(context: Context, spec: GamepadButtonSpec): Int? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val key = "ps1_${spec.prefKey}"
        if (!prefs.contains(key)) return spec.defaultAndroidKeys.firstOrNull()
        val stored = prefs.getInt(key, -1)
        return if (stored > 0) stored else null
    }

    fun saveBinding(context: Context, spec: GamepadButtonSpec, keyCode: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt("ps1_${spec.prefKey}", keyCode).apply()
    }

    fun resetBindings(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }

    fun resolveKey(context: Context, androidKeyCode: Int, scanCode: Int = 0): Int? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        for (spec in PS1_BUTTON_SPECS) {
            val k = "ps1_${spec.prefKey}"
            if (prefs.contains(k) && prefs.getInt(k, -1) == androidKeyCode) {
                return spec.targetRetroKey
            }
        }
        return when (androidKeyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> KeyEvent.KEYCODE_DPAD_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
            KeyEvent.KEYCODE_BUTTON_A -> KeyEvent.KEYCODE_BUTTON_B
            KeyEvent.KEYCODE_BUTTON_B -> KeyEvent.KEYCODE_BUTTON_A
            KeyEvent.KEYCODE_BUTTON_X -> KeyEvent.KEYCODE_BUTTON_Y
            KeyEvent.KEYCODE_BUTTON_Y -> KeyEvent.KEYCODE_BUTTON_X
            KeyEvent.KEYCODE_BUTTON_L1 -> KeyEvent.KEYCODE_BUTTON_L1
            KeyEvent.KEYCODE_BUTTON_R1 -> KeyEvent.KEYCODE_BUTTON_R1
            KeyEvent.KEYCODE_BUTTON_L2 -> KeyEvent.KEYCODE_BUTTON_L2
            KeyEvent.KEYCODE_BUTTON_R2 -> KeyEvent.KEYCODE_BUTTON_R2
            KeyEvent.KEYCODE_BUTTON_THUMBL -> KeyEvent.KEYCODE_BUTTON_THUMBL
            KeyEvent.KEYCODE_BUTTON_THUMBR -> KeyEvent.KEYCODE_BUTTON_THUMBR
            KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MENU -> KeyEvent.KEYCODE_BUTTON_START
            KeyEvent.KEYCODE_BUTTON_SELECT -> KeyEvent.KEYCODE_BUTTON_SELECT
            KeyEvent.KEYCODE_BUTTON_MODE -> KEY_MENU_ACTION
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> KeyEvent.KEYCODE_BUTTON_B
            else -> when (scanCode) {
                304 -> KeyEvent.KEYCODE_BUTTON_B
                305 -> KeyEvent.KEYCODE_BUTTON_A
                307 -> KeyEvent.KEYCODE_BUTTON_X
                308 -> KeyEvent.KEYCODE_BUTTON_Y
                310 -> KeyEvent.KEYCODE_BUTTON_L1
                311 -> KeyEvent.KEYCODE_BUTTON_R1
                312 -> KeyEvent.KEYCODE_BUTTON_L2
                313 -> KeyEvent.KEYCODE_BUTTON_R2
                314 -> KeyEvent.KEYCODE_BUTTON_SELECT
                315 -> KeyEvent.KEYCODE_BUTTON_START
                316 -> KEY_MENU_ACTION
                317 -> KeyEvent.KEYCODE_BUTTON_THUMBL
                318 -> KeyEvent.KEYCODE_BUTTON_THUMBR
                else -> null
            }
        }
    }

    fun keyCodeLabel(keyCode: Int?): String {
        if (keyCode == null || keyCode <= 0) return "—"
        return when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> "A / Cross"
            KeyEvent.KEYCODE_BUTTON_B -> "B / Circle"
            KeyEvent.KEYCODE_BUTTON_X -> "X / Square"
            KeyEvent.KEYCODE_BUTTON_Y -> "Y / Triangle"
            KeyEvent.KEYCODE_BUTTON_L1 -> "L1"
            KeyEvent.KEYCODE_BUTTON_R1 -> "R1"
            KeyEvent.KEYCODE_BUTTON_L2 -> "L2"
            KeyEvent.KEYCODE_BUTTON_R2 -> "R2"
            KeyEvent.KEYCODE_BUTTON_THUMBL -> "L3"
            KeyEvent.KEYCODE_BUTTON_THUMBR -> "R3"
            KeyEvent.KEYCODE_BUTTON_START -> "START"
            KeyEvent.KEYCODE_BUTTON_SELECT -> "SELECT"
            KeyEvent.KEYCODE_BUTTON_MODE -> "PS / HOME"
            KeyEvent.KEYCODE_DPAD_UP -> "UP"
            KeyEvent.KEYCODE_DPAD_DOWN -> "DOWN"
            KeyEvent.KEYCODE_DPAD_LEFT -> "LEFT"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "RIGHT"
            KeyEvent.KEYCODE_DPAD_CENTER -> "OK / CENTER"
            else -> KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")
        }
    }
}
