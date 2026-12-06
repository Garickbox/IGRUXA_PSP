package com.garickbox.igruxapsp.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.garickbox.igruxapsp.core.HardwareControllerConfig
import com.garickbox.igruxapsp.core.PadButtons
import com.garickbox.igruxapsp.gamepad.Ps1MultiTouchGamepadView
import com.garickbox.igruxapsp.net.TvProjectionProtocol
import com.garickbox.igruxapsp.service.MirrorHostStatus
import com.garickbox.igruxapsp.service.Ps1MirrorHostService
import com.swordfish.libretrodroid.GLRetroView
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class TvMirrorControllerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ROM_ID = "extra_rom_id"
        const val EXTRA_HOST_IP = "extra_host_ip"
        const val EXTRA_HOST_PORT = "extra_host_port"
        const val EXTRA_HOST_NAME = "extra_host_name"
        const val EXTRA_PROJ_CODE = "extra_proj_code"
        const val EXTRA_PROJ_DATA = "extra_proj_data"
    }

    private lateinit var titleBadge: TextView
    private lateinit var statsBadge: TextView
    private lateinit var padStatusBadge: TextView
    private lateinit var touchPad: Ps1MultiTouchGamepadView
    private lateinit var chargerOverlay: FrameLayout
    private lateinit var chargerStatsView: TextView

    private var currentShader = ShaderPreset.NEON_2X_SHARP
    private var dualShockMode = true
    private var prevTouchMask = 0
    private var menuOpen = false
    private var oledChargerMode = false
    private var currentStatus = MirrorHostStatus()
    private var errorShown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RetroHostHelper.enableImmersiveMode(this)
        buildUi()
        startServiceIfNeeded(intent)

        lifecycleScope.launch {
            Ps1MirrorHostService.status.collectLatest { st ->
                currentStatus = st
                dualShockMode = st.dualShockMode
                if (st.title.isNotBlank()) {
                    titleBadge.text = "${st.title} → ${st.hostName}"
                }
                val audioTag = if (st.hasAudio) "Звук ТВ ✓" else "Видео"
                statsBadge.text = if (st.fps > 0) {
                    "${st.fps} FPS · ${(st.kbps / 1000.0).let { String.format("%.1f", it) }} Мбит/с · $audioTag"
                } else {
                    st.statusText
                }
                chargerStatsView.text =
                    "РЕЖИМ ЗАРЯДКИ (OLED 0%)\n\n" +
                        "${st.title.ifBlank { "PS1 Стрим" }} → ${st.hostName}\n" +
                        "${if (st.fps > 0) "${st.fps} FPS · " else ""}$audioTag\n\n" +
                        "Геймпад активен (<1 мс) · Нажмите Home для работы в фоне\n" +
                        "Двойной тап по экрану — вернуть пульт"

                if (st.errorMessage != null && !st.running && !errorShown) {
                    errorShown = true
                    statsBadge.text = st.errorMessage
                    statsBadge.setTextColor(Color.parseColor(UiKit.CORAL_RED))
                    Toast.makeText(this@TvMirrorControllerActivity, st.errorMessage, Toast.LENGTH_LONG).show()
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (oledChargerMode) {
                    setOledChargerMode(false)
                } else {
                    openMirrorMenu()
                }
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        startServiceIfNeeded(intent)
    }

    private fun startServiceIfNeeded(srcIntent: Intent) {
        if (Ps1MirrorHostService.isCurrentlyRunning()) return
        val romId = srcIntent.getStringExtra(EXTRA_ROM_ID).orEmpty()
        val hostIp = srcIntent.getStringExtra(EXTRA_HOST_IP).orEmpty()
        if (romId.isBlank() || hostIp.isBlank()) {
            finish()
            return
        }
        val hostPort = srcIntent.getIntExtra(EXTRA_HOST_PORT, TvProjectionProtocol.TCP_GAME_PORT)
        val hostName = srcIntent.getStringExtra(EXTRA_HOST_NAME) ?: "Android TV"
        val projCode = srcIntent.getIntExtra(EXTRA_PROJ_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val projData: Intent? = srcIntent.getParcelableExtra(EXTRA_PROJ_DATA)

        val svcIntent = Intent(this, Ps1MirrorHostService::class.java).apply {
            action = Ps1MirrorHostService.ACTION_START
            putExtra(Ps1MirrorHostService.EXTRA_ROM_ID, romId)
            putExtra(Ps1MirrorHostService.EXTRA_HOST_IP, hostIp)
            putExtra(Ps1MirrorHostService.EXTRA_HOST_PORT, hostPort)
            putExtra(Ps1MirrorHostService.EXTRA_HOST_NAME, hostName)
            putExtra(Ps1MirrorHostService.EXTRA_PROJ_CODE, projCode)
            if (projData != null) {
                putExtra(Ps1MirrorHostService.EXTRA_PROJ_DATA, projData)
            }
        }
        ContextCompat.startForegroundService(this, svcIntent)
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor(UiKit.BG_CHASSIS)) }

        touchPad = Ps1MultiTouchGamepadView(this).apply {
            analogVisible = true
            onButtonsChanged = { mask ->
                val host = Ps1MirrorHostService.activeHost
                val diff = prevTouchMask xor mask
                if (diff != 0 && host != null) {
                    for ((bit, keyCode) in PadButtons.ALL_BITS) {
                        if ((diff and bit) != 0) {
                            val down = (mask and bit) != 0
                            host.sendKeyEvent(if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, keyCode, 0)
                        }
                    }
                }
                prevTouchMask = mask
            }
            onAnalogChanged = { lx, ly, rx, ry ->
                val host = Ps1MirrorHostService.activeHost
                host?.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, lx, ly, 0)
                host?.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, rx, ry, 0)
            }
            onAnalogTogglePressed = {
                val ds = Ps1MirrorHostService.activeHost?.toggleDualShockMode() ?: !dualShockMode
                dualShockMode = ds
                analogVisible = ds
                Toast.makeText(
                    this@TvMirrorControllerActivity,
                    if (ds) "DualShock (Аналог)" else "PS1 Digital",
                    Toast.LENGTH_SHORT
                ).show()
            }
            onMenuPressed = { openMirrorMenu() }
        }
        root.addView(touchPad, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val topPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(UiKit.dp(context, 14), UiKit.dp(context, 8), UiKit.dp(context, 14), 0)
        }
        titleBadge = TextView(this).apply {
            text = intent.getStringExtra(EXTRA_HOST_NAME)?.let { "Подключение к $it..." } ?: "PS1 Сервер..."
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(UiKit.TEXT_MAIN))
        }
        statsBadge = TextView(this).apply {
            text = "Запуск кодека H.264..."
            textSize = 11f
            setTextColor(Color.parseColor(UiKit.EMERALD))
            setPadding(0, UiKit.dp(context, 2), 0, UiKit.dp(context, 6))
        }
        padStatusBadge = TextView(this).apply {
            textSize = 10f
            setTextColor(Color.parseColor(UiKit.TEXT_MUTED))
            setPadding(0, 0, 0, UiKit.dp(context, 6))
        }
        topPanel.addView(titleBadge)
        topPanel.addView(statsBadge)
        topPanel.addView(padStatusBadge)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val gap = UiKit.dp(this, 8)
        btnRow.addView(
            UiKit.makeHardwareButton(this, "Режим Зарядки (OLED)", "#090D16", UiKit.EMERALD, textSizeSp = 11f, padH = 12, padV = 6).apply {
                setOnClickListener { setOledChargerMode(true) }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = gap }
        )
        btnRow.addView(
            UiKit.makeHardwareButton(this, "Меню", UiKit.SURFACE_KEY, UiKit.PS_INDIGO, textSizeSp = 11f, padH = 12, padV = 6).apply {
                setOnClickListener { openMirrorMenu() }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = gap }
        )
        btnRow.addView(
            UiKit.makeHardwareButton(this, "Стоп", "#2E1518", UiKit.CORAL_RED, textSizeSp = 11f, padH = 12, padV = 6).apply {
                setOnClickListener { stopAndExit() }
            }
        )
        topPanel.addView(btnRow)
        root.addView(topPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        chargerOverlay = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            isClickable = true
            isFocusable = true
        }
        chargerStatsView = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#475569"))
            setPadding(UiKit.dp(context, 24), UiKit.dp(context, 24), UiKit.dp(context, 24), UiKit.dp(context, 24))
        }
        chargerOverlay.addView(chargerStatsView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        val doubleTapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                setOledChargerMode(false)
                return true
            }
        })
        chargerOverlay.setOnTouchListener { _, ev ->
            doubleTapDetector.onTouchEvent(ev)
            true
        }
        root.addView(chargerOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        setContentView(root)
    }

    private fun setOledChargerMode(enable: Boolean) {
        oledChargerMode = enable
        chargerOverlay.visibility = if (enable) View.VISIBLE else View.GONE
        window.attributes = window.attributes.apply {
            screenBrightness = if (enable) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        if (enable) {
            Toast.makeText(this, "OLED-режим зарядки: 2× тап чтобы вернуть экран", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshGamepadBadge() {
        val count = HardwareControllerConfig.countConnectedGamepads()
        val name = HardwareControllerConfig.getPrimaryGamepadName()
        if (count > 0) {
            padStatusBadge.text = "Геймпад: ${name ?: count} · Прямой ввод <1 мс"
            padStatusBadge.setTextColor(Color.parseColor(UiKit.EMERALD))
            touchPad.alpha = 0.28f
        } else {
            padStatusBadge.text = "Сенсорный DualShock · Подключите Bluetooth/USB геймпад"
            padStatusBadge.setTextColor(Color.parseColor(UiKit.TEXT_MUTED))
            touchPad.alpha = 1.0f
        }
    }

    private fun openMirrorMenu() {
        if (menuOpen) return
        menuOpen = true
        val host = Ps1MirrorHostService.activeHost
        var openingSub = false
        val opts = mutableListOf(
            RetroHostHelper.DarkMenuOption("Продолжить игру", accentHex = UiKit.EMERALD) {},
            RetroHostHelper.DarkMenuOption(
                "Режим зарядки (OLED Чёрный экран)",
                subtitle = "Гасит экран до минимума, сохраняя работу физического геймпада",
                accentHex = UiKit.PS_BLUE
            ) { setOledChargerMode(true) },
            RetroHostHelper.DarkMenuOption("Быстрое сохранение (Слот 1–3)", accentHex = UiKit.EMERALD) {
                openingSub = true
                showSlotDialog(isSave = true)
            },
            RetroHostHelper.DarkMenuOption("Быстрая загрузка (Слот 1–3)", accentHex = UiKit.PS_BLUE) {
                openingSub = true
                showSlotDialog(isSave = false)
            },
            RetroHostHelper.DarkMenuOption("Графика 2× NEON / Шейдеры", accentHex = UiKit.AMBER) {
                openingSub = true
                RetroHostHelper.showShaderPickerDialog(
                    context = this,
                    title = "Качество картинки на ТВ",
                    current = currentShader,
                    isTv = false,
                    onChosen = { preset ->
                        currentShader = preset
                        host?.applyShaderPreset(preset)
                    },
                    onDismiss = { menuOpen = false }
                )
            },
            RetroHostHelper.DarkMenuOption(
                if (dualShockMode) "Контроллер: DualShock Analog ✓" else "Контроллер: Digital ✓"
            ) {
                val ds = host?.toggleDualShockMode() ?: !dualShockMode
                dualShockMode = ds
                touchPad.analogVisible = ds
            }
        )

        if (currentStatus.discCount > 1) {
            opts.add(
                RetroHostHelper.DarkMenuOption(
                    "Сменить диск (Сейчас Диск ${currentStatus.currentDisc}/${currentStatus.discCount})",
                    accentHex = UiKit.PS_INDIGO
                ) {
                    openingSub = true
                    val discOpts = (1..currentStatus.discCount).map { num ->
                        RetroHostHelper.DarkMenuOption("Диск $num", selected = num == currentStatus.currentDisc) {
                            host?.changeDisk(num - 1)
                        }
                    }
                    RetroHostHelper.showDarkActionDialog(
                        context = this,
                        title = "Выбор диска PS1",
                        accentHex = UiKit.PS_INDIGO,
                        options = discOpts,
                        onDismiss = { menuOpen = false }
                    )
                }
            )
        }

        opts.add(
            RetroHostHelper.DarkMenuOption("Перезапустить игру (Reset)") {
                host?.resetConsole()
            }
        )
        opts.add(
            RetroHostHelper.DarkMenuOption("Остановить трансляцию и выйти", accentHex = UiKit.CORAL_RED) {
                stopAndExit()
            }
        )

        RetroHostHelper.showDarkActionDialog(
            context = this,
            title = currentStatus.title.ifBlank { "PS1 Стрим на ТВ" },
            subtitle = "Эмуляция работает в фоне · Нажатие Home не прервёт игру",
            accentHex = UiKit.PS_INDIGO,
            options = opts,
            onDismiss = { if (!openingSub) menuOpen = false }
        )
    }

    private fun showSlotDialog(isSave: Boolean) {
        val host = Ps1MirrorHostService.activeHost
        val opts = (1..3).map { slot ->
            RetroHostHelper.DarkMenuOption(if (isSave) "Сохранить в Слот $slot" else "Загрузить Слот $slot") {
                if (isSave) {
                    host?.saveStateSlot(slot) { ok ->
                        runOnUiThread {
                            Toast.makeText(this, if (ok) "Сохранено в слот $slot" else "Ошибка сохранения", Toast.LENGTH_SHORT).show()
                        }
                    }
                } else {
                    host?.loadStateSlot(slot) { ok ->
                        runOnUiThread {
                            Toast.makeText(this, if (ok) "Загружен слот $slot" else "Слот $slot пуст", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        RetroHostHelper.showDarkActionDialog(
            context = this,
            title = if (isSave) "Сохранить на лету" else "Загрузить слот",
            accentHex = if (isSave) UiKit.EMERALD else UiKit.PS_BLUE,
            options = opts,
            onDismiss = { menuOpen = false }
        )
    }

    private fun stopAndExit() {
        Ps1MirrorHostService.activeHost?.stopMirrorAndExit()
        finish()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val host = Ps1MirrorHostService.activeHost
        if (!menuOpen && host != null &&
            RetroHostHelper.handleHardwareKeyEventCallback(
                context = this,
                event = event,
                onKey = { action, code, port -> host.sendKeyEvent(action, code, port) },
                onPauseCombo = { openMirrorMenu() }
            )
        ) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        val host = Ps1MirrorHostService.activeHost
        if (!menuOpen && host != null &&
            RetroHostHelper.handleMotionEventCallback(
                context = this,
                event = ev,
                dualShockMode = dualShockMode,
                onMotion = { source, x, y, port -> host.sendMotionEvent(source, x, y, port) },
                onKey = { action, code, port -> host.sendKeyEvent(action, code, port) },
                onPauseCombo = { openMirrorMenu() }
            )
        ) {
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun onResume() {
        super.onResume()
        refreshGamepadBadge()
    }

    override fun onPause() {
        // Keep Ps1MirrorHostService alive in the background! Only flush SRAM safely.
        Ps1MirrorHostService.activeHost?.saveSramNow()
        super.onPause()
    }
}
