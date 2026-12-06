package com.garickbox.igruxapsp.ui

import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.nsd.NsdManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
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
import com.garickbox.igruxapsp.net.MirrorStreamSession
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
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

class TvReceiverActivity : AppCompatActivity() {

    private lateinit var repo: RomRepository
    private lateinit var gameHolder: FrameLayout
    private lateinit var mirrorContainer: FrameLayout
    private lateinit var mirrorSurfaceView: SurfaceView
    private lateinit var mirrorHudView: TextView
    private lateinit var waitOverlay: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var ipView: TextView

    private var retroView: GLRetroView? = null
    private var activeRom: RomEntry? = null
    private val running = AtomicBoolean(true)
    private val mirrorActive = AtomicBoolean(false)
    private var activeMirrorSession: MirrorStreamSession? = null
    private var mirrorWideMode = false
    private var mirrorAspectW = 4
    private var mirrorAspectH = 3
    private var surfaceReady = false
    private var surfaceLatch = CountDownLatch(1)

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
                when {
                    mirrorActive.get() -> openMirrorTvMenu()
                    retroView != null -> openTvPauseMenu()
                    else -> finish()
                }
            }
        })
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        gameHolder = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(gameHolder, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        mirrorContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateMirrorSurfaceBounds() }
        }
        mirrorSurfaceView = SurfaceView(this).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    surfaceReady = true
                    surfaceLatch.countDown()
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    surfaceReady = false
                    surfaceLatch = CountDownLatch(1)
                }
            })
            setOnClickListener { toggleMirrorAspectRatio() }
        }
        mirrorContainer.addView(
            mirrorSurfaceView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )
        mirrorHudView = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
            setBackgroundColor(Color.parseColor("#77000000"))
            setPadding(UiKit.dp(context, 10), UiKit.dp(context, 4), UiKit.dp(context, 10), UiKit.dp(context, 4))
            visibility = View.GONE
        }
        mirrorContainer.addView(
            mirrorHudView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = UiKit.dp(this@TvReceiverActivity, 10)
                marginEnd = UiKit.dp(this@TvReceiverActivity, 12)
            }
        )
        root.addView(mirrorContainer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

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
            text = "Готов принять видеострим 60 FPS или ROM PS1 с телефона по Wi-Fi\n" +
                "(${BiosManager.getStatus(this@TvReceiverActivity).shortLabel()})"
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

    private fun updateMirrorSurfaceBounds() {
        val cw = mirrorContainer.width
        val ch = mirrorContainer.height
        if (cw <= 0 || ch <= 0) return
        val lp = mirrorSurfaceView.layoutParams as? FrameLayout.LayoutParams ?: return
        val (targetW, targetH) = if (mirrorWideMode) {
            cw to ch
        } else {
            val aspect = mirrorAspectW.toFloat() / mirrorAspectH.toFloat().coerceAtLeast(1f)
            val containerAspect = cw.toFloat() / ch.toFloat()
            if (containerAspect > aspect) {
                (ch * aspect).toInt().coerceAtMost(cw) to ch
            } else {
                cw to (cw / aspect).toInt().coerceAtMost(ch)
            }
        }
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            mirrorSurfaceView.layoutParams = lp
        }
    }

    private fun toggleMirrorAspectRatio() {
        mirrorWideMode = !mirrorWideMode
        updateMirrorSurfaceBounds()
        Toast.makeText(
            this,
            if (mirrorWideMode) "Экран: 16:9 (На весь экран)" else "Экран: 4:3 (Оригинал PS1)",
            Toast.LENGTH_SHORT
        ).show()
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
            onGameReceived = { transfer -> handleReceivedTransfer(transfer) },
            onMirrorStreamConnected = { session -> handleMirrorStream(session) }
        )

        udpInputSocket = TvProjectionProtocol.startUdpInputListener(running) { frame ->
            applyRemoteFrame(frame)
        }
    }

    private fun handleMirrorStream(session: MirrorStreamSession) {
        stopCurrentMirrorSession()
        activeMirrorSession = session
        mirrorActive.set(true)
        mirrorAspectW = if (session.width > 0) session.width else 4
        mirrorAspectH = if (session.height > 0) session.height else 3

        runOnUiThread {
            retroView?.let { old ->
                activeRom?.let { r -> RetroHostHelper.saveSramSafely(old, repo, r.id) }
                lifecycle.removeObserver(old)
                gameHolder.removeView(old)
                retroView = null
                activeRom = null
            }
            waitOverlay.visibility = View.GONE
            mirrorContainer.visibility = View.VISIBLE
            mirrorHudView.text = "${session.title} · H.264 ${session.width}×${session.height}"
            mirrorHudView.visibility = View.VISIBLE
            updateMirrorSurfaceBounds()
            Handler(Looper.getMainLooper()).postDelayed({
                if (mirrorActive.get()) mirrorHudView.visibility = View.GONE
            }, 4000L)
        }

        if (!surfaceReady) {
            surfaceLatch.await(3L, TimeUnit.SECONDS)
        }
        val surface = mirrorSurfaceView.holder.surface
        if (surface == null || !surface.isValid) {
            runCatching { session.socket.close() }
            return
        }

        var decoder: MediaCodec? = null
        var decoderStarted = false
        var audioTrack: AudioTrack? = null
        var drainThread: Thread? = null

        try {
            if (session.hasAudio) {
                val chMask = if (session.channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
                val minBuf = AudioTrack.getMinBufferSize(session.sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT)
                    .coerceAtLeast(3528)
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val afmt = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(session.sampleRate)
                    .setChannelMask(chMask)
                    .build()
                val trackBuilder = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(afmt)
                    .setBufferSizeInBytes(minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                }
                audioTrack = trackBuilder.build().apply { play() }
            }

            fun ensureDecoderConfigured(csd: ByteArray?): MediaCodec {
                decoder?.let { existing ->
                    if (decoderStarted) return existing
                }
                val dec = decoder ?: MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also {
                    decoder = it
                }
                val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, session.width, session.height).apply {
                    if (csd != null && csd.isNotEmpty()) {
                        setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                }
                try {
                    dec.configure(fmt, surface, null, 0)
                } catch (_: Throwable) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 0)
                    }
                    dec.configure(fmt, surface, null, 0)
                }
                dec.start()
                decoderStarted = true

                drainThread = Thread {
                    val info = MediaCodec.BufferInfo()
                    try {
                        while (running.get() && mirrorActive.get() && !Thread.currentThread().isInterrupted) {
                            val outIdx = dec.dequeueOutputBuffer(info, 12_000L)
                            if (outIdx >= 0) {
                                dec.releaseOutputBuffer(outIdx, true)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }.apply {
                    name = "TvMirrorDecoderOut"
                    isDaemon = true
                    start()
                }
                return dec
            }

            val inp = session.input
            session.socket.soTimeout = 15000

            while (running.get() && mirrorActive.get()) {
                val pktType = inp.readByte()
                when (pktType) {
                    TvProjectionProtocol.PKT_VIDEO_CONFIG -> {
                        val len = inp.readInt().coerceIn(0, 1024 * 1024)
                        val cfg = ByteArray(len)
                        if (len > 0) inp.readFully(cfg)
                        if (!decoderStarted) {
                            ensureDecoderConfigured(cfg)
                        } else if (cfg.isNotEmpty()) {
                            val dec = decoder ?: continue
                            val idx = dec.dequeueInputBuffer(15_000L)
                            if (idx >= 0) {
                                dec.getInputBuffer(idx)?.apply {
                                    clear()
                                    put(cfg)
                                }
                                dec.queueInputBuffer(idx, 0, cfg.size, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                            }
                        }
                    }
                    TvProjectionProtocol.PKT_VIDEO_FRAME -> {
                        val flags = inp.readInt()
                        val ptsUs = inp.readLong()
                        val len = inp.readInt().coerceIn(0, 8 * 1024 * 1024)
                        val frame = ByteArray(len)
                        if (len > 0) inp.readFully(frame)
                        val dec = ensureDecoderConfigured(null)
                        val idx = dec.dequeueInputBuffer(25_000L)
                        if (idx >= 0) {
                            val buf = dec.getInputBuffer(idx)
                            if (buf != null) {
                                buf.clear()
                                if (buf.capacity() >= len) {
                                    buf.put(frame)
                                    dec.queueInputBuffer(idx, 0, len, ptsUs, flags)
                                } else {
                                    dec.queueInputBuffer(idx, 0, 0, ptsUs, 0)
                                }
                            }
                        }
                    }
                    TvProjectionProtocol.PKT_AUDIO_PCM -> {
                        val len = inp.readInt().coerceIn(0, 256 * 1024)
                        val pcm = ByteArray(len)
                        if (len > 0) inp.readFully(pcm)
                        audioTrack?.write(pcm, 0, len, AudioTrack.WRITE_NON_BLOCKING)
                    }
                    TvProjectionProtocol.PKT_STOP -> break
                    else -> break
                }
            }
        } catch (_: Throwable) {
        } finally {
            mirrorActive.set(false)
            runCatching { drainThread?.interrupt() }
            runCatching { session.socket.close() }
            if (activeMirrorSession === session) {
                activeMirrorSession = null
            }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { audioTrack?.stop() }
            runCatching { audioTrack?.release() }
            runOnUiThread {
                if (!isFinishing && !isDestroyed && retroView == null) {
                    mirrorContainer.visibility = View.GONE
                    waitOverlay.visibility = View.VISIBLE
                    statusView.text = "Трансляция завершена · Готов к следующему подключению"
                }
            }
        }
    }

    private fun stopCurrentMirrorSession() {
        mirrorActive.set(false)
        runCatching { activeMirrorSession?.socket?.close() }
        activeMirrorSession = null
    }

    private fun openMirrorTvMenu() {
        if (menuOpen) return
        menuOpen = true
        val opts = listOf(
            RetroHostHelper.DarkMenuOption("Продолжить просмотр", accentHex = UiKit.EMERALD) {},
            RetroHostHelper.DarkMenuOption(
                if (mirrorWideMode) "Формат экрана: 4:3 (Оригинал PS1)" else "Формат экрана: 16:9 (На весь экран)",
                accentHex = UiKit.PS_BLUE
            ) {
                toggleMirrorAspectRatio()
            },
            RetroHostHelper.DarkMenuOption("Отключиться в меню ТВ", accentHex = UiKit.CORAL_RED) {
                stopCurrentMirrorSession()
            }
        )
        RetroHostHelper.showDarkActionDialog(
            context = this,
            title = activeMirrorSession?.title ?: "Стрим с телефона",
            subtitle = "Управление идёт на телефоне · Нажмите OK для переключения 4:3 ↔ 16:9",
            accentHex = UiKit.PS_INDIGO,
            options = opts,
            onDismiss = { menuOpen = false }
        )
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
        stopCurrentMirrorSession()
        mirrorContainer.visibility = View.GONE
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
        if (!menuOpen && mirrorActive.get() && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) {
                toggleMirrorAspectRatio()
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_MENU) {
                openMirrorTvMenu()
                return true
            }
        }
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
        stopCurrentMirrorSession()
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
