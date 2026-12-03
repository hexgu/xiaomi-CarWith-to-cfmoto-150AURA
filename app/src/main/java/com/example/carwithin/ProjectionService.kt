package com.example.carwithin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.p2p.WifiP2pDevice
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import com.example.carwithin.vendor.carlife.CarLifeAddresses
import com.example.carwithin.vendor.carlife.CarLifeLink
import com.example.carwithin.vendor.media.H264Decoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.Executors

internal data class ProjectionState(
    val source: String = "CarLife 未连接",
    val connection: String = "仪表未连接",
    val output: String = "投屏未开始",
    val peers: List<WifiP2pDevice> = emptyList(),
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val carLifeRunning: Boolean = false,
    val width: Int = InstrumentOutput.WIDTH,
    val height: Int = InstrumentOutput.HEIGHT,
    val outputRunning: Boolean = false,
    val testPattern: Boolean = false,
    val fps: Int = 20,
    val model: InstrumentModel = InstrumentModel.NINEBOT_FIVE,
    val scale: StreamProfile.Scale = StreamProfile.Scale.FIT,
    val canvasPreset: CarLifeCanvasPreset = CarLifeCanvasPreset.ULTRAWIDE_1200,
    val qrSsid: String = "",
    val qrPassword: String = "",
    val qrMac: String = "",
    val qrModelId: String = "",
    val qrLinkMode: EasyConnQrParser.LinkMode = EasyConnQrParser.LinkMode.WIFI_DIRECT,
    val cfmotoIp: String = "",
    val cfmotoAutoStart: Boolean = false,
    val logs: List<String> = emptyList(),
    val perfScore: Int = 100,
    val passthroughEnabled: Boolean = true,
    val handlebarEnabled: Boolean = true,
    val handlebarMode: String = HandlebarMapping.MODE_NAV,
    val handlebarProtocol: String = HandlebarMapping.PROTOCOL_CARLIFE,
)

class ProjectionService : Service() {
    internal inner class LocalBinder : Binder() {
        val service get() = this@ProjectionService
    }

