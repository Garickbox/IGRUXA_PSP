package com.garickbox.igruxapsp.ui

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.garickbox.igruxapsp.core.BiosManager
import com.garickbox.igruxapsp.core.HardwareControllerConfig
import com.garickbox.igruxapsp.core.PadButtons
import com.garickbox.igruxapsp.rom.RomEntry
import com.garickbox.igruxapsp.rom.RomRepository
import com.swordfish.libretrodroid.GLRetroView
import com.swordfish.libretrodroid.GLRetroViewData
import com.swordfish.libretrodroid.ShaderConfig
import com.swordfish.libretrodroid.Variable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

enum class ShaderPreset(
    val id: String,
    val neon2x: Boolean,
    val label: String,
    val description: String
) {
    NEON_2X_SHARP(
        id = "neon2x_sharp",
        neon2x = true,
        label = "HD 2× NEON + Чёткий вывод (Рекомендуется)",
        description = "Нативное удвоение 3D-разрешения PS1 в ядре без нагрузки на GPU (60 FPS даже на ТВ)"
    ),
    NEON_2X_CUT3(
        id = "neon2x_cut3",
        neon2x = true,
        label = "Ultra HD: 2× NEON + CUT3 (Смартфон)",
        description = "Удвоенное 3D-разрешение + сглаживание краёв текстур и 2D-спрайтов"
    ),
    CRT(
        id = "crt",
        neon2x = false,
        label = "Кинескоп PS1 90-х (CRT)",
        description = "Классическое 1× разрешение с мягкими линиями ЭЛТ-телевизора"
    ),
    SHARP(
        id = "sharp",
        neon2x = false,
        label = "Оригинал PS1 1× (Sharp)",
        description = "Аутентичный чёткий вывод 320×240 без улучшений"
    ),
    DEFAULT(
        id = "default",
        neon2x = true,
        label = "Мягкое 2× (Bilinear)",
        description = "2× NEON с классической мягкой фильтрацией"
    );

    fun toConfig(): ShaderConfig = when (this) {
        NEON_2X_SHARP -> ShaderConfig.Sharp
        NEON_2X_CUT3 -> ShaderConfig.CUT3()
        CRT -> ShaderConfig.CRT
        SHARP -> ShaderConfig.Sharp
        DEFAULT -> ShaderConfig.Default
    }

    companion object {
        fun forDevice(isTv: Boolean): List<ShaderPreset> = if (isTv) {
            listOf(NEON_2X_SHARP, DEFAULT, CRT, SHARP)
        } else {
            entries
        }

        fun fromId(id: String?, fallback: ShaderPreset = NEON_2X_SHARP): ShaderPreset {
            return entries.firstOrNull { it.id == id } ?: fallback
        }
    }
}

enum class TvRenderScale(
    val id: String,
    val maxHeight: Int,
    val shortLabel: String
) {
    NATIVE("native", 0, "Авто (Полный)"),
    P720("720p", 720, "720p (Для 4K ТВ)");

    fun next(): TvRenderScale = if (this == NATIVE) P720 else NATIVE

    companion object {
        fun fromId(id: String?, fallback: TvRenderScale = NATIVE): TvRenderScale =
            entries.firstOrNull { it.id == id } ?: fallback
    }
}

object RetroHostHelper {

    fun isTelevisionDevice(context: Context): Boolean {
        val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        if (uiMode == Configuration.UI_MODE_TYPE_TELEVISION) return true
        return !context.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
    }

    fun getGlesVersion(context: Context): Int {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val ver = am?.deviceConfigurationInfo?.reqGlEsVersion ?: 0x20000
        return if (ver >= 0x30000) 3 else 2
    }

