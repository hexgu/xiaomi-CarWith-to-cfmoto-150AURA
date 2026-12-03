package com.example.carwithin

import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent

/**
 * 车把按键桥（春风 150AURA / CarWith）。
 *
 * <p>参考结论（OpenCfMoto 在 CFMOTO 实车验证 + carone 的 CarLife 硬按键实现）：
 * 车把按键<b>不经过 PXC/Wi-Fi 投屏链路</b>，而是在手机与车机配对蓝牙后以 AVRCP 送达手机：
 * <ul>
 *   <li>▲/▼ 通常是 <b>AVRCP 绝对音量</b> —— 系统只改 STREAM_MUSIC 音量，不产生按键事件，
 *       只能观察音量跳变的方向。开启时把音量固定在用户当前档位，读出方向后立即复位。</li>
 *   <li>OK/ENT 是 AVRCP 播放/暂停，◀/▶ 是上一曲/下一曲，由本类注册的 MediaSession 接收。</li>
 * </ul>
 * 识别出单按后，用 CarLife 车机端硬按键枚举（0x68008，keycode 字段）经 TOUCH 通道转发给手机端
 * CarWith/Car+。1.8.2 起默认用官方枚举（见 [HandlebarMapping]），并在诊断页保留“Android 码”对照；
 * 另有“触摸滑动”模式，把 ▲/▼ 合成成滑动，用于高德这类纯触摸界面。
 *
 * <p>只在春风车型、CarLife 会话运行时启用；关闭后完全恢复系统音量与媒体键行为。
 * 所有事件都写入 DevLog，供没有实车时按日志确认 150AURA 到底发了什么。
 */
