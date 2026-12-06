package com.garickbox.igruxapsp.ui

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.garickbox.igruxapsp.core.BiosManager
import com.garickbox.igruxapsp.core.HardwareControllerConfig
import com.garickbox.igruxapsp.core.PadButtons
import com.garickbox.igruxapsp.gamepad.Ps1MultiTouchGamepadView
import com.garickbox.igruxapsp.net.RemotePadFrame
import com.garickbox.igruxapsp.net.TvProjectionProtocol
import com.garickbox.igruxapsp.rom.RomEntry
import com.garickbox.igruxapsp.rom.RomRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.Executors

class TvRemoteControllerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ROM_ID = "extra_rom_id"
        const val EXTRA_HOST_IP = "extra_host_ip"
        const val EXTRA_HOST_PORT = "extra_host_port"
        const val EXTRA_HOST_NAME = "extra_host_name"
    }

    private lateinit var repo: RomRepository
    private lateinit var rom: RomEntry
    private lateinit var statusBar: TextView
    private lateinit var touchPad: Ps1MultiTouchGamepadView

    private lateinit var hostIp: String
    private var hostPort = TvProjectionProtocol.TCP_GAME_PORT
    private var hostName = "Android TV"

    private val udpExecutor = Executors.newSingleThreadExecutor()
    private var udpSocket: DatagramSocket? = null
    private var hostAddr: InetAddress? = null

    private var currentMask = 0
    private var lx = 0f
    private var ly = 0f
    private var rx = 0f
    private var ry = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RetroHostHelper.enableImmersiveMode(this)
        repo = RomRepository(this)

        val romId = intent.getStringExtra(EXTRA_ROM_ID)
        val found = repo.listRoms().firstOrNull { it.id == romId }
        if (found == null || !found.fileExists()) {
            Toast.makeText(this, "Файл игры не найден", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        rom = found
        hostIp = intent.getStringExtra(EXTRA_HOST_IP) ?: ""
        hostPort = intent.getIntExtra(EXTRA_HOST_PORT, TvProjectionProtocol.TCP_GAME_PORT)
        hostName = intent.getStringExtra(EXTRA_HOST_NAME) ?: "Android TV"

        if (hostIp.isBlank()) {
            finish()
            return
        }

        buildUi()
        startStreamingRomToTv()
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor(UiKit.BG_CHASSIS)) }

        val topBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(UiKit.dp(context, 16), UiKit.dp(context, 10), UiKit.dp(context, 16), 0)
        }
        topBox.addView(TextView(this).apply {
            text = "${rom.title} → $hostName"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(UiKit.TEXT_MAIN))
        })
        statusBar = TextView(this).apply {
            text = "Подготовка передачи по Wi-Fi..."
            textSize = 12f
            setTextColor(Color.parseColor(UiKit.EMERALD))
            setPadding(0, UiKit.dp(context, 3), 0, 0)
        }
        topBox.addView(statusBar)
        root.addView(topBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        touchPad = Ps1MultiTouchGamepadView(this).apply {
            analogVisible = true
            onButtonsChanged = { mask ->
                currentMask = mask
                sendFrame()
            }
            onAnalogChanged = { nlx, nly, nrx, nry ->
                lx = nlx; ly = nly; rx = nrx; ry = nry
                sendFrame()
            }
            onAnalogTogglePressed = {
                analogVisible = !analogVisible
            }
            onMenuPressed = {
                RetroHostHelper.showDarkActionDialog(
                    context = this@TvRemoteControllerActivity,
                    title = "Wi-Fi Геймпад PS1",
                    accentHex = UiKit.PS_INDIGO,
                    options = listOf(
                        RetroHostHelper.DarkMenuOption("Продолжить управление", accentHex = UiKit.EMERALD) {},
                        RetroHostHelper.DarkMenuOption(if (touchPad.editMode) "Сохранить кнопки" else "Передвинуть кнопки") {
                            touchPad.editMode = !touchPad.editMode
                        },
                        RetroHostHelper.DarkMenuOption("Отключиться от ТВ", accentHex = UiKit.CORAL_RED) {
                            finish()
                        }
                    )
                )
            }
        }
        root.addView(touchPad, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
    }

    private fun startStreamingRomToTv() {
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val (fileToSend, isTemp) = repo.prepareFileForTvStreaming(rom)
                    try {
                        val sram = repo.getSramFile(rom.id).takeIf { it.exists() }?.readBytes()
                        val biosPair = BiosManager.getPrimaryBiosBytes(this@TvRemoteControllerActivity)
                        val sendFileName = if (isTemp) "${rom.id}.zip" else java.io.File(rom.filePath).name
                        TvProjectionProtocol.streamGameToTv(
                            host = hostIp,
                            port = hostPort,
                            romId = rom.id,
                            title = rom.title,
                            fileName = sendFileName,
                            fileToStream = fileToSend,
                            sramBytes = sram,
                            biosPair = biosPair
                        ) { sent, total ->
                            val pct = if (total > 0) ((sent * 100) / total).toInt().coerceIn(0, 100) else 0
                            runOnUiThread {
                                statusBar.text = "Передача на ТВ: $pct% (${sent / (1024 * 1024)} / ${maxOf(total / (1024 * 1024), 1L)} МБ)"
                            }
                        }
                    } finally {
                        if (isTemp) fileToSend.delete()
                    }
                    udpSocket = DatagramSocket()
                    hostAddr = InetAddress.getByName(hostIp)
                }
            }
            res.onSuccess {
                statusBar.text = "Запущено на ТВ · Wi-Fi DualShock активен"
            }.onFailure { err ->
                statusBar.text = "Ошибка: ${err.message}"
                statusBar.setTextColor(Color.parseColor(UiKit.CORAL_RED))
            }
        }
    }

    private fun sendFrame() {
        val sock = udpSocket ?: return
        val addr = hostAddr ?: return
        val payload = TvProjectionProtocol.encodePadFrame(
            RemotePadFrame(port = 0, buttonsMask = currentMask, leftX = lx, leftY = ly, rightX = rx, rightY = ry, l2 = 0f, r2 = 0f)
        )
        udpExecutor.execute {
            runCatching { sock.send(DatagramPacket(payload, payload.size, addr, TvProjectionProtocol.UDP_INPUT_PORT)) }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (HardwareControllerConfig.isRealGamepadEvent(event) &&
            HardwareControllerConfig.countConnectedGamepads() > 0
        ) {
            val resolved = HardwareControllerConfig.resolveKey(this, event.keyCode, event.scanCode)
            if (resolved != null) {
                val bit = PadButtons.ALL_BITS.firstOrNull { it.second == resolved }?.first ?: 0
                if (bit != 0) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        currentMask = currentMask or bit
                        sendFrame()
                        return true
                    } else if (event.action == KeyEvent.ACTION_UP) {
                        currentMask = currentMask and bit.inv()
                        sendFrame()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_MOVE && HardwareControllerConfig.countConnectedGamepads() > 0) {
            lx = ev.getAxisValue(MotionEvent.AXIS_X)
            ly = ev.getAxisValue(MotionEvent.AXIS_Y)
            rx = ev.getAxisValue(MotionEvent.AXIS_Z)
            ry = ev.getAxisValue(MotionEvent.AXIS_RZ)
            sendFrame()
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun onDestroy() {
        runCatching { udpSocket?.close() }
        udpExecutor.shutdownNow()
        super.onDestroy()
    }
}
