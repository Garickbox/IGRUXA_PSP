package com.garickbox.igruxapsp.ui

import android.graphics.Color
import android.graphics.Typeface
import android.net.nsd.NsdManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import com.garickbox.igruxapsp.core.PadButtons
import com.garickbox.igruxapsp.net.RemotePadFrame
import com.garickbox.igruxapsp.net.TvProjectionProtocol
import com.garickbox.igruxapsp.net.TvStreamTransfer
import com.garickbox.igruxapsp.rom.RomEntry
import com.garickbox.igruxapsp.rom.RomRepository
import com.swordfish.libretrodroid.GLRetroView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.DatagramSocket
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

class TvReceiverActivity : AppCompatActivity() {

    private lateinit var repo: RomRepository
    private lateinit var gameHolder: FrameLayout
    private lateinit var waitOverlay: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var ipView: TextView

    private var retroView: GLRetroView? = null
    private var activeRom: RomEntry? = null
    private val running = AtomicBoolean(true)
    private var tcpServer: ServerSocket? = null
    private var udpInputSocket: DatagramSocket? = null
    private var nsdPair: Pair<NsdManager, NsdManager.RegistrationListener>? = null
    private val lastButtonsByPort = intArrayOf(0, 0)
    private var menuOpen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RetroHostHelper.enableImmersiveMode(this)
        repo = RomRepository(this)
        BiosManager.ensureBiosReady(this)