internal class HandlebarBridge(
    context: Context,
    private val log: (String) -> Unit,
    private val sendKey: (Int) -> Boolean,
    /** 触摸模式用：把 ▲/▼ 合成成纵向滑动（action, 归一化 x, 归一化 y）。 */
    private val sendTouch: (Int, Float, Float) -> Unit = { _, _, _ -> },
) {
    companion object {
        private const val PREFS = "handlebar"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_MODE = "mode"
        private const val KEY_SWAP = "swap"
        private const val KEY_RESTORE = "restore_volume"
        private const val KEY_PROTOCOL = "key_protocol"

        private const val TAP_WINDOW_MS = 350L
        private const val HOLD_MS = 600L
        private const val VOLUME_END_MS = 600L

        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

        fun storedMode(context: Context): String =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_MODE, HandlebarMapping.MODE_NAV)
                ?: HandlebarMapping.MODE_NAV

        fun storedProtocol(context: Context): String =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PROTOCOL, HandlebarMapping.PROTOCOL_CARLIFE)
                ?: HandlebarMapping.PROTOCOL_CARLIFE

        fun storeEnabled(context: Context, on: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()
        }

        fun storeMode(context: Context, mode: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_MODE, mode).apply()
        }

        fun storeProtocol(context: Context, protocol: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_PROTOCOL, protocol).apply()
        }
    }

    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private var session: MediaSession? = null
    private var observer: ContentObserver? = null
    private var running = false

    private var userVolume = -1
    private var pinnedVolume = -1
    private var lastSeenVolume = -1
    private var volumeSetErrorLogged = false
    @Volatile private var ignoreVolume = false
    private var volumeRestore = true

    // 音量方向窗口（▲/▼ 没有抬起事件，只能按“最后一步后静默”判定）
    private var volUp = true
    private var volSteps = 0
    private var volHold = false
    private var volPending: Runnable? = null

    // 媒体键 单按/双击/长按
    private var downAt = 0L
    private var longFired = false
    private var activeHeld: Held? = null
    private val pendingTap = HashMap<HandlebarGesture, Runnable>()

    private class Held(
        val single: HandlebarGesture,
        val doubleG: HandlebarGesture,
        val longG: HandlebarGesture,
        val name: String,
    )

    private val heldOk = Held(HandlebarGesture.OK, HandlebarGesture.OK_DOUBLE, HandlebarGesture.OK_LONG, "确认")
    private val heldUp = Held(HandlebarGesture.UP, HandlebarGesture.UP_DOUBLE, HandlebarGesture.UP_LONG, "上翻")
    private val heldDown = Held(HandlebarGesture.DOWN, HandlebarGesture.DOWN_DOUBLE, HandlebarGesture.DOWN_LONG, "下翻")

    fun isRunning(): Boolean = running
    fun mode(): String = storedMode(app)
    fun protocol(): String = storedProtocol(app)
    private fun swap(): Boolean = prefs.getBoolean(KEY_SWAP, false)

    fun start() {
        if (running) return
        if (!isEnabled(app)) {
            log("车把按键控制已关闭，未启用")
            return
        }
        if (audio == null) {
            log("车把按键桥无法启动：没有 AudioManager")
            return
        }
        running = true
        volumeRestore = prefs.getBoolean(KEY_RESTORE, true)
        pinVolume()
        startObserver()
        startSession()
        log("车把按键桥已启动：模式=" + HandlebarMapping.modeTitle(mode()) +
            "，音量固定 " + pinnedVolume + "/" + maxVolume() + "（原 " + userVolume + "）")
        logAudioRoute()
    }

    fun stop() {
        if (!running) return
        running = false
        stopSession()
        stopObserver()
        restoreUserVolume()
        log("车把按键桥已停止，音量已恢复")
    }

    fun setEnabled(on: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, on).apply()
        if (on) start() else stop()
        log("车把按键控制已" + (if (on) "开启" else "关闭"))
    }

    fun setMode(mode: String) {
        prefs.edit().putString(KEY_MODE, mode).apply()
        log("车把映射模式切换为：" + HandlebarMapping.modeTitle(mode))
    }

    // ---------------------------------------------------------------- 音量方向

    private fun maxVolume(): Int = audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15

    private fun pinVolume() {
        val max = maxVolume()
        if (max <= 2) {
            log("音乐音量档位过少（max=" + max + "），无法用车把音量方向识别按键")
            pinnedVolume = -1
            return
        }
        if (userVolume < 0) userVolume = audio!!.getStreamVolume(AudioManager.STREAM_MUSIC)
        // 固定在用户档位附近但离两端至少 2 档：车把用「绝对音量」上报，贴着 0 或最大档时
        // 另一方向可能根本不变（实车日志里 149→150 反复出现就是贴顶），留出双向余量。
        val floor = if (max >= 6) 2 else 1
        val ceiling = if (max >= 6) max - 2 else max - 1
        pinnedVolume = userVolume.coerceIn(floor, ceiling)
        setVolumeIgnoring(pinnedVolume)
    }

    private fun setVolumeIgnoring(level: Int) {
        ignoreVolume = true
        runCatching { audio?.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0) }
            .onFailure {
                if (!volumeSetErrorLogged) {
                    volumeSetErrorLogged = true
                    log("设置音乐音量失败：" + it.javaClass.simpleName + " " + (it.message ?: "") +
                        "（没有 MODIFY_AUDIO_SETTINGS 或系统限制）")
                }
            }
        main.postDelayed({ ignoreVolume = false }, 150)
    }

    private fun restoreUserVolume() {
        if (volumeRestore && userVolume >= 0) {
            setVolumeIgnoring(userVolume)
            userVolume = -1
        }
        pinnedVolume = -1
    }

    private fun startObserver() {
        if (observer != null) return
        val obs = object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean) {
                if (!running || ignoreVolume || pinnedVolume < 0) return
                val now = audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: return
                if (now == pinnedVolume) return
                val jump = now - pinnedVolume
                if (jump == 0) return
                val up = jump > 0
                lastSeenVolume = now
                // 先复位，避免按住的连续步进把基准越推越偏
                setVolumeIgnoring(pinnedVolume)
                log("车把音量跳变 " + (if (up) "+" else "") + jump + "（" + pinnedVolume + "→" + now + "）→ " + if (up) "上" else "下")
                onVolumeStep(up, kotlin.math.abs(jump))
            }
        }
        runCatching {
            app.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, obs)
            observer = obs
        }.onFailure { log("音量监听注册失败：" + it.message) }
    }

    private fun stopObserver() {
        observer?.let { runCatching { app.contentResolver.unregisterContentObserver(it) } }
        observer = null
        volPending?.let { main.removeCallbacks(it) }
        volPending = null
        volSteps = 0
        volHold = false
    }

    private fun onVolumeStep(up: Boolean, steps: Int) {
        if (volSteps == 0 || up != volUp) {
            volUp = up
            volSteps = 0
            volHold = false
        }
        volSteps += steps
        if (volSteps >= 3) {
            volHold = true
            volPending?.let { main.removeCallbacks(it) }
            volPending = null
            scheduleVolumeEnd(VOLUME_END_MS)
            return
        }
        scheduleVolumeEnd(TAP_WINDOW_MS)
    }

    private fun scheduleVolumeEnd(delayMs: Long) {
        volPending?.let { main.removeCallbacks(it) }
        val r = Runnable { onVolumeWindowEnd() }
        volPending = r
        main.postDelayed(r, delayMs)
    }

    private fun onVolumeWindowEnd() {
        volPending = null
        val steps = volSteps
        val up = volUp
        val hold = volHold
        volSteps = 0
        volHold = false
        if (hold) {
            // 按住：当作有意调音量，不触发按键；但必须把基准真正写回去。
            // 否则音量停在 0/最大档时，车机下一次同值上报会被上面的 “now == pinnedVolume”
            // 静默吃掉，另一方向永远收不到按键（1.8.0 实车日志：按住 ▼ 到 0 后 ▲ 全部失效）。
            val held = if (lastSeenVolume >= 0) lastSeenVolume else (audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: userVolume)
            userVolume = held
            pinnedVolume = held.coerceIn(1, (maxVolume() - 1).coerceAtLeast(1))
            setVolumeIgnoring(pinnedVolume)
            log("车把按住 → 音量 " + userVolume + "/" + maxVolume() + "，基准写回 " + pinnedVolume + "（不触发按键）")
            return
        }
        if (steps <= 0) return
        if (steps == 2) fire(if (up) HandlebarGesture.UP_DOUBLE else HandlebarGesture.DOWN_DOUBLE)
        else fire(if (up) HandlebarGesture.UP else HandlebarGesture.DOWN)
        // 捕获期间保持在固定档位（只在停止时还原用户音量），保证下一次按键仍有双向余量。
    }

    // ---------------------------------------------------------------- MediaSession

    private fun startSession() {
        if (session != null) return
        try {
            val s = MediaSession(app, "CarWithin-handlebar")
            s.setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
            )
            val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_STOP
            s.setPlaybackState(
                PlaybackState.Builder().setActions(actions)
                    .setState(PlaybackState.STATE_PLAYING, 0L, 1f).build()
            )
            s.setCallback(object : MediaSession.Callback() {
                @Suppress("DEPRECATION")
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    if (event == null) return super.onMediaButtonEvent(mediaButtonIntent)
                    handleKey(event)
                    return true
                }

                override fun onPlay() = tapOrDouble(heldOk)
                override fun onPause() = tapOrDouble(heldOk)
                override fun onSkipToNext() = tapOrDouble(heldDown)
                override fun onSkipToPrevious() = tapOrDouble(heldUp)
            }, main)
            s.isActive = true
            session = s
            log("车把 MediaSession 已开启，可接收车机 AVRCP 媒体键")
        } catch (error: Throwable) {
            log("MediaSession 创建失败（媒体键不可用）：" + error.message)
        }
    }

    private fun stopSession() {
        session?.let {
            runCatching {
                it.isActive = false
                it.release()
            }
        }
        session = null
        activeHeld = null
        downAt = 0L
        longFired = false
        pendingTap.values.forEach { main.removeCallbacks(it) }
        pendingTap.clear()
    }

    private fun heldFor(keyCode: Int): Held? = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> heldOk
        KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> heldDown
        KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND -> heldUp
        else -> null
    }

    private fun handleKey(event: KeyEvent) {
        val code = event.keyCode
        val name = KeyEvent.keyCodeToString(code)
        if (event.action == KeyEvent.ACTION_DOWN) {
            log("车把媒体键按下 " + name + " (code=" + code + ")" +
                if (event.repeatCount > 0) " repeat=" + event.repeatCount else "")
            // 少数车把/蓝牙键盘会直接发方向类按键：按当前协议翻译后再发，别把 Android 码原样塞进 CarLife 枚举。
            if (isDirectKey(code)) {
                val forwarded = if (protocol() == HandlebarMapping.PROTOCOL_ANDROID) code
                else HandlebarMapping.fromAndroidKeyCode(code) ?: code
                fireKeyCode(forwarded, name)
                return
            }
            val held = heldFor(code) ?: return
            if (event.repeatCount > 0) {
                if (!longFired && HandlebarMapping.keyCode(mode(), held.longG, swap(), protocol()) != null) {
                    longFired = true
                    activeHeld = held
                    fire(held.longG)
                }
                return
            }
            if (activeHeld === held && downAt != 0L) return
            activeHeld = held
            downAt = android.os.SystemClock.elapsedRealtime()
            longFired = false
            return
        }
        if (event.action == KeyEvent.ACTION_UP) {
            log("车把媒体键抬起 " + name + " (code=" + code + ")")
            if (isDirectKey(code)) return
            val held = heldFor(code) ?: return
            val heldMs = if (downAt == 0L) 0L else android.os.SystemClock.elapsedRealtime() - downAt
            val wasLong = longFired
            activeHeld = null
            downAt = 0L
            longFired = false
            if (wasLong) return
            if (heldMs >= HOLD_MS) {
                fire(held.longG)
                return
            }
            tapOrDouble(held)
        }
    }

    private fun isDirectKey(code: Int): Boolean = when (code) {
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_TAB -> true
        else -> false
    }

    private fun tapOrDouble(held: Held) {
        val pending = pendingTap.remove(held.single)
        if (pending != null) {
            main.removeCallbacks(pending)
            fire(held.doubleG)
            return
        }
        val r = Runnable {
            pendingTap.remove(held.single)
            fire(held.single)
        }
        pendingTap[held.single] = r
        main.postDelayed(r, TAP_WINDOW_MS)
    }

    // ---------------------------------------------------------------- 发送

    private fun fire(gesture: HandlebarGesture) {
        if (mode() == HandlebarMapping.MODE_SCROLL) {
            fireScroll(gesture)
            return
        }
        val code = HandlebarMapping.keyCode(mode(), gesture, swap(), protocol())
        if (code == null) {
            log("车把 " + HandlebarMapping.label(gesture) + " 在当前模式未映射，忽略")
            return
        }
        fireKeyCode(code, HandlebarMapping.label(gesture))
    }

    private fun fireKeyCode(code: Int, label: String? = null) {
        val ok = sendKey(code)
        val protocol = protocol()
        log("车把" + (if (label != null) "「" + label + "」" else "") + " → CarLife 硬按键 0x68008 code=0x" +
            Integer.toHexString(code) + " (" + HandlebarMapping.codeName(code, protocol) + "，" +
            HandlebarMapping.protocolTitle(protocol) + ") " + (if (ok) "已发送" else "发送失败（CarLife 未就绪）"))
    }

    /**
     * 触摸模式：▲/▼ 合成成一次纵向滑动。150AURA 的 ▲/▼ 只经 AVRCP 绝对音量到达手机，
     * 而 CarWith 投的界面是纯触摸界面（高德、微信等都不吃方向键焦点），滑动是唯一通用的操控方式。
     */
    private fun fireScroll(gesture: HandlebarGesture) {
        val amount = HandlebarMapping.scrollAmount(gesture, swap())
        if (amount == null) {
            log("车把 " + HandlebarMapping.label(gesture) + " 在触摸模式未映射，忽略")
            return
        }
        val steps = 6
        val center = 0.5f
        val startY = (center - amount / 2f).coerceIn(0.05f, 0.95f)
        val endY = (center + amount / 2f).coerceIn(0.05f, 0.95f)
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val y = startY + (endY - startY) * t
            val action = when (i) {
                0 -> 0 // ACTION_DOWN
                steps -> 1 // ACTION_UP
                else -> 2 // ACTION_MOVE
            }
            main.postDelayed({ sendTouch(action, center, y) }, i * 18L)
        }
        log("车把「" + HandlebarMapping.label(gesture) + "」→ 触摸滑动 " +
            String.format(java.util.Locale.US, "y %.2f→%.2f（%d 步）", startY, endY, steps + 1))
    }

    private fun logAudioRoute() {
        runCatching {
            val devices = audio?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val text = devices?.joinToString("；") { "${it.productName}(type=${it.type})" } ?: "未知"
            log("当前音频输出：" + text)
        }.onFailure { log("读取音频输出失败：" + it.message) }
    }
}