    fun buildRetroViewData(
        context: Context,
        repo: RomRepository,
        rom: RomEntry,
        shaderPreset: ShaderPreset,
        rumbleEnabled: Boolean = true
    ): GLRetroViewData {
        BiosManager.ensureBiosReady(context)
        val sramFile = repo.getSramFile(rom.id)
        val savedSram = if (sramFile.exists()) runCatching { sramFile.readBytes() }.getOrNull() else null
        val preferHle = BiosManager.getPreferHle(context)

        val variables = arrayOf(
            Variable("pcsx_rearmed_bios", if (preferHle) "hle" else "auto"),
            Variable("pcsx_rearmed_region", "auto"),
            Variable("pcsx_rearmed_drc", "enabled"),
            Variable("pcsx_rearmed_neon_enhancement_enable", if (shaderPreset.neon2x) "enabled" else "disabled"),
            Variable("pcsx_rearmed_neon_enhancement_no_main", "disabled"),
            Variable("pcsx_rearmed_neon_enhancement_tex_adj", "enabled"),
            Variable("pcsx_rearmed_memcard1", "libretro"),
            Variable("pcsx_rearmed_dithering", "enabled"),
            Variable("pcsx_rearmed_cd_readahead", "8"),
            Variable("pcsx_rearmed_vibration", "enabled"),
            Variable("pcsx_rearmed_spu_reverb", "enabled"),
            Variable("pcsx_rearmed_spu_interpolation", "gaussian"),
            Variable("pcsx_rearmed_show_bios_bootlogo", "disabled")
        )

        return GLRetroViewData(context).apply {
            coreFilePath = rom.system.coreSoName
            gameFilePath = rom.filePath
            systemDirectory = repo.getSystemDirectory().absolutePath
            savesDirectory = repo.getSavesDirectory().absolutePath
            saveRAMState = savedSram
            shader = shaderPreset.toConfig()
            this.variables = variables
            preferLowLatencyAudio = true
            rumbleEventsEnabled = rumbleEnabled
        }
    }

    fun createRetroView(
        context: Context,
        repo: RomRepository,
        rom: RomEntry,
        shaderPreset: ShaderPreset,
        dualShockMode: Boolean,
        scope: CoroutineScope
    ): GLRetroView {
        val data = buildRetroViewData(
            context = context,
            repo = repo,
            rom = rom,
            shaderPreset = shaderPreset,
            rumbleEnabled = true
        )

        val retroView = GLRetroView(context, data)
        val controllerType = if (dualShockMode) {
            PadButtons.RETRO_DEVICE_PS1_DUALSHOCK
        } else {
            PadButtons.RETRO_DEVICE_PS1_DIGITAL
        }

        scope.launch {
            retroView.getGLRetroEvents().collectLatest { evt ->
                if (evt is GLRetroView.GLRetroEvents.SurfaceCreated) {
                    surfaceReadyViews[retroView] = true
                    runCatching {
                        retroView.setControllerType(0, controllerType)
                        retroView.setControllerType(1, controllerType)
                    }
                }
            }
        }

        @Suppress("DEPRECATION")
        val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        var lastRumbleAt = 0L
        scope.launch {
            retroView.getRumbleEvents().collectLatest { r ->
                val strength = maxOf(r.strengthStrong, r.strengthWeak)
                val now = System.currentTimeMillis()
                if (strength > 0.15f && now - lastRumbleAt > 80L) {
                    lastRumbleAt = now
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        val amp = (strength * 200).toInt().coerceIn(20, 220)
                        runCatching { vibrator?.vibrate(VibrationEffect.createOneShot(45L, amp)) }
                    }
                }
            }
        }

