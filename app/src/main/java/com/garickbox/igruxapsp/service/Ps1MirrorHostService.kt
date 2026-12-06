package com.garickbox.igruxapsp.service

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.view.Surface
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.garickbox.igruxapsp.core.BiosManager
import com.garickbox.igruxapsp.core.PadButtons
import com.garickbox.igruxapsp.net.TvProjectionProtocol
import com.garickbox.igruxapsp.rom.RomEntry
import com.garickbox.igruxapsp.rom.RomRepository
import com.garickbox.igruxapsp.ui.RetroHostHelper
import com.garickbox.igruxapsp.ui.ShaderPreset
import com.garickbox.igruxapsp.ui.TvMirrorControllerActivity
import com.swordfish.libretrodroid.GLRetroView
import com.swordfish.libretrodroid.LibretroDroid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.DataOutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

data class MirrorHostStatus(
    val running: Boolean = false,
    val title: String = "",
    val hostName: String = "",
    val statusText: String = "Инициализация...",
    val fps: Int = 0,
    val kbps: Int = 0,
    val hasAudio: Boolean = false,
    val dualShockMode: Boolean = true,
    val discCount: Int = 1,
    val currentDisc: Int = 1,
    val errorMessage: String? = null
)

class Ps1MirrorHostService : Service() {

    companion object {
        const val ACTION_START = "com.garickbox.igruxapsp.action.MIRROR_START"
        const val ACTION_STOP = "com.garickbox.igruxapsp.action.MIRROR_STOP"
        const val EXTRA_ROM_ID = "extra_rom_id"
        const val EXTRA_HOST_IP = "extra_host_ip"
        const val EXTRA_HOST_PORT = "extra_host_port"
        const val EXTRA_HOST_NAME = "extra_host_name"
        const val EXTRA_STREAM_WIDTH = "extra_stream_width"
        const val EXTRA_STREAM_HEIGHT = "extra_stream_height"
        const val EXTRA_PROJ_CODE = "extra_proj_code"
        const val EXTRA_PROJ_DATA = "extra_proj_data"

        private const val NOTIF_CHANNEL_ID = "igruxa_psp_mirror"
        private const val NOTIF_ID = 4591
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val EGL_OPENGL_ES3_BIT = 0x0040

        @Volatile
        var activeHost: Ps1MirrorHostService? = null
            private set

        private val _status = MutableStateFlow(MirrorHostStatus())
        val status: StateFlow<MirrorHostStatus> = _status

        fun isCurrentlyRunning(): Boolean = activeHost?.streaming?.get() == true
    }

    private val streaming = AtomicBoolean(false)
    private val controlQueue = ConcurrentLinkedQueue<Runnable>()
    private val sendLock = Any()

    private var repo: RomRepository? = null
    private var currentRom: RomEntry? = null
    private var hostIp = ""
    private var hostPort = TvProjectionProtocol.TCP_GAME_PORT
    private var hostName = "Android TV"
    private var streamW = 960
    private var streamH = 720
    private var shaderPreset = ShaderPreset.NEON_2X_SHARP
    private var dualShockMode = true

    private var socket: Socket? = null
    private var outStream: DataOutputStream? = null
    private var videoEncoder: MediaCodec? = null
    private var encoderInputSurface: Surface? = null
    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var glThread: Thread? = null
    private var drainThread: Thread? = null
    private var audioThread: Thread? = null