/**
 * 车把手势 → CarLife 硬按键码（0x68008 的 keycode 字段）与触摸滑动；纯函数便于单测。
 *
 * <p>keycode 用的是百度 CarLife 车机端枚举（carlifeLIB 的 S_TOUCH_CAR_HARD_KEY_CODE：官方示例把
 * KEYCODE_SEEK_SUB=0x0F / KEYCODE_SEEK_ADD=0x10 当“上一曲/下一曲”发）。1.8.1 及以前直接把
 * Android KeyEvent 码塞进这个字段（DPAD_UP=19=0x13=MUTE、DPAD_DOWN=20=0x14=OK），语义整体错位，
 * 这就是「仪表盘按键按了没反应」的直接原因。实车若发现 CarWith 反而只认 Android 码，可在诊断页切回。
 */
internal enum class HandlebarGesture { UP, DOWN, OK, UP_LONG, DOWN_LONG, OK_LONG, UP_DOUBLE, DOWN_DOUBLE, OK_DOUBLE }

internal object HandlebarMapping {
    const val MODE_NAV = "nav"
    const val MODE_MEDIA = "media"
    const val MODE_MIX = "mix"
    const val MODE_SCROLL = "scroll"
    val MODES = listOf(MODE_NAV, MODE_MEDIA, MODE_MIX, MODE_SCROLL)