        return retroView
    }

    fun applyShaderPreset(retroView: GLRetroView?, preset: ShaderPreset) {
        val rv = retroView ?: return
        runCatching {
            rv.updateVariables(
                Variable("pcsx_rearmed_neon_enhancement_enable", if (preset.neon2x) "enabled" else "disabled")
            )
        }
        rv.shader = preset.toConfig()
    }

    fun applyControllerMode(retroView: GLRetroView?, dualShock: Boolean) {
        val rv = retroView ?: return
        val type = if (dualShock) PadButtons.RETRO_DEVICE_PS1_DUALSHOCK else PadButtons.RETRO_DEVICE_PS1_DIGITAL
        runCatching {
            rv.setControllerType(0, type)
            rv.setControllerType(1, type)
        }
    }

    private val appliedSurfaceSizes = java.util.WeakHashMap<GLRetroView, Pair<Int, Int>>()
    private val surfaceReadyViews = java.util.Collections.synchronizedMap(java.util.WeakHashMap<GLRetroView, Boolean>())

    fun attachSurfaceScaleListener(
        retroView: GLRetroView,
        scaleProvider: () -> TvRenderScale?
    ) {
        retroView.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            if (right - left > 0 && bottom - top > 0) {
                applySurfaceResolution(retroView, scaleProvider())
            }
        }
        retroView.post {
            applySurfaceResolution(retroView, scaleProvider())
        }
    }

    fun applySurfaceResolution(retroView: GLRetroView?, scale: TvRenderScale?) {
        val rv = retroView ?: return
        val vw = rv.width
        val vh = rv.height
        if (vw <= 0 || vh <= 0) {
            rv.post { applySurfaceResolution(rv, scale) }
            return
        }
        val (targetW, targetH) = if (scale != null && scale.maxHeight > 0 && vh > scale.maxHeight) {
            val ratio = scale.maxHeight.toFloat() / vh.toFloat()
            (vw * ratio).toInt().coerceAtLeast(320) to scale.maxHeight
        } else {
            vw to vh
        }
        val prev = appliedSurfaceSizes[rv]
        if (prev != null && prev.first == targetW && prev.second == targetH) return
        appliedSurfaceSizes[rv] = targetW to targetH
        runCatching { rv.holder.setFixedSize(targetW, targetH) }
    }

    fun enableImmersiveMode(activity: Activity) {
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        activity.window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    fun saveSramSafely(
        retroView: GLRetroView?,
        repo: RomRepository,
        romId: String,
        useEmulationThread: Boolean = true
    ): Boolean {
        val rv = retroView ?: return false
        if (surfaceReadyViews[rv] != true) return false
        return runCatching {
            val bytes = rv.serializeSRAM(useEmulationThread = useEmulationThread)
            if (bytes.isNotEmpty()) {
                repo.getSramFile(romId).writeBytes(bytes)
                true
            } else {
                false
            }
        }.getOrDefault(false)
    }

    private val triggerL2Pressed = booleanArrayOf(false, false)
    private val triggerR2Pressed = booleanArrayOf(false, false)

    fun handleHardwareKeyEvent(
        context: Context,
        retroView: GLRetroView?,
        event: KeyEvent,
        onPauseCombo: (() -> Unit)? = null
    ): Boolean {
        val rv = retroView ?: return false
        return handleHardwareKeyEventCallback(
            context = context,
            event = event,
            onKey = { action, code, port -> rv.sendKeyEvent(action, code, port) },
            onPauseCombo = onPauseCombo
        )
    }

    fun handleHardwareKeyEventCallback(
        context: Context,
        event: KeyEvent,
        onKey: (action: Int, keyCode: Int, port: Int) -> Unit,
        onPauseCombo: (() -> Unit)? = null
    ): Boolean {
        if (!HardwareControllerConfig.isRealGamepadEvent(event) &&
            event.keyCode !in setOf(
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT
            )
        ) {
            return false
        }
        val port = HardwareControllerConfig.resolvePort(event)
        val resolved = HardwareControllerConfig.resolveKey(context, event.keyCode, event.scanCode)
            ?: return false

        if (resolved == HardwareControllerConfig.KEY_MENU_ACTION) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                onPauseCombo?.invoke()
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            onKey(KeyEvent.ACTION_DOWN, resolved, port)
            return true
        }
        if (event.action == KeyEvent.ACTION_UP) {
            onKey(KeyEvent.ACTION_UP, resolved, port)
            return true
        }
        return event.repeatCount > 0
    }

    fun handleMotionEvent(
        context: Context,
        retroView: GLRetroView?,
        event: MotionEvent,
        dualShockMode: Boolean,
        onPauseCombo: (() -> Unit)? = null
    ): Boolean {
        val rv = retroView ?: return false
        return handleMotionEventCallback(
            context = context,
            event = event,
            dualShockMode = dualShockMode,
            onMotion = { source, x, y, port -> rv.sendMotionEvent(source, x, y, port) },
            onKey = { action, code, port -> rv.sendKeyEvent(action, code, port) },
            onPauseCombo = onPauseCombo
        )
    }

    fun handleMotionEventCallback(
        context: Context,
        event: MotionEvent,
        dualShockMode: Boolean,
        onMotion: (source: Int, x: Float, y: Float, port: Int) -> Unit,
        onKey: (action: Int, keyCode: Int, port: Int) -> Unit,
        onPauseCombo: (() -> Unit)? = null
    ): Boolean {
        if (event.action != MotionEvent.ACTION_MOVE) return false
        val src = event.source
        if ((src and InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK &&
            (src and InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD
        ) {
            return false
        }

        val devId = event.deviceId
        val port = InputDevice.getDeviceIds()
            .map { InputDevice.getDevice(it) }
            .filterNotNull()
            .filter {
                !it.isVirtual &&
                    ((it.sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                        (it.sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK)
            }
            .sortedBy { it.id }
            .indexOfFirst { it.id == devId }
            .let { if (it in 0..1) it else 0 }

        val hatX = deadzone(event.getAxisValue(MotionEvent.AXIS_HAT_X), 0.25f)
        val hatY = deadzone(event.getAxisValue(MotionEvent.AXIS_HAT_Y), 0.25f)
        val lx = deadzone(event.getAxisValue(MotionEvent.AXIS_X), 0.16f)
        val ly = deadzone(event.getAxisValue(MotionEvent.AXIS_Y), 0.16f)

        val rawRx = event.getAxisValue(MotionEvent.AXIS_Z).let {
            if (abs(it) < 0.05f) event.getAxisValue(MotionEvent.AXIS_RX) else it
        }
        val rawRy = event.getAxisValue(MotionEvent.AXIS_RZ).let {
            if (abs(it) < 0.05f) event.getAxisValue(MotionEvent.AXIS_RY) else it
        }
        val rx = deadzone(rawRx, 0.16f)
        val ry = deadzone(rawRy, 0.16f)

        if (dualShockMode) {
            onMotion(GLRetroView.MOTION_SOURCE_DPAD, hatX, hatY, port)
            onMotion(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, lx, ly, port)
            onMotion(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, rx, ry, port)
        } else {
            val dpadX = if (hatX != 0f) hatX else lx
            val dpadY = if (hatY != 0f) hatY else ly
            onMotion(GLRetroView.MOTION_SOURCE_DPAD, dpadX, dpadY, port)
        }

        val l2Val = maxOf(
            event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_BRAKE)
        )
        val r2Val = maxOf(
            event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_GAS)
        )
        syncAnalogTrigger(context, onKey, port, triggerL2Pressed, l2Val > 0.45f, KeyEvent.KEYCODE_BUTTON_L2, onPauseCombo)
        syncAnalogTrigger(context, onKey, port, triggerR2Pressed, r2Val > 0.45f, KeyEvent.KEYCODE_BUTTON_R2, onPauseCombo)
        return hatX != 0f || hatY != 0f || lx != 0f || ly != 0f || rx != 0f || ry != 0f || l2Val > 0.45f || r2Val > 0.45f
    }

    private fun deadzone(v: Float, dz: Float): Float = if (abs(v) < dz) 0f else v.coerceIn(-1f, 1f)

    private fun syncAnalogTrigger(
        context: Context,
        onKey: (action: Int, keyCode: Int, port: Int) -> Unit,
        port: Int,
        stateArr: BooleanArray,
        nowPressed: Boolean,
        androidKeyCode: Int,
        onPauseCombo: (() -> Unit)?
    ) {
        if (port !in 0..1) return
        val wasPressed = stateArr[port]
        if (nowPressed == wasPressed) return
        stateArr[port] = nowPressed
        val resolved = HardwareControllerConfig.resolveKey(context, androidKeyCode, 0) ?: return
        if (resolved == HardwareControllerConfig.KEY_MENU_ACTION) {
            if (nowPressed) onPauseCombo?.invoke()
            return
        }
        onKey(if (nowPressed) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, resolved, port)
    }

    data class DarkMenuOption(
        val label: String,
        val subtitle: String? = null,
        val accentHex: String? = null,
        val selected: Boolean = false,
        val onClick: () -> Unit
    )

    fun showDarkActionDialog(
        context: Context,
        title: String,
        subtitle: String? = null,
        accentHex: String = UiKit.PS_BLUE,
        options: List<DarkMenuOption>,
        initialFocusIndex: Int = 0,
        onDismiss: (() -> Unit)? = null
    ) {
        val dialog = android.app.Dialog(context)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        val container = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = UiKit.makeCardDrawable(
                context,
                accentHex = accentHex,
                fillHex = UiKit.SURFACE_PANEL,
                strokeHex = UiKit.BORDER_ACTIVE,
                radiusDp = 10
            )
            setPadding(UiKit.dp(context, 16), UiKit.dp(context, 14), UiKit.dp(context, 16), UiKit.dp(context, 14))
        }

        container.addView(android.widget.TextView(context).apply {
            text = title
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor(UiKit.TEXT_MAIN))
        })

        if (!subtitle.isNullOrBlank()) {
            container.addView(android.widget.TextView(context).apply {
                text = subtitle
                textSize = 11f
                setTextColor(Color.parseColor(UiKit.TEXT_MUTED))
                setPadding(0, UiKit.dp(context, 2), 0, UiKit.dp(context, 8))
            })
        } else {
            container.addView(android.view.View(context), android.widget.LinearLayout.LayoutParams(1, UiKit.dp(context, 8)))
        }

        val listCol = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        val scroll = android.widget.ScrollView(context).apply {
            isFocusable = false
            descendantFocusability = android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS
            addView(listCol)
        }
        container.addView(scroll, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val gap = UiKit.dp(context, 6)
        var targetFocusView: android.view.View? = null

        options.forEachIndexed { idx, opt ->
            val row = android.widget.LinearLayout(context).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                isClickable = true
                isFocusable = true
                val fill = when {
                    opt.selected -> "#133528"
                    opt.accentHex == UiKit.CORAL_RED -> "#2E1518"
                    opt.accentHex == UiKit.AMBER -> "#241D10"
                    else -> UiKit.SURFACE_KEY
                }
                val stroke = when {
                    opt.selected -> UiKit.EMERALD
                    opt.accentHex != null -> opt.accentHex
                    else -> UiKit.BORDER_SUBTLE
                }
                background = UiKit.makeKeyDrawable(context, fillHex = fill, strokeHex = stroke, radiusDp = 7)
                setPadding(UiKit.dp(context, 12), UiKit.dp(context, 10), UiKit.dp(context, 12), UiKit.dp(context, 10))
                setOnClickListener {
                    dialog.dismiss()
                    opt.onClick()
                }
            }
            row.addView(android.widget.TextView(context).apply {
                text = if (opt.selected) "✓ ${opt.label}" else opt.label
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(Color.parseColor(if (opt.selected) "#D1FAE5" else UiKit.TEXT_MAIN))
            })
            if (!opt.subtitle.isNullOrBlank()) {
                row.addView(android.widget.TextView(context).apply {
                    text = opt.subtitle
                    textSize = 11f
                    setTextColor(Color.parseColor(UiKit.TEXT_MUTED))
                    setPadding(0, UiKit.dp(context, 2), 0, 0)
                })
            }
            if (idx == initialFocusIndex) targetFocusView = row
            listCol.addView(
                row,
                android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = gap
                }
            )
        }

        val closeBtn = UiKit.makeHardwareButton(
            context, "Закрыть",
            fillHex = UiKit.SURFACE_KEY_ALT, textHex = UiKit.TEXT_MUTED, textSizeSp = 12f
        ).apply { setOnClickListener { dialog.dismiss() } }
        container.addView(
            closeBtn,
            android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiKit.dp(context, 6)
            }
        )

        dialog.setContentView(container)
        val dm = context.resources.displayMetrics
        dialog.window?.setLayout(
            (dm.widthPixels * 0.88f).toInt().coerceAtMost(UiKit.dp(context, 520)),
            (dm.heightPixels * 0.84f).toInt().coerceAtMost(UiKit.dp(context, 580))
        )
        dialog.setOnDismissListener { onDismiss?.invoke() }
        dialog.show()
        targetFocusView?.let { v -> v.post { v.requestFocus() } }
    }

    fun showShaderPickerDialog(
        context: Context,
        title: String,
        current: ShaderPreset,
        isTv: Boolean = false,
        onChosen: (ShaderPreset) -> Unit,
        onDismiss: (() -> Unit)? = null
    ) {
        val all = ShaderPreset.forDevice(isTv)
        val currentIdx = all.indexOf(current).coerceAtLeast(0)
        val opts = all.map { preset ->
            DarkMenuOption(
                label = preset.label,
                subtitle = preset.description,
                selected = preset == current,
                onClick = { onChosen(preset) }
            )
        }
        showDarkActionDialog(
            context = context,
            title = title,
            subtitle = "Нативное 2× NEON HD в pcsx_rearmed + GPU шейдеры LibretroDroid",
            accentHex = UiKit.AMBER,
            options = opts,
            initialFocusIndex = currentIdx,
            onDismiss = onDismiss
        )
    }
}