    private var callbackView: GLRetroView? = null
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var lastConfigSent: ByteArray? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeHost = this
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopMirrorAndExit()
            return START_NOT_STICKY
        }

        val romId = intent?.getStringExtra(EXTRA_ROM_ID).orEmpty()
        hostIp = intent?.getStringExtra(EXTRA_HOST_IP).orEmpty()
        hostPort = intent?.getIntExtra(EXTRA_HOST_PORT, TvProjectionProtocol.TCP_GAME_PORT) ?: TvProjectionProtocol.TCP_GAME_PORT
        hostName = intent?.getStringExtra(EXTRA_HOST_NAME) ?: "Android TV"
        streamW = (intent?.getIntExtra(EXTRA_STREAM_WIDTH, 960) ?: 960).coerceIn(640, 1280)
        streamH = (intent?.getIntExtra(EXTRA_STREAM_HEIGHT, 720) ?: 720).coerceIn(480, 960)

        val projCode = intent?.getIntExtra(EXTRA_PROJ_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val projData: Intent? = intent?.getParcelableExtra(EXTRA_PROJ_DATA)

        val localRepo = RomRepository(this)
        repo = localRepo
        val found = localRepo.listRoms().firstOrNull { it.id == romId }
        if (found == null || !found.fileExists() || hostIp.isBlank()) {
            _status.value = MirrorHostStatus(running = false, errorMessage = "Игра или IP телевизора не найдены")
            stopSelf()
            return START_NOT_STICKY
        }
        currentRom = found

        startSafeForeground(found.title, withProjection = false)

        if (streaming.getAndSet(true)) {
            return START_NOT_STICKY
        }

        _status.value = MirrorHostStatus(
            running = true,
            title = found.title,
            hostName = hostName,
            statusText = "Подключение к $hostName ($hostIp)...",
            dualShockMode = dualShockMode
        )

        acquireLocks()
        launchMirrorEngine(found, projCode, projData)
        return START_NOT_STICKY
    }

    private fun startSafeForeground(title: String, withProjection: Boolean) {
        val openIntent = Intent(this, TvMirrorControllerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            putExtra(TvMirrorControllerActivity.EXTRA_ROM_ID, currentRom?.id.orEmpty())
            putExtra(TvMirrorControllerActivity.EXTRA_HOST_IP, hostIp)
            putExtra(TvMirrorControllerActivity.EXTRA_HOST_NAME, hostName)
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val contentPi = PendingIntent.getActivity(this, 10, openIntent, piFlags)
        val stopIntent = Intent(this, Ps1MirrorHostService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(this, 11, stopIntent, piFlags)

        val notif: Notification = NotificationCompat.Builder(this, NOTIF_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("IGRUXA PSP · Стрим на $hostName")
            .setContentText("PS1 в фоне: $title · Геймпад на телефоне")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Остановить", stopPi)
            .build()

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (withProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            }
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notif, fgsType)
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(NOTIF_CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    NOTIF_CHANNEL_ID,
                    "PS1 Трансляция на ТВ",
                    NotificationManager.IMPORTANCE_LOW
                )
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IGRUXA_PSP:MirrorWake")?.apply {
                setReferenceCounted(false)
                acquire(6L * 60L * 60L * 1000L)
            }
        }
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(mode, "IGRUXA_PSP:MirrorWifi")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun launchMirrorEngine(rom: RomEntry, projCode: Int, projData: Intent?) {
        val bootThread = Thread {
            try {
                val wantsAudio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    projCode == Activity.RESULT_OK &&
                    projData != null

                var audioReady = false
                if (wantsAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    runCatching {
                        startSafeForeground(rom.title, withProjection = true)
                        val mpm = getSystemService(MediaProjectionManager::class.java)
                        mediaProjection = mpm?.getMediaProjection(projCode, projData!!)
                        audioReady = setupAudioCapture()
                    }
                }

                if (!setupVideoEncoderWithFallback()) {
                    error("Не удалось запустить аппаратный H.264 кодек на телефоне")
                }

                val (sock, out) = TvProjectionProtocol.openMirrorHandshake(
                    host = hostIp,
                    port = hostPort,
                    title = rom.title,
                    width = streamW,
                    height = streamH,
                    fps = 60,
                    hasAudio = audioReady,
                    sampleRate = 44100,
                    channels = 2
                )
                socket = sock
                outStream = out

                startEncoderDrainThread()
                if (audioReady) {
                    startAudioStreamThread()
                }
                startEmulationGlThread(rom, audioReady)
            } catch (t: Throwable) {
                if (streaming.get()) {
                    _status.value = _status.value.copy(
                        running = false,
                        errorMessage = t.message ?: "Не удалось подключиться к $hostName ($hostIp)"
                    )
                }
                cleanupResources()
            }
        }
        bootThread.name = "MirrorBootThread"
        bootThread.start()
    }

    private fun setupVideoEncoderWithFallback(): Boolean {
        val candidates = listOf(streamW to streamH, 640 to 480)
        for ((w, h) in candidates) {
            for (useLowLatency in listOf(true, false)) {
                try {
                    val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        setInteger(MediaFormat.KEY_BIT_RATE, if (w >= 960) 4_500_000 else 3_000_000)
                        setInteger(MediaFormat.KEY_FRAME_RATE, 60)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        if (useLowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        }
                    }
                    val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    val surf = enc.createInputSurface()
                    enc.start()
                    videoEncoder = enc
                    encoderInputSurface = surf
                    streamW = w
                    streamH = h
                    return true
                } catch (_: Throwable) {
                }
            }
        }
        return false
    }

    @SuppressLint("MissingPermission")
    private fun setupAudioCapture(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val proj = mediaProjection ?: return false
        return runCatching {
            val config = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .addMatchingUid(android.os.Process.myUid())
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(44100)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(44100, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(3528)
            val rec = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(minBuf * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                false
            } else {
                audioRecord = rec
                true
            }
        }.getOrDefault(false)
    }

    private fun startAudioStreamThread() {
        val rec = audioRecord ?: return
        audioThread = Thread {
            try {
                rec.startRecording()
                val chunk = ByteArray(1764) // ~10ms @ 44.1kHz stereo 16-bit
                while (streaming.get()) {
                    val n = rec.read(chunk, 0, chunk.size)
                    if (n > 0) {
                        sendPacket(TvProjectionProtocol.PKT_AUDIO_PCM, 0, 0L, chunk, n)
                    } else if (n < 0) {
                        break
                    }
                }
            } catch (_: Throwable) {
            }
        }.apply {
            name = "MirrorAudioThread"
            isDaemon = true
            start()
        }
    }

    private fun startEncoderDrainThread() {
        val enc = videoEncoder ?: return
        drainThread = Thread {
            val info = MediaCodec.BufferInfo()
            var statStartMs = System.currentTimeMillis()
            var framesInSec = 0
            var bytesInSec = 0L
            try {
                while (streaming.get()) {
                    val outIdx = enc.dequeueOutputBuffer(info, 12_000L)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        extractCodecConfig(enc.outputFormat)?.let { cfg ->
                            sendCodecConfigIfChanged(cfg)
                        }
                    } else if (outIdx >= 0) {
                        val buf = enc.getOutputBuffer(outIdx)
                        if (buf != null && info.size > 0) {
                            val data = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            buf.get(data)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                sendCodecConfigIfChanged(data)
                            } else {
                                sendPacket(
                                    TvProjectionProtocol.PKT_VIDEO_FRAME,
                                    info.flags,
                                    info.presentationTimeUs,
                                    data,
                                    data.size
                                )
                                framesInSec++
                                bytesInSec += data.size
                                val now = System.currentTimeMillis()
                                if (now - statStartMs >= 1000L) {
                                    val elapsed = maxOf(1L, now - statStartMs)
                                    val fps = ((framesInSec * 1000L) / elapsed).toInt()
                                    val kbps = ((bytesInSec * 8L) / elapsed).toInt()
                                    val cur = _status.value
                                    _status.value = cur.copy(
                                        fps = fps,
                                        kbps = kbps,
                                        statusText = "Стрим на $hostName · $fps FPS · ${kbps / 1000.0} Мбит/с"
                                    )
                                    statStartMs = now
                                    framesInSec = 0
                                    bytesInSec = 0L
                                }
                            }
                        }
                        enc.releaseOutputBuffer(outIdx, false)
                    }
                }
            } catch (t: Throwable) {
                if (streaming.get()) {
                    _status.value = _status.value.copy(
                        running = false,
                        errorMessage = "Соединение с ТВ прервано: ${t.message}"
                    )
                    streaming.set(false)
                }
            }
        }.apply {
            name = "MirrorEncoderDrain"
            isDaemon = true
            start()
        }
    }

    private fun extractCodecConfig(format: MediaFormat): ByteArray? {
        val csd0 = if (format.containsKey("csd-0")) format.getByteBuffer("csd-0") else null
        val csd1 = if (format.containsKey("csd-1")) format.getByteBuffer("csd-1") else null
        if (csd0 == null && csd1 == null) return null
        val b0 = csd0?.let { copyRemaining(it) } ?: ByteArray(0)
        val b1 = csd1?.let { copyRemaining(it) } ?: ByteArray(0)
        return b0 + b1
    }

    private fun copyRemaining(bb: ByteBuffer): ByteArray {
        val dup = bb.duplicate()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        return arr
    }

    private fun sendCodecConfigIfChanged(cfg: ByteArray) {
        if (cfg.isEmpty()) return
        val prev = lastConfigSent
        if (prev != null && prev.contentEquals(cfg)) return
        lastConfigSent = cfg
        sendPacket(TvProjectionProtocol.PKT_VIDEO_CONFIG, 0, 0L, cfg, cfg.size)
    }

    private fun sendPacket(type: Byte, flags: Int, ptsUs: Long, data: ByteArray, length: Int) {
        val out = outStream ?: return
        synchronized(sendLock) {
            out.writeByte(type.toInt())
            when (type) {
                TvProjectionProtocol.PKT_VIDEO_CONFIG -> {
                    out.writeInt(length)
                    out.write(data, 0, length)
                }
                TvProjectionProtocol.PKT_VIDEO_FRAME -> {
                    out.writeInt(flags)
                    out.writeLong(ptsUs)
                    out.writeInt(length)
                    out.write(data, 0, length)
                }
                TvProjectionProtocol.PKT_AUDIO_PCM -> {
                    out.writeInt(length)
                    out.write(data, 0, length)
                }
            }
            out.flush()
        }
    }

    private fun startEmulationGlThread(rom: RomEntry, hasAudio: Boolean) {
        val localRepo = repo ?: return
        glThread = Thread({
            try {
                val glesVersion = RetroHostHelper.getGlesVersion(this@Ps1MirrorHostService)
                initEgl(glesVersion)

                val data = RetroHostHelper.buildRetroViewData(
                    context = this@Ps1MirrorHostService,
                    repo = localRepo,
                    rom = rom,
                    shaderPreset = shaderPreset,
                    rumbleEnabled = false
                )
                var createdView: GLRetroView? = null
                var createdOwner: LifecycleOwner? = null
                val initLatch = CountDownLatch(1)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    runCatching {
                        val owner = object : LifecycleOwner {
                            private val reg = LifecycleRegistry(this).apply { currentState = Lifecycle.State.CREATED }
                            override val lifecycle: Lifecycle get() = reg
                        }
                        createdOwner = owner
                        createdView = GLRetroView(this@Ps1MirrorHostService, data)
                    }
                    initLatch.countDown()
                }
                initLatch.await(3L, TimeUnit.SECONDS)
                val view = createdView ?: error("Не удалось создать GLRetroView")
                val dummyOwner = createdOwner ?: error("Не удалось создать LifecycleOwner")
                view.onCreate(dummyOwner)
                callbackView = view

                LibretroDroid.loadGameFromPath(rom.filePath)
                data.saveRAMState?.let {
                    LibretroDroid.unserializeSRAM(it)
                    data.saveRAMState = null
                }
                LibretroDroid.onSurfaceCreated()
                LibretroDroid.onSurfaceChanged(streamW, streamH)
                LibretroDroid.setControllerType(
                    0,
                    if (dualShockMode) PadButtons.RETRO_DEVICE_PS1_DUALSHOCK else PadButtons.RETRO_DEVICE_PS1_DIGITAL
                )
                LibretroDroid.setControllerType(
                    1,
                    if (dualShockMode) PadButtons.RETRO_DEVICE_PS1_DUALSHOCK else PadButtons.RETRO_DEVICE_PS1_DIGITAL
                )
                LibretroDroid.resume()

                val discs = runCatching { LibretroDroid.availableDisks() }.getOrDefault(1).coerceAtLeast(1)
                val curDisc = runCatching { LibretroDroid.currentDisk() + 1 }.getOrDefault(1)
                _status.value = _status.value.copy(
                    running = true,
                    hasAudio = hasAudio,
                    discCount = discs,
                    currentDisc = curDisc,
                    statusText = "Трансляция на $hostName активна"
                )

                val frameNs = 16_683_350L
                var nextFrameAtNs = System.nanoTime()
                while (streaming.get()) {
                    while (true) {
                        val task = controlQueue.poll() ?: break
                        runCatching { task.run() }
                    }
                    GLES20.glViewport(0, 0, streamW, streamH)
                    LibretroDroid.step(view)
                    val ptsNs = System.nanoTime()
                    EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
                    EGL14.eglSwapBuffers(eglDisplay, eglSurface)

                    nextFrameAtNs += frameNs
                    val sleepNs = nextFrameAtNs - System.nanoTime()
                    if (sleepNs > 1_000_000L) {
                        Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
                    } else if (sleepNs < -frameNs * 4L) {
                        nextFrameAtNs = System.nanoTime()
                    }
                }

                // Drain final save tasks & save SRAM cleanly on GLThread before exit
                while (true) {
                    val task = controlQueue.poll() ?: break
                    runCatching { task.run() }
                }
                saveSramBlockingOnGlThread()
            } catch (t: Throwable) {
                if (streaming.get()) {
                    _status.value = _status.value.copy(
                        running = false,
                        errorMessage = t.message ?: "Ошибка эмуляции PS1"
                    )
                }
            } finally {
                cleanupResources()
            }
        }, "GLThread-IgruxaMirror") // MUST start with "GLThread" for GLRetroView.runOnEmulationThread
        glThread?.priority = Thread.MAX_PRIORITY
        glThread?.start()
    }

    private fun initEgl(requestedGles: Int) {
        val surface = encoderInputSurface ?: error("Surface кодека не готов")
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) error("eglGetDisplay failed")
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) error("eglInitialize failed")

        val glesAttempts = if (requestedGles >= 3) listOf(3, 2) else listOf(2)
        var chosenConfig: EGLConfig? = null
        var chosenCtx: EGLContext = EGL14.EGL_NO_CONTEXT

        for (gles in glesAttempts) {
            val renderBit = if (gles >= 3) EGL_OPENGL_ES3_BIT else EGL14.EGL_OPENGL_ES2_BIT
            val attrLists = listOf(
                intArrayOf(
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 16,
                    EGL14.EGL_RENDERABLE_TYPE, renderBit,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE
                ),
                intArrayOf(
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 16,
                    EGL14.EGL_RENDERABLE_TYPE, renderBit,
                    EGL14.EGL_NONE
                )
            )
            for (attrs in attrLists) {
                val configs = arrayOfNulls<EGLConfig>(1)
                val numCfg = IntArray(1)
                if (EGL14.eglChooseConfig(eglDisplay, attrs, 0, configs, 0, 1, numCfg, 0) && numCfg[0] > 0) {
                    val cfg = configs[0] ?: continue
                    val ctx = EGL14.eglCreateContext(
                        eglDisplay, cfg, EGL14.EGL_NO_CONTEXT,
                        intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, gles, EGL14.EGL_NONE), 0
                    )
                    if (ctx != EGL14.EGL_NO_CONTEXT) {
                        chosenConfig = cfg
                        chosenCtx = ctx
                        break
                    }
                }
            }
            if (chosenCtx != EGL14.EGL_NO_CONTEXT) break
        }
        if (chosenConfig == null || chosenCtx == EGL14.EGL_NO_CONTEXT) error("Не удалось создать EGL контекст")

        eglContext = chosenCtx
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, chosenConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) error("eglCreateWindowSurface failed")
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) error("eglMakeCurrent failed")
    }

    private fun saveSramBlockingOnGlThread() {
        val r = repo ?: return
        val rom = currentRom ?: return
        runCatching {
            val bytes = LibretroDroid.serializeSRAM()
            if (bytes.isNotEmpty()) {
                r.getSramFile(rom.id).writeBytes(bytes)
            }
        }
    }

    fun sendKeyEvent(action: Int, keyCode: Int, port: Int = 0) {
        controlQueue.offer(Runnable { LibretroDroid.onKeyEvent(port, action, keyCode) })
    }

    fun sendMotionEvent(source: Int, xAxis: Float, yAxis: Float, port: Int = 0) {
        controlQueue.offer(Runnable { LibretroDroid.onMotionEvent(port, source, xAxis, yAxis) })
    }

    fun toggleDualShockMode(): Boolean {
        dualShockMode = !dualShockMode
        val type = if (dualShockMode) PadButtons.RETRO_DEVICE_PS1_DUALSHOCK else PadButtons.RETRO_DEVICE_PS1_DIGITAL
        controlQueue.offer(Runnable {
            LibretroDroid.setControllerType(0, type)
            LibretroDroid.setControllerType(1, type)
        })
        _status.value = _status.value.copy(dualShockMode = dualShockMode)
        return dualShockMode
    }

    fun applyShaderPreset(preset: ShaderPreset) {
        shaderPreset = preset
        controlQueue.offer(Runnable {
            callbackView?.let { RetroHostHelper.applyShaderPreset(it, preset) }
        })
    }

    fun changeDisk(indexZeroBased: Int) {
        controlQueue.offer(Runnable {
            LibretroDroid.changeDisk(indexZeroBased)
            val cur = runCatching { LibretroDroid.currentDisk() + 1 }.getOrDefault(indexZeroBased + 1)
            _status.value = _status.value.copy(currentDisc = cur)
        })
    }

    fun resetConsole() {
        controlQueue.offer(Runnable { LibretroDroid.reset() })
    }

    fun saveStateSlot(slot: Int, onDone: (Boolean) -> Unit) {
        val r = repo ?: return onDone(false)
        val rom = currentRom ?: return onDone(false)
        controlQueue.offer(Runnable {
            val ok = runCatching {
                val bytes = LibretroDroid.serializeState()
                if (bytes.isNotEmpty()) {
                    r.getStateFile(rom.id, slot).writeBytes(bytes)
                    true
                } else false
            }.getOrDefault(false)
            onDone(ok)
        })
    }

    fun loadStateSlot(slot: Int, onDone: (Boolean) -> Unit) {
        val r = repo ?: return onDone(false)
        val rom = currentRom ?: return onDone(false)
        val file = r.getStateFile(rom.id, slot)
        if (!file.exists()) return onDone(false)
        controlQueue.offer(Runnable {
            val ok = runCatching { LibretroDroid.unserializeState(file.readBytes()) }.getOrDefault(false)
            onDone(ok)
        })
    }

    fun saveSramNow() {
        controlQueue.offer(Runnable { saveSramBlockingOnGlThread() })
    }

    fun stopMirrorAndExit() {
        if (!streaming.getAndSet(false)) {
            cleanupResources()
            return
        }
        val latch = CountDownLatch(1)
        controlQueue.offer(Runnable {
            saveSramBlockingOnGlThread()
            latch.countDown()
        })
        Thread {
            runCatching { latch.await(600L, TimeUnit.MILLISECONDS) }
            runCatching { glThread?.join(700L) }
            cleanupResources()
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                exitProcess(0)
            }, 150L)
        }.start()
    }

    private val cleaned = AtomicBoolean(false)

    private fun cleanupResources() {
        if (!cleaned.compareAndSet(false, true)) return
        streaming.set(false)
        runCatching {
            synchronized(sendLock) {
                outStream?.writeByte(TvProjectionProtocol.PKT_STOP.toInt())
                outStream?.flush()
            }
        }
        runCatching { socket?.close() }
        socket = null
        outStream = null

        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null

        runCatching { videoEncoder?.stop() }
        runCatching { videoEncoder?.release() }
        videoEncoder = null
        runCatching { encoderInputSurface?.release() }
        encoderInputSurface = null

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            runCatching { EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) }
            if (eglSurface != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
            if (eglContext != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
            runCatching { EGL14.eglTerminate(eglDisplay) }
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE

        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null

        _status.value = _status.value.copy(running = false)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        activeHost = null
        cleanupResources()
        super.onDestroy()
    }
}