    const val PROTOCOL_CARLIFE = "carlife"
    const val PROTOCOL_ANDROID = "android"
    val PROTOCOLS = listOf(PROTOCOL_CARLIFE, PROTOCOL_ANDROID)

    // CarLife 车机端硬按键枚举（0x68008 的 keycode 字段）—— 官方 SDK 的取值，不是 Android 码。
    const val CL_HOME = 0x01
    const val CL_PHONE_CALL = 0x02
    const val CL_PHONE_END = 0x03
    const val CL_SELECTOR_NEXT = 0x06
    const val CL_SELECTOR_PREVIOUS = 0x07
    const val CL_SETTING = 0x08
    const val CL_MEDIA = 0x09
    const val CL_NAVI = 0x0B
    const val CL_MODE = 0x0D
    const val CL_BACK = 0x0E
    const val CL_SEEK_SUB = 0x0F
    const val CL_SEEK_ADD = 0x10
    const val CL_VOLUME_SUB = 0x11
    const val CL_VOLUME_ADD = 0x12
    const val CL_MUTE = 0x13
    const val CL_OK = 0x14
    const val CL_LEFT = 0x15
    const val CL_RIGHT = 0x16
    const val CL_UP = 0x17
    const val CL_DOWN = 0x18

    // Android KeyEvent 常量（旧协议对照，内联避免单测依赖 android.jar）
    const val KEY_DPAD_UP = 19
    const val KEY_DPAD_DOWN = 20
    const val KEY_DPAD_LEFT = 21
    const val KEY_DPAD_RIGHT = 22
    const val KEY_DPAD_CENTER = 23
    const val KEY_BACK = 4
    const val KEY_HOME = 3
    const val KEY_MEDIA_PLAY_PAUSE = 85
    const val KEY_MEDIA_STOP = 86
    const val KEY_MEDIA_NEXT = 87
    const val KEY_MEDIA_PREVIOUS = 88

