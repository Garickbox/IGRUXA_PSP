package com.garickbox.igruxapsp.ui

import android.app.Presentation
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.garickbox.igruxapsp.core.BiosManager
import com.garickbox.igruxapsp.core.HardwareControllerConfig
import com.garickbox.igruxapsp.core.PadButtons
import com.garickbox.igruxapsp.gamepad.Ps1MultiTouchGamepadView
import com.garickbox.igruxapsp.rom.RomEntry
import com.garickbox.igruxapsp.rom.RomRepository
import com.swordfish.libretrodroid.GLRetroView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.system.exitProcess

class EmulationActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ROM_ID = "extra_rom_id"
        private const val PREF_SHADER = "igruxa_psp_shader"
        private const val PREF_TV_SCALE = "igruxa_psp_tv_scale"
        private const val PREF_DUALSHOCK = "igruxa_psp_dualshock"
        private const val PREF_TOUCH_VISIBLE = "igruxa_psp_touch_visible"
    }

    private lateinit var repo: RomRepository
    private lateinit var rom: RomEntry
    private lateinit var gameContainer: FrameLayout
    private var retroView: GLRetroView? = null
    private lateinit var touchPad: Ps1MultiTouchGamepadView
    private lateinit var tvStatusLabel: TextView
    private lateinit var floatingMenuBtn: TextView

    private var tvPresentation: Presentation? = null
    private var presentationContainer: FrameLayout? = null
    private var displayListener: DisplayManager.DisplayListener? = null

    private var isTvDevice = false
    private var shaderPreset = ShaderPreset.NEON_2X_SHARP
    private var tvRenderScale = TvRenderScale.NATIVE
    private var dualShockMode = true
    private var touchVisible = true
    private var prevTouchMask = 0
    private var menuOpen = false
    private var exitingToCatalog = false
    private var sramSavedOnExit = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RetroHostHelper.enableImmersiveMode(this)
        isTvDevice = RetroHostHelper.isTelevisionDevice(this)
        repo = RomRepository(this)

        val romId = intent.getStringExtra(EXTRA_ROM_ID)
        val found = repo.listRoms().firstOrNull { it.id == romId }
        if (found == null || !found.fileExists()) {
            Toast.makeText(this, "Образ PS1 не найден", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        rom = found

        val prefs = getSharedPreferences("igruxa_psp_prefs", MODE_PRIVATE)
        shaderPreset = ShaderPreset.fromId(
            prefs.getString(PREF_SHADER, null),
            if (isTvDevice) ShaderPreset.NEON_2X_SHARP else ShaderPreset.NEON_2X_CUT3
        )
        tvRenderScale = TvRenderScale.fromId(prefs.getString(PREF_TV_SCALE, null), TvRenderScale.NATIVE)
        dualShockMode = prefs.getBoolean(PREF_DUALSHOCK, true)
        touchVisible = !isTvDevice && HardwareControllerConfig.countConnectedGamepads() == 0 &&
            prefs.getBoolean(PREF_TOUCH_VISIBLE, true)

        buildUi()
        mountRetroView()
        setupExternalDisplayProjection()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                openPauseMenu()
            }
        })
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        gameContainer = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(gameContainer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        tvStatusLabel = TextView(this).apply {
            visibility = View.GONE
            textSize = 15f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(UiKit.TEXT_MUTED))
        }
        root.addView(tvStatusLabel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        touchPad = Ps1MultiTouchGamepadView(this).apply {
            analogVisible = dualShockMode
            visibility = if (touchVisible) View.VISIBLE else View.GONE
            onButtonsChanged = { mask -> applyTouchMask(mask) }
            onAnalogChanged = { lx, ly, rx, ry ->
                val rv = retroView
                if (rv != null) {
                    if (dualShockMode) {
                        rv.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, lx, ly, 0)
                        rv.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, rx, ry, 0)
                    } else {
                        rv.sendMotionEvent(GLRetroView.MOTION_SOURCE_DPAD, lx, ly, 0)
                    }
                }
            }
            onAnalogTogglePressed = {
                toggleDualShockMode()
            }
            onMenuPressed = { openPauseMenu() }
        }
        root.addView(touchPad, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        floatingMenuBtn = UiKit.makeHardwareButton(
            this, "МЕНЮ",
            fillHex = "#AA121623", strokeHex = UiKit.PS_BLUE, textSizeSp = 11f, padH = 10, padV = 6
        ).apply {
            visibility = if (touchVisible) View.GONE else View.VISIBLE
            setOnClickListener { openPauseMenu() }
        }
        root.addView(
            floatingMenuBtn,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = UiKit.dp(this@EmulationActivity, 10)
                marginEnd = UiKit.dp(this@EmulationActivity, 12)
            }
        )

        setContentView(root)
    }

    private fun mountRetroView() {
        val view = RetroHostHelper.createRetroView(this, repo, rom, shaderPreset, dualShockMode, lifecycleScope)
        retroView = view
        lifecycle.addObserver(view)
        RetroHostHelper.attachSurfaceScaleListener(view) {
            if (isTvDevice || tvPresentation != null) tvRenderScale else null
        }
        gameContainer.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        lifecycleScope.launch {
            view.getGLRetroErrors().collectLatest { code ->
                Toast.makeText(
                    this@EmulationActivity,
                    "Ошибка запуска PS1 (код $code). Проверьте формат файла или добавьте BIOS.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun setupExternalDisplayProjection() {
        val dm = getSystemService(DisplayManager::class.java) ?: return
        fun checkDisplays() {
            val ext = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
                .firstOrNull { it.isValid && it.displayId != Display.DEFAULT_DISPLAY }
            if (ext != null) attachPresentation(ext) else detachPresentation()
        }
        displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = checkDisplays()
            override fun onDisplayRemoved(displayId: Int) = checkDisplays()
            override fun onDisplayChanged(displayId: Int) = checkDisplays()
        }
        dm.registerDisplayListener(displayListener, null)
        checkDisplays()
    }

    private fun attachPresentation(display: Display) {
        if (tvPresentation?.display?.displayId == display.displayId) return
        detachPresentation()
        val rv = retroView ?: return
        (rv.parent as? ViewGroup)?.removeView(rv)
        val container = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        container.addView(rv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val pres = object : Presentation(this, display) {
            override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)
                setContentView(container)
            }
        }
        pres.show()
        tvPresentation = pres
        presentationContainer = container
        tvStatusLabel.text = "Трансляция на HDMI-экран: ${rom.title}"
        tvStatusLabel.visibility = View.VISIBLE
        touchVisible = true
        touchPad.visibility = View.VISIBLE
        floatingMenuBtn.visibility = View.GONE
        RetroHostHelper.applySurfaceResolution(rv, tvRenderScale)
    }

    private fun detachPresentation() {
        val rv = retroView
        if (rv != null && tvPresentation != null) {
            (rv.parent as? ViewGroup)?.removeView(rv)
            gameContainer.addView(rv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            RetroHostHelper.applySurfaceResolution(rv, if (isTvDevice) tvRenderScale else null)
        }
        runCatching { tvPresentation?.dismiss() }
        tvPresentation = null
        presentationContainer = null
        tvStatusLabel.visibility = View.GONE
    }

    private fun applyTouchMask(newMask: Int) {
        val rv = retroView ?: return
        val diff = prevTouchMask xor newMask
        if (diff == 0) return
        for ((bit, keyCode) in PadButtons.ALL_BITS) {
            if ((diff and bit) != 0) {
                val down = (newMask and bit) != 0
                rv.sendKeyEvent(if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, keyCode, 0)
            }
        }
        prevTouchMask = newMask
    }

    private fun toggleDualShockMode() {
        dualShockMode = !dualShockMode
        getSharedPreferences("igruxa_psp_prefs", MODE_PRIVATE).edit().putBoolean(PREF_DUALSHOCK, dualShockMode).apply()
        RetroHostHelper.applyControllerMode(retroView, dualShockMode)
        touchPad.analogVisible = dualShockMode
        Toast.makeText(
            this,
            if (dualShockMode) "DualShock (Стики + Вибрация)" else "Digital (Классическая крестовина PS1)",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun openPauseMenu() {
        if (menuOpen) return
        menuOpen = true
        val rv = retroView
        val biosText = BiosManager.getStatus(this).shortLabel()
        val useTvDisp = isTvDevice || tvPresentation != null
        val disks = runCatching { rv?.getAvailableDisks() ?: 1 }.getOrDefault(1)
        val curDisk = runCatching { (rv?.getCurrentDisk() ?: 0) + 1 }.getOrDefault(1)

        var openingSubDialog = false
        val opts = mutableListOf<RetroHostHelper.DarkMenuOption>()
        opts.add(RetroHostHelper.DarkMenuOption("Продолжить игру", accentHex = UiKit.EMERALD) {})

        if (disks > 1) {
            opts.add(
                RetroHostHelper.DarkMenuOption(
                    label = "Сменить диск (Сейчас: Диск $curDisk из $disks)",
                    subtitle = "Для многодисковых игр (.m3u)",
                    accentHex = UiKit.AMBER
                ) {
                    openingSubDialog = true
                    showDiscPicker(disks, curDisk)
                }
            )
        }

        opts.add(
            RetroHostHelper.DarkMenuOption(
                label = if (dualShockMode) "Контроллер: DualShock (Analog)" else "Контроллер: Digital (Без стиков)",
                subtitle = "Переключить (некоторые ранние PS1 игры требуют Digital)"
            ) {
                toggleDualShockMode()
            }
        )

        opts.add(
            RetroHostHelper.DarkMenuOption(
                label = "Графика: ${shaderPreset.label}",
                subtitle = "2× NEON HD + CRT / CUT3 / Sharp",
                accentHex = UiKit.PS_BLUE
            ) {
                openingSubDialog = true
                RetroHostHelper.showShaderPickerDialog(
                    context = this,
                    title = "Графика и 2× NEON HD",
                    current = shaderPreset,
                    isTv = useTvDisp,
                    onChosen = { chosen ->
                        shaderPreset = chosen
                        getSharedPreferences("igruxa_psp_prefs", MODE_PRIVATE).edit().putString(PREF_SHADER, chosen.id).apply()
                        RetroHostHelper.applyShaderPreset(retroView, chosen)
                    },
                    onDismiss = { menuOpen = false }
                )
            }
        )

        if (useTvDisp) {
            opts.add(
                RetroHostHelper.DarkMenuOption(
                    label = "Разрешение вывода: ${tvRenderScale.shortLabel}",
                    subtitle = "720p ускоряет слабые 4K TV приставки"
                ) {
                    tvRenderScale = tvRenderScale.next()
                    getSharedPreferences("igruxa_psp_prefs", MODE_PRIVATE).edit().putString(PREF_TV_SCALE, tvRenderScale.id).apply()
                    RetroHostHelper.applySurfaceResolution(retroView, tvRenderScale)
                }
            )
        }

        if (!isTvDevice) {
            opts.add(
                RetroHostHelper.DarkMenuOption(
                    label = if (touchVisible) "Скрыть экранный геймпад" else "Показать экранный геймпад"
                ) {
                    touchVisible = !touchVisible
                    getSharedPreferences("igruxa_psp_prefs", MODE_PRIVATE).edit().putBoolean(PREF_TOUCH_VISIBLE, touchVisible).apply()
                    touchPad.visibility = if (touchVisible) View.VISIBLE else View.GONE
                    floatingMenuBtn.visibility = if (touchVisible) View.GONE else View.VISIBLE
                }
            )
            if (touchVisible) {
                opts.add(
                    RetroHostHelper.DarkMenuOption(
                        label = if (touchPad.editMode) "Закончить правку кнопок" else "Подвигать кнопки на экране"
                    ) {
                        touchPad.editMode = !touchPad.editMode
                    }
                )
            }
        }

        for (slot in 1..3) {
            val stateExists = repo.getStateFile(rom.id, slot).exists()
            opts.add(
                RetroHostHelper.DarkMenuOption(
                    label = "Сохранить в Слот $slot",
                    subtitle = if (stateExists) "Перезаписать состояние" else "Пустой слот"
                ) {
                    runCatching {
                        val bytes = rv?.serializeState() ?: return@runCatching
                        repo.getStateFile(rom.id, slot).writeBytes(bytes)
                        Toast.makeText(this, "Сохранено в слот $slot", Toast.LENGTH_SHORT).show()
                    }
                }
            )
            if (stateExists) {
                opts.add(
                    RetroHostHelper.DarkMenuOption(
                        label = "Загрузить Слот $slot",
                        subtitle = "Мгновенный откат"
                    ) {
                        runCatching {
                            val ok = rv?.unserializeState(repo.getStateFile(rom.id, slot).readBytes()) ?: false
                            Toast.makeText(this, if (ok) "Загружен слот $slot" else "Ошибка загрузки", Toast.LENGTH_SHORT).show()
                        }
                    }
                )
            }
        }

        opts.add(RetroHostHelper.DarkMenuOption("Сброс консоли (Reset)", accentHex = UiKit.AMBER) { rv?.reset() })
        opts.add(RetroHostHelper.DarkMenuOption("Настроить физический геймпад") { ControllerRemapDialog.show(this) })
        opts.add(
            RetroHostHelper.DarkMenuOption("Выйти в каталог", subtitle = "Сохранить карту памяти PS1", accentHex = UiKit.CORAL_RED) {
                exitToCatalog()
            }
        )

        RetroHostHelper.showDarkActionDialog(
            context = this,
            title = rom.title,
            subtitle = "$biosText · ${shaderPreset.label}",
            accentHex = UiKit.PS_BLUE,
            options = opts,
            onDismiss = { if (!openingSubDialog) menuOpen = false }
        )
    }

    private fun exitToCatalog() {
        if (exitingToCatalog) return
        exitingToCatalog = true
        val rv = retroView
        lifecycleScope.launch {
            if (rv != null && !sramSavedOnExit) {
                sramSavedOnExit = withContext(Dispatchers.IO) {
                    withTimeoutOrNull(700L) {
                        RetroHostHelper.saveSramSafely(rv, repo, rom.id, useEmulationThread = true)
                    } ?: false
                }
            }
            if (rv != null) {
                runCatching { lifecycle.removeObserver(rv) }
                runCatching { rv.onPause() }
            }
            runCatching { tvPresentation?.dismiss() }
            tvPresentation = null
            presentationContainer = null
            finish()
        }
    }

    private fun showDiscPicker(total: Int, currentOneBased: Int) {
        val opts = (1..total).map { num ->
            RetroHostHelper.DarkMenuOption(
                label = "Диск $num",
                selected = num == currentOneBased
            ) {
                retroView?.changeDisk(num - 1)
                Toast.makeText(this, "Вставлен Диск $num", Toast.LENGTH_SHORT).show()
            }
        }
        RetroHostHelper.showDarkActionDialog(
            context = this,
            title = "Смена диска PS1",
            accentHex = UiKit.AMBER,
            options = opts,
            onDismiss = { menuOpen = false }
        )
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (menuOpen) return super.dispatchKeyEvent(event)
        if (HardwareControllerConfig.isRealGamepadEvent(event) &&
            HardwareControllerConfig.countConnectedGamepads() > 0
        ) {
            if (RetroHostHelper.handleHardwareKeyEvent(this, retroView, event) { openPauseMenu() }) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (!menuOpen && RetroHostHelper.handleMotionEvent(this, retroView, ev, dualShockMode) { openPauseMenu() }) {
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun onPause() {
        if (!exitingToCatalog && !isFinishing && !sramSavedOnExit) {
            RetroHostHelper.saveSramSafely(retroView, repo, rom.id, useEmulationThread = true)
        }
        super.onPause()
    }

    override fun onDestroy() {
        val dl = displayListener
        displayListener = null
        if (dl != null) {
            runCatching { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(dl) }
        }
        runCatching { tvPresentation?.dismiss() }
        tvPresentation = null
        presentationContainer = null
        val hadRetro = retroView != null
        val shouldTerminateGameProcess = isFinishing && !isChangingConfigurations && hadRetro
        if (shouldTerminateGameProcess) {
            retroView?.let { rv -> runCatching { lifecycle.removeObserver(rv) } }
        }
        retroView = null
        super.onDestroy()
        if (shouldTerminateGameProcess) {
            Handler(Looper.getMainLooper()).postDelayed({ exitProcess(0) }, 200L)
        }
    }
}
