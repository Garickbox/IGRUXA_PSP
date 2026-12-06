package com.garickbox.igruxapsp.core

import android.view.KeyEvent

enum class ConsoleSystem(
    val id: String,
    val displayName: String,
    val shortBadge: String,
    val coreSoName: String,
    val extensions: Set<String>
) {
    PS1(
        id = "ps1",
        displayName = "PlayStation 1 (PSX)",
        shortBadge = "PS1",
        coreSoName = "libpcsx_rearmed.so",
        extensions = setOf("chd", "pbp", "cue", "bin", "iso", "img", "ccd", "mdf", "toc", "m3u", "exe")
    );

    companion object {
        fun fromId(id: String?): ConsoleSystem = PS1

        fun detectByExtension(fileName: String): ConsoleSystem? {
            val ext = fileName.substringAfterLast('.', "").lowercase()
            return if (ext in PS1.extensions) PS1 else null
        }
    }
}

object PadButtons {
    const val BIT_UP = 1 shl 0
    const val BIT_DOWN = 1 shl 1
    const val BIT_LEFT = 1 shl 2
    const val BIT_RIGHT = 1 shl 3
    const val BIT_CROSS = 1 shl 4
    const val BIT_CIRCLE = 1 shl 5
    const val BIT_SQUARE = 1 shl 6
    const val BIT_TRIANGLE = 1 shl 7
    const val BIT_L1 = 1 shl 8
    const val BIT_R1 = 1 shl 9
    const val BIT_L2 = 1 shl 10
    const val BIT_R2 = 1 shl 11
    const val BIT_SELECT = 1 shl 12
    const val BIT_START = 1 shl 13
    const val BIT_L3 = 1 shl 14
    const val BIT_R3 = 1 shl 15

    const val RETRO_DEVICE_PS1_DIGITAL = 1
    const val RETRO_DEVICE_PS1_ANALOG = 261
    const val RETRO_DEVICE_PS1_DUALSHOCK = 517

    val ALL_BITS: List<Pair<Int, Int>> = listOf(
        BIT_UP to KeyEvent.KEYCODE_DPAD_UP,
        BIT_DOWN to KeyEvent.KEYCODE_DPAD_DOWN,
        BIT_LEFT to KeyEvent.KEYCODE_DPAD_LEFT,
        BIT_RIGHT to KeyEvent.KEYCODE_DPAD_RIGHT,
        BIT_CROSS to KeyEvent.KEYCODE_BUTTON_B,
        BIT_CIRCLE to KeyEvent.KEYCODE_BUTTON_A,
        BIT_SQUARE to KeyEvent.KEYCODE_BUTTON_Y,
        BIT_TRIANGLE to KeyEvent.KEYCODE_BUTTON_X,
        BIT_L1 to KeyEvent.KEYCODE_BUTTON_L1,
        BIT_R1 to KeyEvent.KEYCODE_BUTTON_R1,
        BIT_L2 to KeyEvent.KEYCODE_BUTTON_L2,
        BIT_R2 to KeyEvent.KEYCODE_BUTTON_R2,
        BIT_SELECT to KeyEvent.KEYCODE_BUTTON_SELECT,
        BIT_START to KeyEvent.KEYCODE_BUTTON_START,
        BIT_L3 to KeyEvent.KEYCODE_BUTTON_THUMBL,
        BIT_R3 to KeyEvent.KEYCODE_BUTTON_THUMBR
    )
}