    fun modeTitle(mode: String): String = when (mode) {
        MODE_MEDIA -> "媒体键（音乐）"
        MODE_MIX -> "混合（切歌 + 确认）"
        MODE_SCROLL -> "触摸滑动（高德等纯触摸界面）"
        else -> "导航键（方向 / 确认）"
    }

    fun label(gesture: HandlebarGesture): String = when (gesture) {
        HandlebarGesture.UP -> "上翻"
        HandlebarGesture.DOWN -> "下翻"
        HandlebarGesture.OK -> "确认"
        HandlebarGesture.UP_LONG -> "上翻长按"
        HandlebarGesture.DOWN_LONG -> "下翻长按"
        HandlebarGesture.OK_LONG -> "确认长按"
        HandlebarGesture.UP_DOUBLE -> "上翻双击"
        HandlebarGesture.DOWN_DOUBLE -> "下翻双击"
        HandlebarGesture.OK_DOUBLE -> "确认双击"
    }

    fun protocolTitle(protocol: String): String =
        if (protocol == PROTOCOL_ANDROID) "Android 码" else "CarLife 码"

    fun nextMode(mode: String): String {
        val i = MODES.indexOf(mode)
        return MODES[(if (i < 0) 0 else i + 1) % MODES.size]
    }

    fun nextProtocol(protocol: String): String =
        if (protocol == PROTOCOL_ANDROID) PROTOCOL_CARLIFE else PROTOCOL_ANDROID