        buildUi()
        startServers()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (retroView != null) openTvPauseMenu() else finish()
            }
        })
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        gameHolder = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(gameHolder, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        waitOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor(UiKit.BG_CHASSIS))
            setPadding(UiKit.dp(context, 32), UiKit.dp(context, 24), UiKit.dp(context, 32), UiKit.dp(context, 24))
        }
        waitOverlay.addView(TextView(this).apply {
            text = "IGRUXA PSP · ТВ Приёмник"
            textSize = 24f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(UiKit.TEXT_MAIN))
        })
        ipView = TextView(this).apply {
            val ip = TvProjectionProtocol.getLocalIpv4Address() ?: "Wi-Fi не подключён"
            text = "IP телевизора: $ip"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(UiKit.EMERALD))
            setPadding(0, UiKit.dp(context, 10), 0, UiKit.dp(context, 6))
        }
        waitOverlay.addView(ipView)

        statusView = TextView(this).apply {
            text = "Готов принять игру PS1 с телефона по Wi-Fi\n(${BiosManager.getStatus(this@TvReceiverActivity).shortLabel()})"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(UiKit.TEXT_MUTED))
            setPadding(0, UiKit.dp(context, 6), 0, UiKit.dp(context, 20))
        }
        waitOverlay.addView(statusView)

        val exitBtn = UiKit.makeHardwareButton(this, "Назад в меню", fillHex = UiKit.SURFACE_KEY, strokeHex = UiKit.PS_BLUE).apply {
            setOnClickListener { finish() }
        }
        waitOverlay.addView(exitBtn)
        root.addView(waitOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
    }

    private fun startServers() {
        val label = Build.MODEL.ifBlank { TvProjectionProtocol.NSD_SERVICE_NAME }
        TvProjectionProtocol.startDiscoveryBroadcaster(label, running)
        nsdPair = TvProjectionProtocol.registerNsdService(this, TvProjectionProtocol.NSD_SERVICE_NAME)

        val rxDir = File(filesDir, "tv_rx").apply { mkdirs() }
        tcpServer = TvProjectionProtocol.startTcpGameReceiver(
            destDir = rxDir,
            running = running,
            onStatus = { msg -> runOnUiThread { statusView.text = msg } },
            onGameReceived = { transfer -> handleReceivedTransfer(transfer) }
        )

        udpInputSocket = TvProjectionProtocol.startUdpInputListener(running) { frame ->
            applyRemoteFrame(frame)
        }
    }

    private fun handleReceivedTransfer(transfer: TvStreamTransfer) {
        lifecycleScope.launch {
            runOnUiThread { statusView.text = "Подготовка «${transfer.title}» на ТВ..." }
            val rom = withContext(Dispatchers.IO) {
                if (transfer.biosName != null && transfer.biosBytes != null && !BiosManager.getStatus(this@TvReceiverActivity).hasRealBios) {
                    BiosManager.installBiosBytes(this@TvReceiverActivity, transfer.biosBytes, transfer.biosName)
                }
                val imported = repo.importLocalFile(transfer.gameFile, transfer.fileName, transfer.title).getOrThrow()
                transfer.gameFile.delete()
                if (transfer.sramBytes != null && transfer.sramBytes.isNotEmpty()) {
                    repo.getSramFile(imported.id).writeBytes(transfer.sramBytes)
                }
                imported
            }
            launchRomOnTv(rom)
        }
    }

    private fun launchRomOnTv(rom: RomEntry) {
        retroView?.let { old ->
            RetroHostHelper.saveSramSafely(old, repo, activeRom?.id ?: rom.id)
            lifecycle.removeObserver(old)
            gameHolder.removeView(old)
        }
        activeRom = rom
        val newView = RetroHostHelper.createRetroView(
            context = this,
            repo = repo,
            rom = rom,
            shaderPreset = ShaderPreset.NEON_2X_SHARP,
            dualShockMode = true,
            scope = lifecycleScope
        )
        retroView = newView
        lifecycle.addObserver(newView)
        RetroHostHelper.attachSurfaceScaleListener(newView) { TvRenderScale.NATIVE }
        gameHolder.addView(newView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        waitOverlay.visibility = View.GONE
        Toast.makeText(this, "Запущено на ТВ: ${rom.title}", Toast.LENGTH_SHORT).show()
    }

    private fun applyRemoteFrame(frame: RemotePadFrame) {
        val rv = retroView ?: return
        val p = frame.port.coerceIn(0, 1)
        val prev = lastButtonsByPort[p]
        val diff = prev xor frame.buttonsMask
        if (diff != 0) {
            for ((bit, keyCode) in PadButtons.ALL_BITS) {
                if ((diff and bit) != 0) {
                    val down = (frame.buttonsMask and bit) != 0
                    rv.sendKeyEvent(if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, keyCode, p)
                }
            }
            lastButtonsByPort[p] = frame.buttonsMask
        }
        rv.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, frame.leftX, frame.leftY, p)
        rv.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, frame.rightX, frame.rightY, p)
    }

    private fun openTvPauseMenu() {
        if (menuOpen) return
        menuOpen = true
        val rom = activeRom
        var openingSubDialog = false
        val opts = listOf(
            RetroHostHelper.DarkMenuOption("Продолжить игру", accentHex = UiKit.EMERALD) {},
            RetroHostHelper.DarkMenuOption("Графика 2× NEON HD / Шейдеры", accentHex = UiKit.PS_BLUE) {
                openingSubDialog = true
                RetroHostHelper.showShaderPickerDialog(
                    context = this,
                    title = "Графика на ТВ",
                    current = ShaderPreset.NEON_2X_SHARP,
                    isTv = true,
                    onChosen = { RetroHostHelper.applyShaderPreset(retroView, it) },
                    onDismiss = { menuOpen = false }
                )
            },
            RetroHostHelper.DarkMenuOption("Выйти в меню ТВ", accentHex = UiKit.CORAL_RED) {
                exitTvReceiver()
            }
        )
        RetroHostHelper.showDarkActionDialog(
            context = this,
            title = rom?.title ?: "IGRUXA PSP TV",
            accentHex = UiKit.PS_INDIGO,
            options = opts,
            onDismiss = { if (!openingSubDialog) menuOpen = false }
        )
    }

    private fun exitTvReceiver() {
        val rv = retroView
        val rom = activeRom
        lifecycleScope.launch {
            if (rv != null && rom != null) {
                withContext(Dispatchers.IO) {
                    withTimeoutOrNull(700L) {
                        RetroHostHelper.saveSramSafely(rv, repo, rom.id, useEmulationThread = true)
                    }
                }
                runCatching { lifecycle.removeObserver(rv) }
                runCatching { rv.onPause() }
            }
            finish()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!menuOpen && retroView != null && RetroHostHelper.handleHardwareKeyEvent(this, retroView, event) { openTvPauseMenu() }) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (!menuOpen && retroView != null && RetroHostHelper.handleMotionEvent(this, retroView, ev, true) { openTvPauseMenu() }) {
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun onPause() {
        val rom = activeRom
        if (!isFinishing && rom != null && retroView != null) {
            RetroHostHelper.saveSramSafely(retroView, repo, rom.id, useEmulationThread = true)
        }
        super.onPause()
    }

    override fun onDestroy() {
        running.set(false)
        runCatching { tcpServer?.close() }
        runCatching { udpInputSocket?.close() }
        nsdPair?.let { (nsd, listener) -> runCatching { nsd.unregisterService(listener) } }
        val shouldTerminateGameProcess = isFinishing && !isChangingConfigurations && retroView != null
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