    private val main = Handler(Looper.getMainLooper())
    private val receiver = Executors.newSingleThreadExecutor()
    private val sender = Executors.newSingleThreadExecutor()
    private val mutableState = MutableStateFlow(ProjectionState())
    internal val state = mutableState.asStateFlow()
    private val preview = VideoPreview()
    private var previewSurface: Surface? = null
    private lateinit var p2p: P2pController
    private lateinit var wifiAp: WifiApConnector
    private var route: P2pController.Route? = null
    private var source: CarLifeSession? = null
    private var output: InstrumentOutput? = null
    private var handlebar: HandlebarBridge? = null
    private var foreground = false
    private var autoOutput = false
    private var awaitingCanvasOutput = false
    private val settings by lazy { getSharedPreferences("projection", MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        DevLog.init(this)
        CarLifeLink.setSink { message -> DevLog.i("CarLife", message) }

        val savedModel = InstrumentModel.entries.find { it.name == settings.getString("model", null) }
        val savedScale = StreamProfile.Scale.values().find { it.name == settings.getString("scale", null) } ?: StreamProfile.Scale.FIT
        val savedCanvas = CarLifeCanvasPreset.entries.find { it.name == settings.getString("canvas_preset", null) } ?: CarLifeCanvasPreset.ULTRAWIDE_1200
        val savedQrSsid = settings.getString("qr_ssid", "").orEmpty()
        val savedQrPwd = settings.getString("qr_password", "").orEmpty()
        val savedQrMac = settings.getString("qr_mac", "").orEmpty()
        val savedQrModelId = settings.getString("qr_model_id", "").orEmpty()
        val savedQrMode = EasyConnQrParser.LinkMode.values().find { it.name == settings.getString("qr_link_mode", null) }
            ?: EasyConnQrParser.LinkMode.WIFI_DIRECT
        val savedCfmotoIp = settings.getString("cfmoto_ip", "").orEmpty()
        val savedCfmotoAuto = settings.getBoolean("cfmoto_auto_start", false)
        val savedPassthrough = settings.getBoolean("passthrough", true)
        preview.scaleMode = savedScale
        handlebar = HandlebarBridge(
            this,
            { message -> record(message, "Touch") },
            { code -> source?.link?.hardKey(code) ?: false },
            { action, x, y -> touch(action, x, y) },
        )
        mutableState.update {
            val activeModel = savedModel ?: it.model
            val reqW = if (activeModel.isCfmoto) activeModel.requestWidth else if (activeModel.isEasyConn) savedCanvas.width else activeModel.requestWidth
            val reqH = if (activeModel.isCfmoto) activeModel.requestHeight else if (activeModel.isEasyConn) savedCanvas.height else activeModel.requestHeight
            it.copy(fps = settings.getInt("fps", 20).takeIf { fps -> fps in listOf(20, 25, 30) } ?: 20,
                model = activeModel,
                scale = savedScale,
                canvasPreset = savedCanvas,
                qrSsid = savedQrSsid,
                qrPassword = savedQrPwd,
                qrMac = savedQrMac,
                qrModelId = savedQrModelId,
                qrLinkMode = savedQrMode,
                cfmotoIp = savedCfmotoIp,
                cfmotoAutoStart = savedCfmotoAuto,
                passthroughEnabled = savedPassthrough,
                handlebarEnabled = HandlebarBridge.isEnabled(this),
                handlebarMode = HandlebarBridge.storedMode(this),
                handlebarProtocol = HandlebarBridge.storedProtocol(this),
                width = reqW,
                height = reqH)
        }
        p2p = P2pController(this, object : P2pController.Listener {
            override fun log(message: String) = record(message, "Transport")
            override fun peers(peers: List<WifiP2pDevice>) = mutableState.update { it.copy(peers = peers) }
            override fun route(next: P2pController.Route?) = onRouteChanged(next)
            override fun connectionStatus(message: String, connecting: Boolean) {
                mutableState.update { it.copy(connection = message, connecting = connecting) }
            }
        })
        wifiAp = WifiApConnector(this, object : WifiApConnector.Listener {
            override fun log(message: String) = record(message, "Transport")
            override fun route(next: P2pController.Route?) = onRouteChanged(next)
            override fun status(message: String, connecting: Boolean) {
                mutableState.update { it.copy(connection = message, connecting = connecting) }
            }
        })
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "投屏会话", NotificationManager.IMPORTANCE_LOW))
        DevLog.setSnapshotProvider { diagnosticsSnapshot() }
        DevLog.setStallProbe { healthProbe() }
        DevLog.snapshotNow()
    }

    private fun onRouteChanged(next: P2pController.Route?) {
        if (route != null && next == null && output != null) {
            DevLog.incident("route_lost", linkedMapOf("model" to state.value.model.name))
        }
        if (next != route) stopOutput()
        route = next
        mutableState.update { it.copy(
            connected = next != null,
            connecting = false,
            connection = next?.let { "已连接 " + it.target().name() } ?: it.connection,
            output = if (next == null && autoOutput) "等待连接仪表" else it.output,
        ) }
        if (next != null) {
            val key = state.value.model.name
            settings.edit().putString("target_name_" + key, next.target().name())
                .putString("target_mac_" + key, next.target().mac()).apply()
            if (autoOutput) startOutputWhenReady()
        }
    }

    override fun onBind(intent: Intent): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stopOutput()
            stopCarLife()
        }
        return START_NOT_STICKY
    }

    internal fun scan() = p2p.scan()

    internal fun selectModel(model: InstrumentModel) {
        if (state.value.connecting || route != null) return
        val preset = state.value.canvasPreset
        val (reqW, reqH) = model.requestSize(preset)
        mutableState.update { it.copy(model = model, width = reqW, height = reqH) }
        settings.edit().putString("model", model.name).apply()
    }

    internal fun selectScale(scale: StreamProfile.Scale) {
        preview.scaleMode = scale
        mutableState.update { it.copy(scale = scale) }
        settings.edit().putString("scale", scale.name).apply()
        record("画面填充模式已切换为：" + scaleTitle(scale))
    }

    internal fun selectCanvasPreset(preset: CarLifeCanvasPreset) {
        if (source != null) return
        val model = state.value.model
        val (reqW, reqH) = model.requestSize(preset)
        mutableState.update { it.copy(canvasPreset = preset, width = reqW, height = reqH) }
        settings.edit().putString("canvas_preset", preset.name).apply()
    }

    /** 春风仪表 IP：留空则连接时自动取本机网段网关 .1。 */
    internal fun selectCfmotoIp(ip: String) {
        val value = ip.trim()
        mutableState.update { it.copy(cfmotoIp = value) }
        settings.edit().putString("cfmoto_ip", value).apply()
    }

    /** 春风仪表自动启动（实验）：仅前台、未运行时由界面层轮询 PXC 探测。 */
    internal fun setCfmotoAutoStart(enabled: Boolean) {
        mutableState.update { it.copy(cfmotoAutoStart = enabled) }
        settings.edit().putBoolean("cfmoto_auto_start", enabled).apply()
    }

    /** 春风 H.264 直传：默认开启；个别固件对码流挑剔时可关闭回退转码。 */
    internal fun setPassthrough(enabled: Boolean) {
        mutableState.update { it.copy(passthroughEnabled = enabled) }
        settings.edit().putBoolean("passthrough", enabled).apply()
        record("春风 H.264 直传已" + (if (enabled) "开启" else "关闭，将使用解码转码"))
    }

    /** 车把按键控制：只对春风车型生效，投屏会话建立后才接管蓝牙 AVRCP。 */
    internal fun setHandlebarEnabled(enabled: Boolean) {
        HandlebarBridge.storeEnabled(this, enabled)
        mutableState.update { it.copy(handlebarEnabled = enabled) }
        if (!enabled) {
            handlebar?.stop()
        } else if (state.value.model.isCfmoto && source != null) {
            handlebar?.start()
        }
        record("车把按键控制已" + (if (enabled) "开启" else "关闭"))
    }

    internal fun cycleHandlebarMode() {
        val next = HandlebarMapping.nextMode(state.value.handlebarMode)
        HandlebarBridge.storeMode(this, next)
        mutableState.update { it.copy(handlebarMode = next) }
        handlebar?.setMode(next)
        record("车把映射模式：" + HandlebarMapping.modeTitle(next))
    }

    /** 硬按键协议：CarLife 官方枚举（默认）/ Android KeyEvent 码，实车二选一验证。 */
    internal fun cycleHandlebarProtocol() {
        val next = HandlebarMapping.nextProtocol(state.value.handlebarProtocol)
        HandlebarBridge.storeProtocol(this, next)
        mutableState.update { it.copy(handlebarProtocol = next) }
        record("车把硬按键协议：" + HandlebarMapping.protocolTitle(next))
    }

    /** 单独验证 CarLife 硬按键通路：不依赖车把蓝牙，直接给 CarWith 发一个当前协议的码。 */
    internal fun sendTestHardKey(kind: String = "down") {
        val protocol = state.value.handlebarProtocol
        val code = HandlebarMapping.testCode(kind, protocol)
        val ok = source?.link?.hardKey(code) ?: false
        record("测试硬按键 0x" + Integer.toHexString(code) + "（" + HandlebarMapping.codeName(code, protocol) + "，" +
            HandlebarMapping.protocolTitle(protocol) + "）" +
            (if (ok) "已发送，请观察 CarWith 画面是否响应" else "发送失败（CarLife 未连接或未开流）"))
    }

    /**
     * 定位诊断：本应用从不申请、不订阅定位（P2P 只申请 NEARBY_WIFI_DEVICES，且 neverForLocation），
     * 也从不向手机发车机 GPS（CarLife 0x18010）。导航只能用手机自己的 GPS；这里只读系统开关，
     * 用来在日志里证明“没有重复占用高精定位”，不作为定位功能使用。
     */
    private fun locationProbe(): Map<String, Any?> {
        val manager = getSystemService(android.location.LocationManager::class.java)
        fun enabled(provider: String): Boolean =
            runCatching { manager?.isProviderEnabled(provider) ?: false }.getOrDefault(false)
        return linkedMapOf(
            "appLocationRequests" to 0,
            "gpsEnabled" to enabled(android.location.LocationManager.GPS_PROVIDER),
            "networkEnabled" to enabled(android.location.LocationManager.NETWORK_PROVIDER),
            "carGpsSent" to 0,
        )
    }

    /** 全链路 JSONL 导出时附带的实时诊断快照（投屏 + PXC + CarLife + 车把）。 */
    internal fun diagnosticsSnapshot(): Map<String, Any?> {
        val s = state.value
        return linkedMapOf(
            "state" to linkedMapOf<String, Any?>(
                "model" to s.model.title, "width" to s.width, "height" to s.height, "fps" to s.fps,
                "connected" to s.connected, "outputRunning" to s.outputRunning,
                "carLifeRunning" to s.carLifeRunning, "perfScore" to s.perfScore,
                "passthrough" to s.passthroughEnabled, "source" to s.source,
                "connection" to s.connection, "output" to s.output,
            ),
            "carLife" to (source?.let { session ->
                val merged = LinkedHashMap<String, Any?>()
                runCatching { session.link.snapshot() }.getOrNull()?.forEach { (k, v) -> merged[k] = v }
                merged.putAll(session.stats())
                merged
            } ?: "未连接"),
            "instrument" to (output?.let { out ->
                linkedMapOf<String, Any?>(
                    "session" to out.snapshot(),
                    "lastSendAgeMs" to out.lastSendAgeMs())
            } ?: "未投屏"),
            "handlebar" to linkedMapOf<String, Any?>(
                "enabled" to s.handlebarEnabled, "mode" to s.handlebarMode,
                "protocol" to s.handlebarProtocol),
            "location" to locationProbe(),
            "touch" to linkedMapOf<String, Any?>(
                "sent" to touchSent, "dropped" to touchDropped, "canvas" to touchCanvas),
        )
    }

    internal fun connect(device: WifiP2pDevice) {
        if (!state.value.model.matches(device.deviceName)) return
        wifiAp.disconnect()
        runCatching { Target(device.deviceName.orEmpty(), device.deviceAddress.orEmpty()) }
            .onSuccess { p2p.connect(it, false, state.value.model.isEasyConn) }
            .onFailure { record("设备缺少完整名称或地址") }
    }

    internal fun applyQrText(raw: String): Result<EasyConnQrParser.ParsedQr> = runCatching {
        val parsed = EasyConnQrParser.parse(raw)
        saveQrConfig(parsed.ssid(), parsed.password(), parsed.mac(), parsed.modelId(), parsed.recommendedMode())
        // QR may carry the dashboard IP; reuse it so the PXC probe skips a subnet scan.
        if (parsed.host().isNotBlank()) selectCfmotoIp(parsed.host())
        val modeLabel = if (parsed.recommendedMode() == EasyConnQrParser.LinkMode.WIFI_DIRECT) "WLAN 直连" else "车机热点"
        record("二维码解析成功：SSID=${parsed.ssid()}，ModelID=${parsed.modelId().ifEmpty { "-" }}，MAC=${parsed.mac().ifEmpty { "-" }}" +
            (if (parsed.host().isNotBlank()) "，仪表IP=${parsed.host()}" else "") + "，推荐=${modeLabel}")
        parsed
    }

    internal fun saveQrConfig(
        ssid: String,
        password: String,
        mac: String,
        modelId: String,
        mode: EasyConnQrParser.LinkMode,
    ) {
        val cleanSsid = ssid.trim()
        val cleanPwd = password.trim()
        val cleanMac = EasyConnQrParser.normalizeMac(mac)
        val cleanModel = modelId.trim()
        mutableState.update {
            it.copy(
                qrSsid = cleanSsid,
                qrPassword = cleanPwd,
                qrMac = cleanMac,
                qrModelId = cleanModel,
                qrLinkMode = mode,
            )
        }
        settings.edit()
            .putString("qr_ssid", cleanSsid)
            .putString("qr_password", cleanPwd)
            .putString("qr_mac", cleanMac)
            .putString("qr_model_id", cleanModel)
            .putString("qr_link_mode", mode.name)
            .apply()
    }

    internal fun connectSavedEasyConn() {
        val current = state.value
        val ssid = current.qrSsid.trim()
        if (ssid.isEmpty()) {
            record("请先扫描仪表二维码或填写 Wi-Fi 名称")
            mutableState.update { it.copy(connection = "请先扫码或输入 Wi-Fi 名称") }
            return
        }
        if (current.qrLinkMode == EasyConnQrParser.LinkMode.WIFI_AP) {
            p2p.disconnect()
            wifiAp.connect(ssid, current.qrPassword, current.qrMac)
        } else {
            wifiAp.disconnect()
            val mac = current.qrMac.ifBlank { "02:00:00:00:00:00" }
            runCatching { Target(ssid, mac) }
                .onSuccess { p2p.connect(it, false, true) }
                .onFailure { record("二维码中的名称或 MAC 格式无效：" + it.message) }
        }
    }

    internal fun adoptActiveP2p() {
        wifiAp.disconnect()
        p2p.adoptActiveGroup(state.value.qrSsid.ifBlank { "EasyConn" })
    }

    internal fun adoptCurrentWifi() {
        p2p.disconnect()
        wifiAp.adoptCurrentWifi(state.value.qrSsid, state.value.qrMac)
    }

    internal fun disconnect() {
        p2p.disconnect()
        wifiAp.disconnect()
    }

    internal fun selectFps(fps: Int) {
        if (source != null || output != null || fps !in listOf(20, 25, 30)) return
        mutableState.update { it.copy(fps = fps) }
        settings.edit().putInt("fps", fps).apply()
    }

    internal fun startCarLife(withInstrument: Boolean = false, canReconnect: Boolean = false) {
        if (source != null) return
        if (state.value.testPattern) stopOutput()
        keepRunning()
        val current = state.value
        val (reqW, reqH) = current.model.requestSize(current.canvasPreset)
        val session = CarLifeSession(reqW, reqH, current.model.requestFps.takeIf { it > 0 } ?: current.fps)
        DevLog.beginSession()
        DevLog.event("system", "location", locationProbe())
        source = session
        if (current.model.isCfmoto) handlebar?.start()
        autoOutput = withInstrument
        session.attach(previewSurface)
        mutableState.update { it.copy(carLifeRunning = true, source = "等待小米 CarWith / Car+ 的本机 CarLife 连接") }
        receiver.execute { session.link.connect(60_000) }
        if (autoOutput) prepareInstrument(canReconnect)
        main.postDelayed({
            if (source === session && !session.hasPicture) {
                receiver.execute { session.link.requestKeyframe() }
            }
        }, 65_000)
        main.postDelayed({
            if (source === session && !session.hasPicture) {
                finishSource(session, "等待 CarLife 首帧超时，请检查小米 CarWith 无线 CarLife 是否已点开始连接")
            }
        }, 90_000)
    }

    private fun prepareInstrument(canReconnect: Boolean) {
        if (route != null) {
            startOutputWhenReady()
            return
        }
        val current = state.value
        val model = current.model
        if (model.isEasyConn && current.qrSsid.isNotBlank()) {
            if (current.qrLinkMode == EasyConnQrParser.LinkMode.WIFI_AP) {
                mutableState.update { it.copy(output = "正在连接已扫码的车机热点 " + current.qrSsid) }
                record("CarLife 自动输出 · 连接已扫码车机热点 " + current.qrSsid)
                if (!current.connecting) wifiAp.connect(current.qrSsid, current.qrPassword, current.qrMac)
                return
            } else if (canReconnect) {
                val mac = current.qrMac.ifBlank { "02:00:00:00:00:00" }
                val target = runCatching { Target(current.qrSsid, mac) }.getOrNull()
                if (target != null && !current.connecting) {
                    mutableState.update { it.copy(output = "正在重连已扫码的仪表 " + current.qrSsid) }
                    record("CarLife 自动输出 · 重连已扫码仪表 " + current.qrSsid)
                    p2p.connect(target, true, true)
                    return
                }
            }
        }
        val key = model.name
        val name = settings.getString("target_name_" + key, null)
        val mac = settings.getString("target_mac_" + key, null)
        val target = if (name != null && mac != null && model.matches(name)) {
            runCatching { Target(name, mac) }.getOrNull()
        } else null
        val message = when {
            state.value.connecting -> "等待连接仪表"
            target == null -> "请在当前输出中选择仪表"
            !canReconnect -> "请在当前输出中授权并连接仪表"
            else -> "正在重连上次的仪表"
        }
        mutableState.update { it.copy(output = message) }
        record("CarLife 自动输出 · " + message)
        if (target != null && canReconnect && !state.value.connecting) p2p.connect(target, true, model.isEasyConn)
    }

    /**
     * 春风直传需要先知道 CarLife 上报的画布，才能在开工前判断能否直传。若仪表已连但 CarLife
     * 尚未上报画布，先记下意图，等 onVideoInit 后再启动投屏（避免整场退化为解码转码）。
     */
    private fun startOutputWhenReady() {
        val current = state.value
        if (current.model.isCfmoto && current.passthroughEnabled && source?.canvasReady != true) {
            awaitingCanvasOutput = true
            mutableState.update { it.copy(output = "等待 CarLife 画布后开始直传投屏") }
            record("春风直传：等待 CarLife 上报画布后开始投屏")
            return
        }
        awaitingCanvasOutput = false
        startOutput(false)
    }

    internal fun stopCarLife() {
        source?.let { finishSource(it, "CarLife 已停止") }
    }

    private fun finishSource(session: CarLifeSession, message: String) {
        if (source !== session) return
        handlebar?.stop()
        source = null
        autoOutput = false
        awaitingCanvasOutput = false
        if (!state.value.testPattern) {
            stopOutput()
            mutableState.update { it.copy(output = "投屏已停止") }
        }
        session.close()
        mutableState.update { it.copy(carLifeRunning = false, source = message) }
        record(message)
        DevLog.endSession(message)
        releaseForegroundIfIdle()
    }

    internal fun startOutput(testPattern: Boolean) {
        awaitingCanvasOutput = false
        val target = route ?: return
        if ((!testPattern && source == null) || output != null) return
        keepRunning()
        lateinit var session: InstrumentOutput
        val settings = state.value
        val model = settings.model
        val profile = if (model == InstrumentModel.NINEBOT_FIVE) {
            StreamProfile(model.profile.width(), model.profile.height(), settings.fps,
                model.profile.bitrate(), 0, StreamProfile.Scale.FIT)
        } else model.profile
        var failed: String? = null
        val avcTap = if (!testPattern && model.isCfmoto && settings.passthroughEnabled) source?.avcTap else null
        session = InstrumentOutput(
            this, target, profile, if (testPattern) null else preview,
            easyConnTarget = if (model.isCfmoto) settings.cfmotoIp.trim().ifBlank { null } else null,
            easyConnDiscoverMdns = !model.isCfmoto,
            avcTap = avcTap,
            onScore = { score ->
                main.post { if (output === session) mutableState.update { it.copy(perfScore = score) } }
            },
            onStatus = { status ->
                main.post {
                    if (output === session) mutableState.update { it.copy(output = status) }
                }
            },
            onLog = { message ->
                main.post {
                    if (output === session) {
                        if (message.contains("失败")) failed = message
                        record(message)
                    }
                }
            },
            onFinished = {
                main.post {
                    if (output === session) {
                        if (failed != null) DevLog.incident("output_failed", linkedMapOf("reason" to failed))
                        stopOutput(failed ?: "仪表投屏会话已结束")
                    }
                }
            },
        )
        output = session
        if (!testPattern) source?.enableInstrument(true)
        mutableState.update { it.copy(
            outputRunning = true,
            testPattern = testPattern,
            output = if (testPattern) "正在发送动态测试图" else "等待 CarLife 画面",
        ) }
        sender.execute { session.run() }
    }

    internal fun pauseOutput() {
        autoOutput = false
        stopOutput()
    }

    private fun stopOutput(message: String = "投屏已停止") {
        awaitingCanvasOutput = false
        val session = output ?: return
        output = null
        session.stop()
        source?.enableInstrument(false)
        mutableState.update { it.copy(outputRunning = false, testPattern = false, output = message) }
        releaseForegroundIfIdle()
    }

    internal fun attachPreview(surface: Surface) {
        previewSurface = surface
        source?.let { session ->
            session.attach(surface)
            receiver.execute { session.requestFrame() }
        }
    }

    internal fun detachPreview(surface: Surface) {
        if (previewSurface !== surface) return
        previewSurface = null
        source?.attach(null)
    }

    internal fun touch(action: Int, x: Float, y: Float): Boolean {
        val session = source ?: return false
        val width = session.link.canvasWidth
        val height = session.link.canvasHeight
        if (!session.hasPicture || width <= 0 || height <= 0) {
            touchDropped++
            if (touchDropped % 20 == 1L) {
                DevLog.event("touch", "dropped", linkedMapOf(
                    "count" to touchDropped, "hasPicture" to session.hasPicture,
                    "canvas" to (width.toString() + "x" + height)), "W")
            }
            return false
        }
        val label = width.toString() + "x" + height
        if (label != touchCanvas) {
            touchCanvas = label
            DevLog.event("touch", "mapping", linkedMapOf(
                "normalized" to "0..1", "canvas" to label, "action" to action))
        }
        val ok = session.link.touch(action, (x * width).toInt(), (y * height).toInt())
        if (ok) touchSent++ else touchDropped++
        return ok
    }

    private var touchSent = 0L
    private var touchDropped = 0L
    private var touchCanvas = ""

    internal fun record(message: String, tag: String = "CarWithin") {
        if (message.isBlank()) return
        DevLog.i(tag, message)
        note(message)
    }

    private fun note(message: String) {
        if (message.isBlank()) return
        mutableState.update { it.copy(logs = (listOf(message) + it.logs).take(150)) }
    }

    /** 1 秒健康探针：投屏链路还活着但连续 3 秒没有新画面时，DevLog 会自动冻结现场。 */
    private fun healthProbe(): DevLog.StallProbe {
        val src = source
        val out = output
        val videoActive = src?.hasPicture == true
        val outputActive = out != null && state.value.outputRunning
        return DevLog.StallProbe(
            videoActive = videoActive,
            videoFrameAgeMs = if (videoActive) src!!.lastFrameAgeMs() else -1,
            outputActive = outputActive,
            outputFrameAgeMs = if (outputActive) out!!.lastSendAgeMs() else -1,
            detail = linkedMapOf(
                "model" to state.value.model.name,
                "carLifeRunning" to state.value.carLifeRunning,
                "outputRunning" to state.value.outputRunning),
        )
    }

    private fun keepRunning() {
        if (foreground) return
        startService(Intent(this, ProjectionService::class.java))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, Intent(this, ProjectionService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .setContentTitle("CarWithin")
            .setContentText("车联会话运行中")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
        startForeground(1, notification)
        foreground = true
    }

    private fun releaseForegroundIfIdle() {
        if (source == null && output == null && foreground) {
            foreground = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        DevLog.endSession("service destroyed")
        handlebar?.stop()
        handlebar = null
        output?.stop()
        output = null
        val session = source
        source = null
        session?.close()
        p2p.close()
        wifiAp.close()
        receiver.shutdownNow()
        sender.shutdown()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /**
     * Phone-side CarLife usually listens on loopback, but some ROMs (e.g. Xiaomi CarWith over
     * Wi-Fi/P2P) bind the engine to the phone's own Wi-Fi / P2P IPv4. Probe loopback first, then
     * those owned addresses; never scan peers. P2P route address is added when the instrument link
     * is up, so the CarLife receive uses the same interface as the projection session.
     */
    private fun localCarLifeCandidates(): List<String> {
        val wifi = mutableListOf<String>()
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java)
            if (cm != null) {
                for (network in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(network) ?: continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        cm.getLinkProperties(network)?.linkAddresses?.forEach { la ->
                            (la.address as? Inet4Address)?.hostAddress?.let { wifi.add(it) }
                        }
                    }
                }
            }
        }
        val p2p = route?.local()?.hostAddress
        val iface = mutableListOf<String>()
        runCatching {
            for (ni in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp || ni.isLoopback || !CarLifeAddresses.isWifiInterface(ni.name)) continue
                for (addr in Collections.list(ni.inetAddresses)) {
                    (addr as? Inet4Address)?.hostAddress?.let { iface.add(it) }
                }
            }
        }
        return CarLifeAddresses.candidates(wifi + listOfNotNull(p2p), iface)
    }

    private inner class CarLifeSession(reqW: Int, reqH: Int, fps: Int) : CarLifeLink.Callback, H264Decoder.Listener {
        val link = CarLifeLink(this, reqW, reqH, fps, localCarLifeCandidates())
        private val surfaceDecoder = SurfaceAvcDecoder(main)
        private var instrumentDecoder: H264Decoder? = null
        private var instrumentWaitingForKey = false
        private var sps: ByteArray? = null
        private var pps: ByteArray? = null
        private var received = 0L
        private var lastReceived = 0L
        private var lastRendered = 0L
        private var lastRequested = 0L
        private var width = reqW
        private var height = reqH
        private var lastPts = 0L
        private var lastReport = 0L
        private var lastFrameAt = 0L
        private var receivedFps = 0.0
        private var lastSps = ""
        private var lastPps = ""
        private var heartbeatWarned = false
        private var closed = false
        @Volatile private var canvasKnown = false
        /** True once the phone reported the actual CarLife canvas (needed before choosing passthrough). */
        val canvasReady: Boolean get() = canvasKnown
        @Volatile private var passthroughClaimed = false
        private var passthroughDroppedToKey = false
        private var passthroughDrops = 0L
        private val passthroughQueue = java.util.concurrent.ArrayBlockingQueue<MirrorSession.AvcTap.Frame>(8)
        @Volatile var hasPicture = false
            private set

        /** Raw H.264 tap for the CFMOTO fast path; reports 0×0 until the phone reports its canvas. */
        val avcTap: MirrorSession.AvcTap = object : MirrorSession.AvcTap {
            override fun width() = if (canvasKnown) this@CarLifeSession.width else 0
            override fun height() = if (canvasKnown) this@CarLifeSession.height else 0
            override fun next(timeoutMs: Long): MirrorSession.AvcTap.Frame? =
                passthroughQueue.poll(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)

            override fun claim() {
                synchronized(this@CarLifeSession) {
                    passthroughClaimed = true
                    passthroughQueue.clear()
                    passthroughDroppedToKey = false
                    instrumentDecoder?.release()
                    instrumentDecoder = null
                    preview.clear()
                }
                dispatch { record("高性能直传已启用：停止 CPU 解码与重编码") }
            }
        }

        override fun onState(message: String) = dispatch {
            mutableState.update { it.copy(source = message) }
            record(message)
        }

        @Synchronized
        override fun onVideoInit(width: Int, height: Int, fps: Int) {
            if (width !in 16..3840 || height !in 16..2160) {
                DevLog.incident("canvas_invalid", linkedMapOf(
                    "width" to width, "height" to height, "fps" to fps))
                dispatch { finishSource(this, "收到不支持的 CarLife 画布 " + width + "×" + height) }
                return
            }
            this.width = width
            this.height = height
            canvasKnown = true
            dispatch {
                mutableState.update { it.copy(width = width, height = height) }
                if (awaitingCanvasOutput && output == null && route != null) {
                    awaitingCanvasOutput = false
                    startOutput(false)
                }
            }
            DevLog.event("video", "canvas", linkedMapOf(
                "width" to width, "height" to height, "fps" to fps))
            onState("CarLife 已协商 " + width + "×" + height + " · " + fps + " FPS，等待画面")
        }

        @Synchronized
        override fun onVideoFrame(data: ByteArray, timestampSec: Long) {
            if (closed) return
            try {
                // CarLife already hands us Annex-B; avoid cloning a whole frame on the hot path.
                val bytes = if (Avc.isAnnexB(data)) data else Avc.annexB(data)
                lastPts = maxOf(lastPts + 1, SystemClock.elapsedRealtimeNanos() / 1000)
                val now = SystemClock.elapsedRealtime()
                if (lastFrameAt != 0L && now - lastFrameAt > 3000) {
                    DevLog.event("video", "frame_resume", linkedMapOf("gapMs" to (now - lastFrameAt)), "W")
                }
                lastFrameAt = now
                received++
                val key = Avc.hasNal(bytes, 5)
                val newSps = Avc.parameterSet(bytes, 7)
                val newPps = Avc.parameterSet(bytes, 8)
                if (newSps != null) {
                    val hex = Avc.hex(newSps)
                    if (hex != lastSps) {
                        lastSps = hex
                        DevLog.event("video", "sps", linkedMapOf(
                            "bytes" to newSps.size, "hex" to hex,
                            "width" to width, "height" to height))
                    }
                    sps = newSps
                }
                if (newPps != null) {
                    val hex = Avc.hex(newPps)
                    if (hex != lastPps) {
                        lastPps = hex
                        DevLog.event("video", "pps", linkedMapOf(
                            "bytes" to newPps.size, "hex" to hex))
                    }
                    pps = newPps
                }
                if (key) {
                    DevLog.event("video", "idr", linkedMapOf(
                        "bytes" to bytes.size, "first" to !hasPicture))
                }
                if (key && sps != null && pps != null && !hasPicture) {
                    hasPicture = true
                    dispatch { record("CarLife 已接收首个完整关键帧") }
                }
                surfaceDecoder.feed(bytes, key, sps, pps, lastPts, width, height)
                if (passthroughClaimed) enqueuePassthrough(bytes, key) else feedInstrument(bytes, key)
                report()
            } catch (error: Exception) {
                DevLog.incident("video_format", linkedMapOf(
                    "error" to error.message, "received" to received))
                dispatch { finishSource(this, "CarLife 视频格式异常 · " + error.message) }
            }
        }

        override fun onClosed(reason: String) {
            if (reason != "已停止") {
                DevLog.incident("carlife_disconnect", linkedMapOf(
                    "reason" to reason, "received" to received,
                    "hasPicture" to hasPicture, "outputRunning" to (output != null)))
            }
            dispatch { finishSource(this, reason) }
        }
        override fun onDecoderReady(width: Int, height: Int) = Unit
        override fun onDecoderError(message: String) = dispatch {
            DevLog.incident("decoder_error", linkedMapOf("message" to message))
            stopOutput("仪表转码失败 · " + message)
            record(message)
        }

        override fun onBitmap(bitmap: Bitmap) = preview.update(bitmap)
        override fun onFrameRendered(totalFrames: Long, luminance: Int) = Unit

        @Synchronized
        fun attach(surface: Surface?) {
            if (!closed) surfaceDecoder.attach(surface)
        }

        fun requestFrame() {
            if (!link.isClosed) link.requestKeyframe()
        }

        @Synchronized
        fun enableInstrument(enabled: Boolean) {
            if (!enabled && passthroughClaimed) {
                // 投屏停止：把 H.264 交还（否则队列会一直填满再丢弃，白占 CPU 与日志）。
                passthroughClaimed = false
                passthroughQueue.clear()
                passthroughDroppedToKey = false
            }
            instrumentDecoder?.release()
            val decode = enabled && !passthroughClaimed
            instrumentDecoder = if (decode) H264Decoder(this) else null
            instrumentWaitingForKey = decode
            preview.clear()
            if (enabled) receiver.execute { requestFrame() }
        }

        /** Queue one access unit for the direct H.264 path without ever blocking the CarLife reader. */
        private fun enqueuePassthrough(bytes: ByteArray, key: Boolean) {
            if (passthroughDroppedToKey) {
                if (!key) return
                passthroughDroppedToKey = false
                passthroughQueue.clear()
            }
            val frame = if (key && !Avc.hasNal(bytes, 7) && sps != null && pps != null)
                Avc.join(Avc.join(sps!!, pps!!), bytes) else bytes
            if (!passthroughQueue.offer(MirrorSession.AvcTap.Frame(frame, key))) {
                passthroughQueue.clear()
                passthroughDroppedToKey = true
                passthroughDrops++
                dispatch { record("直传队列拥塞，丢弃到下一个关键帧") }
            }
        }

        private fun feedInstrument(bytes: ByteArray, key: Boolean) {
            val decoder = instrumentDecoder ?: return
            var frame = bytes
            if (instrumentWaitingForKey) {
                if (!key) return
                val serial = sps ?: return
                val picture = pps ?: return
                frame = Avc.join(Avc.join(serial, picture), bytes)
                instrumentWaitingForKey = false
            }
            decoder.feed(frame, 0, frame.size, lastPts, width, height)
        }

        private fun report() {
            val now = SystemClock.elapsedRealtime()
            if (lastReport == 0L) {
                lastReport = now
                return
            }
            val duration = now - lastReport
            if (duration < 1000) return
            val rendered = surfaceDecoder.framesRendered
            val actualWidth = surfaceDecoder.width.takeIf { it > 0 } ?: width
            val actualHeight = surfaceDecoder.height.takeIf { it > 0 } ?: height
            receivedFps = (received - lastReceived) * 1000.0 / duration
            val description = String.format(
                java.util.Locale.ROOT,
                "CarLife %d×%d · 接收 %.1f / 预览 %.1f FPS",
                actualWidth, actualHeight,
                receivedFps,
                (rendered - lastRendered) * 1000.0 / duration,
            )
            lastReport = now
            lastReceived = received
            lastRendered = rendered
            val keepaliveAge = link.keepaliveAgeMs()
            if (hasPicture && keepaliveAge >= 15_000 && !heartbeatWarned) {
                heartbeatWarned = true
                DevLog.event("protocol", "heartbeat_timeout", linkedMapOf(
                    "ageMs" to keepaliveAge, "keepaliveCount" to link.keepaliveCount()), "W")
            } else if (heartbeatWarned && keepaliveAge in 0L..5_000L) {
                heartbeatWarned = false
                DevLog.event("protocol", "heartbeat_recovered", linkedMapOf("ageMs" to keepaliveAge))
            }
            android.util.Log.i("CarWithinPreview", description + " · 解码输入丢帧 " + surfaceDecoder.dropped)
            dispatch { mutableState.update { it.copy(source = description, width = actualWidth, height = actualHeight) } }
            if (surfaceDecoder.needsKeyFrame && now - lastRequested >= 3000) {
                lastRequested = now
                receiver.execute { requestFrame() }
            }
        }

        /** 仪表盘/健康探针用的高频摘要，不进逐帧日志。 */
        fun stats(): Map<String, Any?> = linkedMapOf(
            "receivedFrames" to received,
            "receivedFps" to receivedFps,
            "hasPicture" to hasPicture,
            "lastFrameAgeMs" to lastFrameAgeMs(),
            "heartbeatAgeMs" to link.keepaliveAgeMs(),
            "spsBytes" to (sps?.size ?: 0),
            "ppsBytes" to (pps?.size ?: 0),
            "passthrough" to passthroughClaimed,
            "passthroughQueue" to passthroughQueue.size,
            "passthroughDrops" to passthroughDrops,
            "decodeDropped" to surfaceDecoder.dropped,
        )

        fun lastFrameAgeMs(): Long {
            val at = lastFrameAt
            return if (at == 0L) Long.MAX_VALUE else SystemClock.elapsedRealtime() - at
        }

        private fun dispatch(block: () -> Unit) {
            main.post { if (source === this) block() }
        }

        @Synchronized
        fun close() {
            closed = true
            link.stop()
            surfaceDecoder.closeCodec()
            instrumentDecoder?.release()
            instrumentDecoder = null
            passthroughQueue.clear()
            preview.clear()
        }
    }

    companion object {
        private const val CHANNEL = "projection"
        private const val STOP = "com.example.carwithin.STOP_PROJECTION"

        internal fun scaleTitle(scale: StreamProfile.Scale) = when (scale) {
            StreamProfile.Scale.STRETCH -> "拉伸铺满（无黑边）"
            StreamProfile.Scale.CROP -> "裁切铺满（不变形）"
            StreamProfile.Scale.FIT -> "完整显示（留黑边）"
        }
    }
}