    fun codeName(code: Int, protocol: String): String = when {
        protocol == PROTOCOL_ANDROID -> "Android " + keyEventName(code)
        code == CL_HOME -> "HOME"
        code == CL_BACK -> "BACK"
        code == CL_OK -> "OK"
        code == CL_UP -> "MOVE_UP"
        code == CL_DOWN -> "MOVE_DOWN"
        code == CL_LEFT -> "MOVE_LEFT"
        code == CL_RIGHT -> "MOVE_RIGHT"
        code == CL_SEEK_SUB -> "SEEK_SUB"
        code == CL_SEEK_ADD -> "SEEK_ADD"
        code == CL_MEDIA -> "MEDIA"
        code == CL_SETTING -> "SETTING"
        code == CL_NAVI -> "NAVI"
        code == CL_MUTE -> "MUTE"
        else -> "0x" + Integer.toHexString(code)
    }

    private fun keyEventName(code: Int): String = when (code) {
        KEY_DPAD_UP -> "DPAD_UP"
        KEY_DPAD_DOWN -> "DPAD_DOWN"
        KEY_DPAD_LEFT -> "DPAD_LEFT"
        KEY_DPAD_RIGHT -> "DPAD_RIGHT"
        KEY_DPAD_CENTER -> "DPAD_CENTER"
        KEY_BACK -> "BACK"
        KEY_HOME -> "HOME"
        KEY_MEDIA_PLAY_PAUSE -> "MEDIA_PLAY_PAUSE"
        KEY_MEDIA_STOP -> "MEDIA_STOP"
        KEY_MEDIA_NEXT -> "MEDIA_NEXT"
        KEY_MEDIA_PREVIOUS -> "MEDIA_PREVIOUS"
        else -> code.toString()
    }

    /** @return 0x68008 的 keycode；null 表示该模式下这个手势不动作（触摸模式见 [scrollAmount]）。 */
    fun keyCode(
        mode: String,
        gesture: HandlebarGesture,
        swap: Boolean = false,
        protocol: String = PROTOCOL_CARLIFE,
    ): Int? {
        val g = if (swap) swapDirection(gesture) else gesture
        val carlife = protocol != PROTOCOL_ANDROID
        val up = if (carlife) CL_UP else KEY_DPAD_UP
        val down = if (carlife) CL_DOWN else KEY_DPAD_DOWN
        val left = if (carlife) CL_LEFT else KEY_DPAD_LEFT
        val right = if (carlife) CL_RIGHT else KEY_DPAD_RIGHT
        val ok = if (carlife) CL_OK else KEY_DPAD_CENTER
        val back = if (carlife) CL_BACK else KEY_BACK
        val home = if (carlife) CL_HOME else KEY_HOME
        val previous = if (carlife) CL_SEEK_SUB else KEY_MEDIA_PREVIOUS
        val next = if (carlife) CL_SEEK_ADD else KEY_MEDIA_NEXT
        // CarLife 枚举没有“播放/暂停”，媒体模式的 OK 发 OK（多数播放器/焦点项上都可作播放确认）。
        val play = if (carlife) CL_OK else KEY_MEDIA_PLAY_PAUSE
        return when (mode) {
            MODE_MEDIA -> when (g) {
                HandlebarGesture.UP -> previous
                HandlebarGesture.DOWN -> next
                HandlebarGesture.OK -> play
                HandlebarGesture.OK_LONG -> if (carlife) CL_MUTE else KEY_MEDIA_STOP
                else -> null
            }
            MODE_MIX -> when (g) {
                HandlebarGesture.UP -> previous
                HandlebarGesture.DOWN -> next
                HandlebarGesture.OK -> play
                HandlebarGesture.OK_LONG -> home
                else -> null
            }
            MODE_SCROLL -> null
            else -> when (g) {
                HandlebarGesture.UP -> up
                HandlebarGesture.DOWN -> down
                HandlebarGesture.OK -> ok
                HandlebarGesture.UP_DOUBLE -> left
                HandlebarGesture.DOWN_DOUBLE -> right
                HandlebarGesture.OK_DOUBLE -> back
                HandlebarGesture.OK_LONG -> home
                else -> null
            }
        }
    }

    /** 触摸模式的滑动距离（占屏高比例，正数 = 手指向下移）；null 表示该手势不动作。 */
    fun scrollAmount(gesture: HandlebarGesture, swap: Boolean = false): Float? {
        val g = if (swap) swapDirection(gesture) else gesture
        return when (g) {
            HandlebarGesture.UP -> 0.30f
            HandlebarGesture.DOWN -> -0.30f
            HandlebarGesture.UP_DOUBLE -> 0.60f
            HandlebarGesture.DOWN_DOUBLE -> -0.60f
            else -> null
        }
    }

    /** 蓝牙键盘/AVRCP 直接送来的 Android 方向键 → CarLife 枚举码。 */
    fun fromAndroidKeyCode(code: Int): Int? = when (code) {
        KEY_DPAD_UP -> CL_UP
        KEY_DPAD_DOWN -> CL_DOWN
        KEY_DPAD_LEFT -> CL_LEFT
        KEY_DPAD_RIGHT -> CL_RIGHT
        KEY_DPAD_CENTER, 66 /* KEYCODE_ENTER */ -> CL_OK
        KEY_BACK -> CL_BACK
        KEY_HOME -> CL_HOME
        82 /* KEYCODE_MENU */, 61 /* KEYCODE_TAB */ -> CL_MODE
        else -> null
    }

    /** 诊断页自检按钮用的码：按当前协议给出“下翻 / 下一曲 / 确认”。 */
    fun testCode(kind: String, protocol: String): Int {
        val carlife = protocol != PROTOCOL_ANDROID
        return when (kind) {
            "next" -> if (carlife) CL_SEEK_ADD else KEY_MEDIA_NEXT
            "ok" -> if (carlife) CL_OK else KEY_DPAD_CENTER
            else -> if (carlife) CL_DOWN else KEY_DPAD_DOWN
        }
    }

    private fun swapDirection(gesture: HandlebarGesture): HandlebarGesture = when (gesture) {
        HandlebarGesture.UP -> HandlebarGesture.DOWN
        HandlebarGesture.DOWN -> HandlebarGesture.UP
        HandlebarGesture.UP_LONG -> HandlebarGesture.DOWN_LONG
        HandlebarGesture.DOWN_LONG -> HandlebarGesture.UP_LONG
        HandlebarGesture.UP_DOUBLE -> HandlebarGesture.DOWN_DOUBLE
        HandlebarGesture.DOWN_DOUBLE -> HandlebarGesture.UP_DOUBLE
        else -> gesture
    }
}
