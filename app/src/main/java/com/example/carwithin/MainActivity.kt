package com.example.carwithin

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.remember
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.ui.unit.IntOffset
import com.example.carwithin.ui.theme.CarWithinTheme
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color as UiColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var projection by mutableStateOf<ProjectionService?>(null)
    private var bound = false
    private var resumed by mutableStateOf(false)
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            projection = (binder as ProjectionService.LocalBinder).service
        }

        override fun onServiceDisconnected(name: ComponentName) {
            projection = null
        }
    }
    private var pendingEasyConnAfterPerm = false
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasWifiPermission()) {
            if (pendingEasyConnAfterPerm) {
                pendingEasyConnAfterPerm = false
                projection?.connectSavedEasyConn()
            } else {
                projection?.scan()
            }
        } else {
            pendingEasyConnAfterPerm = false
            projection?.record("请授予附近 Wi-Fi 设备或精确位置权限，然后重新连接")
        }
    }
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startQrScanner()
        else android.widget.Toast.makeText(this, "请授予相机权限以扫描仪表二维码", android.widget.Toast.LENGTH_SHORT).show()
    }
    private var pendingJsonExport = false
    private val bluetoothPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        doExportJson()
    }

    private val qrScanner = registerForActivityResult(ScanContract()) { result ->
        val text = result.contents ?: return@registerForActivityResult
        handleQrText(text, autoConnect = true)
    }

    private fun launchQrScan() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startQrScanner()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startQrScanner() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("请对准摩托车仪表上的亿连投屏二维码")
            setBeepEnabled(false)
            setOrientationLocked(true)
        }
        qrScanner.launch(options)
    }

    private fun handleQrText(raw: String, autoConnect: Boolean) {
        val svc = projection ?: return
        svc.applyQrText(raw)
            .onSuccess { parsed ->
                val modeTip = if (parsed.recommendedMode() == EasyConnQrParser.LinkMode.WIFI_DIRECT) "WLAN 直连" else "车机热点"
                android.widget.Toast.makeText(
                    this,
                    "已填入 ${parsed.ssid()}（$modeTip）",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
                if (autoConnect) {
                    connectEasyConnWithPermission(svc, parsed.recommendedMode())
                }
            }
            .onFailure {
                android.widget.Toast.makeText(this, "解析失败：${it.message}", android.widget.Toast.LENGTH_LONG).show()
                svc.record("二维码解析失败：${it.message}")
            }
    }

    private fun connectEasyConnWithPermission(svc: ProjectionService, mode: EasyConnQrParser.LinkMode) {
        if (mode == EasyConnQrParser.LinkMode.WIFI_AP || hasWifiPermission()) {
            svc.connectSavedEasyConn()
        } else {
            pendingEasyConnAfterPerm = true
            permissions.launch(
                if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
                else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            )
        }
    }

    /** 导出全链路 JSONL：先确保读蓝牙配对信息的权限，再打包并分享。 */
    private fun exportFullChainJson() {
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            pendingJsonExport = true
            bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        doExportJson()
    }

    private fun doExportJson() {
        pendingJsonExport = false
        val svc = projection
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) {
                runCatching { DevLog.buildJsonExport(svc?.diagnosticsSnapshot() ?: emptyMap<String, Any?>()) }.getOrNull()
            }
            if (file == null) {
                android.widget.Toast.makeText(this@MainActivity, "全链路日志打包失败", android.widget.Toast.LENGTH_LONG).show()
                return@launch
            }
            runCatching { DevLog.shareJson(this@MainActivity, file) }.onFailure {
                android.widget.Toast.makeText(this@MainActivity, "分享失败：${it.message}", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DevLog.init(this)
        enableEdgeToEdge()
        bound = bindService(Intent(this, ProjectionService::class.java), connection, Context.BIND_AUTO_CREATE)
        setContent { CarWithinTheme { Interface() } }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    private enum class Page { HOME, SETTINGS, OUTPUT, ABOUT, HISTORY, DIAGNOSTICS, FULLSCREEN }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Interface() {
        var page by rememberSaveable { mutableStateOf(Page.HOME) }
        var outputParent by rememberSaveable { mutableStateOf(Page.HOME) }
        fun showOutput(parent: Page) {
            outputParent = parent
            page = Page.OUTPUT
        }
        fun depth(destination: Page) = when (destination) {
            Page.HOME -> 0
            Page.OUTPUT -> if (outputParent == Page.SETTINGS) 2 else 1
            Page.SETTINGS, Page.FULLSCREEN -> 1
            Page.ABOUT, Page.DIAGNOSTICS -> 2
            Page.HISTORY -> 3
        }
        var automatic by remember {
            mutableStateOf(getSharedPreferences("android_updates", MODE_PRIVATE).getBoolean("enabled", true))
        }
        var checking by remember { mutableStateOf(false) }
        var result by remember { mutableStateOf<UpdateResult?>(null) }
        var autoStartSuppressed by remember { mutableStateOf<String?>(null) }
        val service = projection
        val state = service?.state?.collectAsState()?.value ?: ProjectionState()
        val idle = service != null && !state.carLifeRunning && !state.outputRunning && !state.connecting
        fun check(manual: Boolean) {
            if (checking) return
            checking = true
            lifecycleScope.launch {
                try {
                    val update = AndroidUpdates.inspect()
                    AndroidUpdates.markChecked(this@MainActivity, true)
                    val current = projection?.state?.value
                    val stillIdle = current != null && !current.carLifeRunning && !current.outputRunning && !current.connecting
                    if (manual || (resumed && stillIdle && automatic && update != null &&
                            update.build > BuildConfig.VERSION_CODE && update.minSdk <= Build.VERSION.SDK_INT)) {
                        val title = when {
                            update == null -> "尚无 Android 发布"
                            update.build <= BuildConfig.VERSION_CODE -> "已是最新版本"
                            update.minSdk > Build.VERSION.SDK_INT -> "发现更新 · 系统版本不兼容"
                            else -> "发现 Android 更新"
                        }
                        result = UpdateResult(title, update?.notes.orEmpty().ifBlank {
                            if (update == null) "公开发布后，可在这里查看版本与下载入口。" else update.release.name
                        }, update)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AndroidUpdates.markChecked(this@MainActivity, false)
                    if (manual) result = UpdateResult("检查更新失败", failure.message ?: "请稍后重试")
                } finally {
                    checking = false
                }
            }
        }
        LaunchedEffect(resumed, idle, automatic, checking, page) {
            if (resumed && idle && automatic && !checking && page == Page.HOME && AndroidUpdates.isDue(this@MainActivity)) {
                delay(2_000)
                check(false)
            }
        }
        // 春风仪表自动启动（实验）：仅前台、未运行且不在设置页时，核对 PXC 探测应答后启动本机 CarLife。
        LaunchedEffect(state.cfmotoAutoStart, state.model) { autoStartSuppressed = null }
        LaunchedEffect(resumed, page, state.cfmotoAutoStart, state.model, state.carLifeRunning,
            state.outputRunning, state.connecting, state.cfmotoIp) {
            if (service == null || !resumed || page != Page.HOME || !state.cfmotoAutoStart || !state.model.isCfmoto ||
                state.carLifeRunning || state.outputRunning || state.connecting) return@LaunchedEffect
            while (isActive) {
                val local = PxcAutoStartProbe.localWifiIPv4()
                val typed = state.cfmotoIp.trim()
                val target = if (typed.isNotEmpty()) typed else PxcAutoStartProbe.gateway(local)
                val key = "cfmoto:$local:$target"
                if (local != null && target != null && key != autoStartSuppressed) {
                    val verified = withContext(Dispatchers.IO) { PxcAutoStartProbe.verify(local, target, 10930, 800) }
                    val current = service.state.value
                    if (verified && current.cfmotoAutoStart && current.model.isCfmoto &&
                        !current.carLifeRunning && !current.outputRunning && !current.connecting) {
                        autoStartSuppressed = key
                        service.record("实验自动启动：已核对春风 PXC 探测应答，启动本机 CarLife")
                        service.startCarLife(withInstrument = true, canReconnect = hasWifiPermission())
                        openCarLink(this@MainActivity, service)
                    }
                }
                delay(3_000)
            }
        }
        fun back() {
            page = when (page) {
                Page.ABOUT, Page.DIAGNOSTICS -> Page.SETTINGS
                Page.HISTORY -> Page.ABOUT
                Page.OUTPUT -> outputParent
                else -> Page.HOME
            }
        }
        BackHandler(page != Page.HOME) { back() }
        if (page == Page.FULLSCREEN && service != null) {
            Box(Modifier.fillMaxSize().background(UiColor(0xFF030819))) {
                AndroidView(
                    modifier = Modifier.align(Alignment.Center).fillMaxWidth()
                        .aspectRatio(state.width.toFloat() / state.height),
                    factory = { PreviewView(it, service) },
                )
                TextButton(onClick = { back() }, modifier = Modifier.align(Alignment.TopStart).statusBarsPadding()) {
                    Text("‹ 完成", color = UiColor.White)
                }
            }
        } else {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                topBar = {
                    Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
                        .statusBarsPadding().heightIn(min = 64.dp).padding(horizontal = 16.dp)) {
                        val title = when (page) {
                            Page.HOME -> "CarWithin"
                            Page.SETTINGS -> "设置"
                            Page.OUTPUT -> "仪表投屏"
                            Page.ABOUT -> "关于"
                            Page.HISTORY -> "版本记录"
                            Page.DIAGNOSTICS -> "诊断与实验"
                            Page.FULLSCREEN -> "CarLife"
                        }
                        Text(
                            title,
                            modifier = Modifier.align(if (page == Page.HOME) Alignment.CenterStart else Alignment.Center),
                            style = if (page == Page.HOME) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (page != Page.HOME && page != Page.ABOUT) {
                            FilledTonalIconButton(onClick = { back() }, modifier = Modifier.align(Alignment.CenterStart)) {
                                Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回")
                            }
                        }
                        if (page == Page.ABOUT) {
                            TextButton(onClick = { back() }, modifier = Modifier.align(Alignment.CenterEnd)) { Text("完成") }
                        } else if (page == Page.HOME) {
                            FilledTonalIconButton(onClick = { page = Page.SETTINGS }, modifier = Modifier.align(Alignment.CenterEnd)) {
                                Icon(Icons.Outlined.Settings, "设置")
                            }
                        }
                    }
                },
            ) { padding ->
                // Read the M3 Expressive motion-physics tokens once at composition time.
                val pageSpatial = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
                val pageEffects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
                AnimatedContent(
                    targetState = page,
                    modifier = Modifier.fillMaxSize().padding(padding).clipToBounds(),
                    transitionSpec = {
                        val direction = if (depth(targetState) >= depth(initialState)) 1 else -1
                        val spatial = pageSpatial
                        val effects = pageEffects
                        (slideInHorizontally(spatial) { direction * it / 5 } + fadeIn(effects)) togetherWith
                            (slideOutHorizontally(spatial) { -direction * it / 7 } + fadeOut(effects))
                    },
                    label = "CarWithin page transition",
                ) { visiblePage ->
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(22.dp),
                    ) {
                        when (visiblePage) {
                            Page.HOME -> {
                                if (service == null) Text("正在启动投屏服务…")
                                else Home(service, state, { showOutput(Page.HOME) }, { page = Page.FULLSCREEN }, visiblePage == page)
                            }
                            Page.OUTPUT -> if (service != null) Output(service, state)
                            Page.SETTINGS -> {
                                Group("连接与画面") {
                                    Setting(Icons.Outlined.Share, Accent.Primary, "当前输出", state.model.title) { showOutput(Page.SETTINGS) }
                                    Rule()
                                    var showScale by remember { mutableStateOf(false) }
                                    Box {
                                        Setting(ImageVector.vectorResource(R.drawable.ic_output_screen), Accent.Secondary, "画面填充模式",
                                            ProjectionService.scaleTitle(state.scale)) { showScale = true }
                                        DropdownMenu(showScale, { showScale = false }) {
                                            StreamProfile.Scale.values().forEach { mode ->
                                                DropdownMenuItem(text = { Text(ProjectionService.scaleTitle(mode)) }, onClick = {
                                                    service?.selectScale(mode)
                                                    showScale = false
                                                })
                                            }
                                        }
                                    }
                                    if (state.model.isEasyConn) {
                                        Rule()
                                        var showCanvas by remember { mutableStateOf(false) }
                                        Box {
                                            Setting(Icons.Outlined.Settings, Accent.Primary, "CarLife 画布尺寸", state.canvasPreset.title,
                                                enabled = !state.carLifeRunning) { showCanvas = true }
                                            DropdownMenu(showCanvas, { showCanvas = false }) {
                                                CarLifeCanvasPreset.entries.forEach { preset ->
                                                    DropdownMenuItem(text = { Text(preset.title) }, onClick = {
                                                        service?.selectCanvasPreset(preset)
                                                        showCanvas = false
                                                    })
                                                }
                                            }
                                        }
                                    }
                                    Rule()
                                    var expanded by remember { mutableStateOf(false) }
                                    Box {
                                        Setting(ImageVector.vectorResource(R.drawable.ic_frame_speed), Accent.Secondary, "画面帧率", "${state.fps} FPS",
                                            enabled = idle) { expanded = true }
                                        DropdownMenu(expanded, { expanded = false }) {
                                            listOf(20, 25, 30).forEach { fps ->
                                                DropdownMenuItem(text = { Text("$fps FPS") }, onClick = {
                                                    service?.selectFps(fps)
                                                    expanded = false
                                                })
                                            }
                                        }
                                    }
                                    if (state.model.isCfmoto) {
                                        Rule()
                                        Setting(ImageVector.vectorResource(R.drawable.ic_output_screen), Accent.Secondary, "春风画面",
                                            if (state.model == InstrumentModel.CFMOTO_FIVE) "800×386 · H.264 · PXC · 25 FPS"
                                            else "1024×516 · H.264 · PXC · 30 FPS")
                                    }
                                    Text("画面填充模式可在投屏过程中实时切换；CarLife 画布尺寸在重新启动 CarLife 后生效。",
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Group("更新") {
                                    Setting(Icons.Outlined.Refresh, Accent.Primary, "自动检查更新", trailing = {
                                        Switch(automatic, onCheckedChange = {
                                            automatic = it
                                            getSharedPreferences("android_updates", MODE_PRIVATE).edit()
                                                .putBoolean("enabled", it).apply()
                                        })
                                    })
                                }
                                Group("支持") {
                                    Setting(Icons.Outlined.FavoriteBorder, Accent.Error, "关注作者", "抖音", external = true) { open("https://v.douyin.com/x64M2NbYj0A/") }
                                    Rule()
                                    Setting(ImageVector.vectorResource(R.drawable.ic_support_coffee), Accent.Tertiary, "请我喝杯咖啡", "支付宝", external = true) {
                                        open("https://qr.alipay.com/fkx16608y1puemmltuocze0")
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.Build, Accent.Secondary, "诊断与实验") { page = Page.DIAGNOSTICS }
                                    Rule()
                                    Setting(Icons.Outlined.Info, Accent.Primary, "关于", BuildConfig.VERSION_NAME) { page = Page.ABOUT }
                                }
                            }
                            Page.ABOUT -> {
                                Group {
                                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                                        ) {
                                            Image(painterResource(R.drawable.carwithin_ios_icon), null,
                                                Modifier.size(60.dp).clip(MaterialTheme.shapes.large))
                                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Text("CarWithin", style = MaterialTheme.typography.titleLarge,
                                                    fontWeight = FontWeight.Bold)
                                                Text("Android ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）",
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    style = MaterialTheme.typography.bodyMedium)
                                            }
                                        }
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .65f))
                                        Text("在安卓手机上运行本机 CarLife，并把画面投送到兼容仪表。",
                                            style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                                Group("项目") {
                                    Setting(Icons.Outlined.Share, Accent.Secondary, "GitHub 项目", external = true) { open(AndroidUpdates.REPO) }
                                    Rule()
                                    Setting(Icons.Outlined.Info, Accent.Secondary, "第三方许可") {
                                        val text = listOf("CarNine-NOTICE.txt", "KCP-LICENSE.txt").joinToString("\n\n") { file ->
                                            assets.open("licenses/$file").bufferedReader().use { it.readText() }
                                        }
                                        result = UpdateResult("第三方许可", text, url = "https://github.com/xiaolu5hao/CarNine-Ninebot/blob/main/LICENSE")
                                    }
                                }
                                Group("更新") {
                                    Setting(Icons.Outlined.Refresh, Accent.Primary, "检查更新", if (checking) "正在检查" else null,
                                        enabled = !checking) { check(true) }
                                    Rule()
                                    Setting(Icons.Outlined.DateRange, Accent.Secondary, "版本记录") { page = Page.HISTORY }
                                }
                                Text("Copyright © 2026 xmz28", Modifier.padding(horizontal = 8.dp),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Page.HISTORY -> History { release ->
                                result = UpdateResult(release.name, release.notes.ifBlank { release.tag }, url = release.url)
                            }
                            Page.DIAGNOSTICS -> {
                                var devLogEnabled by remember { mutableStateOf(DevLog.isEnabled()) }
                                var dumpEnabled by remember { mutableStateOf(DevLog.isDumpEnabled()) }
                                Group("性能") {
                                    Setting(Icons.Outlined.PlayArrow, Accent.Primary, "响应性能评分",
                                        "${state.perfScore} / 100 · " + if (state.outputRunning) "投屏中每秒更新，100 表示每帧在帧预算内" else "启动仪表投屏后开始测量")
                                    Rule()
                                    Setting(Icons.Outlined.PlayArrow, Accent.Secondary, "春风 H.264 直传（高性能）",
                                        "默认开启，跳过解码与重编码；画面异常时可关闭改用转码",
                                        trailing = {
                                            Switch(state.passthroughEnabled, onCheckedChange = { service?.setPassthrough(it) },
                                                modifier = Modifier.semantics { contentDescription = "春风直传开关" })
                                        })
                                }
                                Group("车把按键（春风 150AURA，实验）") {
                                    Setting(Icons.Outlined.Build, Accent.Secondary, "车把按键控制",
                                        "经车机蓝牙以 AVRCP 接收 ▲/▼/确认/媒体键，再转成 CarLife 硬按键 0x68008 发给小米 CarWith。仅春风车型、投屏会话建立后接管；关闭即恢复系统音量与媒体键。",
                                        trailing = {
                                            Switch(state.handlebarEnabled, onCheckedChange = { service?.setHandlebarEnabled(it) },
                                                modifier = Modifier.semantics { contentDescription = "车把按键开关" })
                                        })
                                    Rule()
                                    Setting(Icons.Outlined.PlayArrow, Accent.Tertiary,
                                        "按键映射：" + HandlebarMapping.modeTitle(state.handlebarMode),
                                        "点击切换：导航键（方向/确认）→ 媒体键（音乐）→ 混合 → 触摸滑动（高德等纯触摸界面）。") {
                                        service?.cycleHandlebarMode()
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.Build, Accent.Secondary,
                                        "硬按键协议：" + HandlebarMapping.protocolTitle(state.handlebarProtocol),
                                        "默认 CarLife 官方枚举（0x01 HOME / 0x14 OK / 0x17 上 / 0x18 下 / 0x0F 0x10 切歌）；" +
                                            "若实车只认 Android KeyEvent 码，点这里切过去对比。") {
                                        service?.cycleHandlebarProtocol()
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.PlayArrow, Accent.Primary, "测试：向 CarWith 发送“下”键",
                                        "不依赖车把蓝牙，直接验证方向硬按键；点击后看 CarWith 是否响应。") {
                                        service?.sendTestHardKey("down")
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.PlayArrow, Accent.Secondary, "测试：向 CarWith 发送“下一曲”媒体键",
                                        "验证媒体硬按键；若方向键无反应、这个有反应，说明只能走媒体键。") {
                                        service?.sendTestHardKey("next")
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.PlayArrow, Accent.Tertiary, "测试：向 CarWith 发送“确认”键",
                                        "验证确认/选中硬按键（CarLife 码 0x14 OK）。") {
                                        service?.sendTestHardKey("ok")
                                    }
                                }
                                Group("诊断日志（黑匣子 · 默认全量）") {
                                    Setting(Icons.Outlined.Build, Accent.Primary, "记录诊断日志",
                                        "mmap 边写边落盘，一条 JSON 一行；开机单调时钟 + 4 位会话号；目录上限 1GB，满了先删最旧。",
                                        trailing = {
                                            Switch(devLogEnabled, onCheckedChange = {
                                                devLogEnabled = it
                                                DevLog.setEnabled(this@MainActivity, it)
                                            }, modifier = Modifier.semantics { contentDescription = "诊断日志开关" })
                                        })
                                    Rule()
                                    Setting(Icons.Outlined.Build, Accent.Secondary, "原始报文 Hex Dump",
                                        "默认开启：CarLife / PXC 控制帧逐条记录 hex；视频帧不 dump，避免拖慢投屏。",
                                        trailing = {
                                            Switch(dumpEnabled, onCheckedChange = {
                                                dumpEnabled = it
                                                DevLog.setDumpEnabled(this@MainActivity, it)
                                            }, modifier = Modifier.semantics { contentDescription = "原始报文 Hex Dump 开关" })
                                        })
                                    Rule()
                                    Setting(Icons.Outlined.Share, Accent.Primary,
                                        "一键导出最近一次骑行日志（分享到微信）",
                                        "合并本次与历史轮次、incident 异常留档为单个 .jsonl：app / 投屏 / PXC / CarLife / CPU / 蓝牙 / Wi‑Fi / CarWith") {
                                        exportFullChainJson()
                                    }
                                    Text(
                                        DevLog.statusLine() + "\n默认开启：每 10 秒一行仪表盘快照；断连、连续 3 秒无画面、崩溃会自动冻结最近 3 分钟到 incident/。" +
                                            "只写本机应用私有目录，不联网；导出才经系统分享（优先直接到微信）。",
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        "内测版不做脱敏：日志含 Wi‑Fi 密码、MAC、蓝牙名，只发给我，不要公开上传。",
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                                Group("CarLife") {
                                    Setting(Icons.AutoMirrored.Outlined.ArrowForward, Accent.Primary, "仅连接 CarLife", enabled = !state.carLifeRunning && service != null) {
                                        service?.startCarLife()
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.Share, Accent.Secondary, "复制全部连接日志", enabled = state.logs.isNotEmpty()) {
                                        val cm = getSystemService(android.content.ClipboardManager::class.java)
                                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("CarWithinLogs", state.logs.joinToString("\n")))
                                        android.widget.Toast.makeText(this@MainActivity, "已复制 ${state.logs.size} 条日志", android.widget.Toast.LENGTH_SHORT).show()
                                    }
                                }
                                Group("仪表自动启动（实验）") {
                                    Setting(Icons.Outlined.PlayArrow, Accent.Tertiary, "检测到春风仪表自动启动",
                                        trailing = {
                                            Switch(state.cfmotoAutoStart, onCheckedChange = { service?.setCfmotoAutoStart(it) },
                                                modifier = Modifier.semantics { contentDescription = "春风仪表自动启动开关" })
                                        })
                                    Text(
                                        "默认关闭。仅支持春风 5/6.2 寸：App 在前台、未运行且不在设置页时，核对 PXC 投屏探测应答后启动本机 CarLife。需先加入仪表 Wi-Fi 并选好春风输出；不是后台唤醒。",
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Group("连接日志") {
                                    if (state.logs.isEmpty()) Text("暂无日志", Modifier.padding(16.dp))
                                    else state.logs.forEach { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                                        style = MaterialTheme.typography.bodySmall) }
                                }
                            }
                            Page.FULLSCREEN -> Unit
                        }
                    }
                }
            }
        }
        result?.let { detail ->
            AlertDialog(
                onDismissRequest = { result = null },
                title = { Text(detail.title) },
                text = {
                    Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        detail.update?.let { Text("Android ${it.version}（${it.build}）", fontWeight = FontWeight.Bold) }
                        Text(detail.message)
                    }
                },
                confirmButton = {
                    val update = detail.update
                    when {
                        update != null && update.build > BuildConfig.VERSION_CODE && update.minSdk <= Build.VERSION.SDK_INT ->
                            TextButton(onClick = { result = null; open(update.download) }) { Text("下载 APK") }
                        update != null -> TextButton(onClick = { result = null; open(update.release.url) }) { Text("发布详情") }
                        detail.url != null -> TextButton(onClick = { result = null; open(detail.url) }) { Text("打开链接") }
                        else -> TextButton(onClick = { result = null }) { Text("完成") }
                    }
                },
                dismissButton = if (detail.update != null || detail.url != null) {
                    { TextButton(onClick = { result = null }) { Text("关闭") } }
                } else null,
            )
        }
    }

    private data class UpdateResult(
        val title: String,
        val message: String,
        val update: AndroidUpdates.Update? = null,
        val url: String? = null,
    )

    @Composable
    private fun History(show: (AndroidUpdates.Release) -> Unit) {
        var items by remember { mutableStateOf<List<AndroidUpdates.Release>?>(null) }
        var failed by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            try {
                items = AndroidUpdates.history()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            }
        }
        Group {
            when {
                failed -> Text("加载失败，请稍后重试", Modifier.padding(16.dp))
                items == null -> Text("正在读取 Android 发布…", Modifier.padding(16.dp))
                items.orEmpty().isEmpty() -> Text("暂无 Android 发布记录", Modifier.padding(16.dp))
                else -> items.orEmpty().forEachIndexed { index, release ->
                    if (index > 0) Rule()
                    Setting(Icons.Outlined.DateRange, Accent.Primary, release.name) { show(release) }
                }
            }
            Rule()
            Setting(Icons.Outlined.Share, Accent.Secondary, "在 GitHub 查看", external = true) { open(AndroidUpdates.REPO + "/releases") }
        }
    }

    @Composable
    private fun Home(
        service: ProjectionService, state: ProjectionState, showOutput: () -> Unit, fullScreen: () -> Unit, showLiveSurface: Boolean,
    ) {
        Group {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text("本机 CarLife", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text("小米 CarWith / OPPO Car+", color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (state.carLifeRunning) TextButton(onClick = fullScreen) { Text("全屏") }
                }
                Box(
                    Modifier.fillMaxWidth().aspectRatio(state.width.toFloat() / state.height)
                        .clip(MaterialTheme.shapes.large).background(UiColor(0xFF080F24)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (state.carLifeRunning && showLiveSurface) {
                        AndroidView(modifier = Modifier.fillMaxSize(), factory = { PreviewView(it, service) })
                    } else {
                        Image(painterResource(R.drawable.carwithin_ios_icon), null,
                            Modifier.size(62.dp).clip(MaterialTheme.shapes.large))
                    }
                }
                Text(state.source, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!state.carLifeRunning) {
                    Text("小米手机：先连蓝牙耳机/手表，点击下方启动后进入 CarWith → 百度 CarLife 无线连接 → 开始连接。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Button(
                    onClick = {
                        if (state.carLifeRunning) service.stopCarLife()
                        else {
                            service.startCarLife(withInstrument = true, canReconnect = hasWifiPermission())
                            openCarLink(this@MainActivity, service)
                        }
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    shape = MaterialTheme.shapes.extraLarge,
                ) { Text(if (state.carLifeRunning) "停止 CarLife" else "启动本机 CarLife", style = MaterialTheme.typography.titleMedium) }
            }
        }
        Group("输出") {
            Setting(Icons.Outlined.Share, Accent.Secondary, "当前输出", state.model.title) { showOutput() }
            if (state.model.isEasyConn) {
                Rule()
                val qrSummary = if (state.qrSsid.isBlank()) "点击扫码提取 Wi-Fi 与 ID"
                else buildString {
                    append(state.qrSsid)
                    if (state.qrModelId.isNotBlank()) append(" · ID ").append(state.qrModelId)
                }
                Setting(Icons.Outlined.Search, Accent.Primary, "扫码配对仪表", qrSummary) {
                    launchQrScan()
                    showOutput()
                }
            }
            if (state.carLifeRunning || state.connected || state.outputRunning) {
                Rule()
                val status = when {
                    state.outputRunning -> "仪表投屏中"
                    state.carLifeRunning -> state.output
                    else -> "仪表已连接"
                }
                Setting(ImageVector.vectorResource(R.drawable.ic_output_screen), Accent.Primary, status) { showOutput() }
            }
        }
    }

    @Composable
    private fun Output(service: ProjectionService, state: ProjectionState) {
        var showModels by remember { mutableStateOf(false) }
        var showPasteDialog by remember { mutableStateOf(false) }
        var pasteInput by remember { mutableStateOf("") }

        var ssidInput by remember { mutableStateOf(state.qrSsid) }
        var pwdInput by remember { mutableStateOf(state.qrPassword) }
        var macInput by remember { mutableStateOf(state.qrMac) }
        var modelIdInput by remember { mutableStateOf(state.qrModelId) }
        var linkModeInput by remember { mutableStateOf(state.qrLinkMode) }

        LaunchedEffect(state.qrSsid, state.qrPassword, state.qrMac, state.qrModelId, state.qrLinkMode) {
            ssidInput = state.qrSsid
            pwdInput = state.qrPassword
            macInput = state.qrMac
            modelIdInput = state.qrModelId
            linkModeInput = state.qrLinkMode
        }

        if (showPasteDialog) {
            AlertDialog(
                onDismissRequest = { showPasteDialog = false },
                title = { Text("粘贴仪表二维码内容") },
                text = {
                    OutlinedTextField(
                        value = pasteInput,
                        onValueChange = { pasteInput = it },
                        label = { Text("http://www.carbit.com.cn/...") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        val text = pasteInput
                        showPasteDialog = false
                        handleQrText(text, autoConnect = false)
                    }) { Text("提取并填入") }
                },
                dismissButton = {
                    TextButton(onClick = { showPasteDialog = false }) { Text("取消") }
                },
            )
        }

        if (state.model.isEasyConn) {
            Group("扫码配对（自动提取密码与 ID）") {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = ::launchQrScan,
                            modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                            shape = MaterialTheme.shapes.extraLarge,
                        ) { Text("扫仪表二维码") }
                        OutlinedButton(
                            onClick = {
                                val cm = getSystemService(android.content.ClipboardManager::class.java)
                                val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString().orEmpty()
                                pasteInput = clip
                                showPasteDialog = true
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 44.dp),
                            shape = MaterialTheme.shapes.extraLarge,
                        ) { Text("粘贴二维码") }
                    }
                    OutlinedTextField(
                        value = ssidInput,
                        onValueChange = { ssidInput = it },
                        label = { Text("Wi-Fi / 直连名称 (SSID)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = pwdInput,
                        onValueChange = { pwdInput = it },
                        label = { Text("Wi-Fi 密码 (pwd)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = modelIdInput,
                            onValueChange = { modelIdInput = it },
                            label = { Text("型号 ID (modelid)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = macInput,
                            onValueChange = { macInput = it },
                            label = { Text("仪表 MAC") },
                            singleLine = true,
                            modifier = Modifier.weight(1.3f),
                        )
                    }
                    val linkModes = listOf(
                        EasyConnQrParser.LinkMode.WIFI_DIRECT to "WLAN 直连",
                        EasyConnQrParser.LinkMode.WIFI_AP to "车机热点",
                    )
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        linkModes.forEachIndexed { index, (mode, text) ->
                            SegmentedButton(
                                selected = linkModeInput == mode,
                                onClick = { linkModeInput = mode },
                                shape = SegmentedButtonDefaults.itemShape(index, linkModes.size),
                                label = { Text(text) },
                            )
                        }
                    }
                    Button(
                        onClick = {
                            service.saveQrConfig(ssidInput, pwdInput, macInput, modelIdInput, linkModeInput)
                            connectEasyConnWithPermission(service, linkModeInput)
                        },
                        enabled = !state.connected && !state.connecting && ssidInput.isNotBlank(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                        shape = MaterialTheme.shapes.extraLarge,
                    ) { Text(if (state.connected) "仪表已连接" else if (state.connecting) "正在连接…" else "保存并连接仪表") }
                    Text(
                        "扫码会自动提取名称、密码、MAC 与 ModelID。钱江赛600 等直连仪表选「WLAN 直连」；春风/贝纳利等热点仪表选「车机热点」。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (state.model.isCfmoto) {
            Group("春风仪表（PXC）") {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "让手机加入春风仪表热点，打开仪表投屏后再启动 CarLife。春风使用独立 PXC 会话（TCP 10920/10921/10922 + 探测 10930），由仪表回连后逐帧拉取画面。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    var ipInput by remember { mutableStateOf(state.cfmotoIp) }
                    LaunchedEffect(state.cfmotoIp) { ipInput = state.cfmotoIp }
                    OutlinedTextField(
                        value = ipInput,
                        onValueChange = { ipInput = it },
                        label = { Text("仪表 IP 地址（留空自动尝试 .1）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = {
                            service.selectCfmotoIp(ipInput)
                            android.widget.Toast.makeText(this@MainActivity, "已保存春风仪表 IP", android.widget.Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                        shape = MaterialTheme.shapes.extraLarge,
                    ) { Text("保存仪表 IP") }
                    Text(
                        "春风 5 寸 800×386 · 25 FPS；6.2 寸 1024×516 · 30 FPS。实际发送尺寸与帧率由仪表协商。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Group("输出设置") {
            Box {
                Setting(Icons.Outlined.Share, Accent.Secondary, "当前输出", state.model.title,
                    enabled = !state.connected && !state.connecting) { showModels = true }
                DropdownMenu(showModels, { showModels = false }) {
                    InstrumentModel.entries.forEach { model ->
                        DropdownMenuItem(text = { Text(model.title) }, onClick = {
                            service.selectModel(model)
                            showModels = false
                        })
                    }
                }
            }
            Rule()
            Setting(Icons.Outlined.CheckCircle, Accent.Primary, state.connection)
            if (!state.connected && !state.connecting) {
                Rule()
                Setting(Icons.Outlined.Search, Accent.Primary, "扫描 P2P 仪表", onClick = ::scan)
                if (state.model.isEasyConn) {
                    Rule()
                    Setting(Icons.Outlined.Refresh, Accent.Secondary, "接管当前已连 WLAN 直连") {
                        if (hasWifiPermission()) service.adoptActiveP2p()
                        else scan()
                    }
                    Rule()
                    Setting(Icons.Outlined.Refresh, Accent.Tertiary, "接管当前已连系统 Wi-Fi") {
                        service.adoptCurrentWifi()
                    }
                }
                state.peers.filter { state.model.matches(it.deviceName) }
                    .sortedWith(compareByDescending<android.net.wifi.p2p.WifiP2pDevice> {
                        val n = it.deviceName.orEmpty()
                        (state.qrSsid.isNotBlank() && n.contains(state.qrSsid, ignoreCase = true)) ||
                            n.startsWith("QJ", ignoreCase = true) || n.startsWith("DIRECT-")
                    }.thenBy { it.deviceName.orEmpty() }).forEach { device ->
                        Rule()
                        Setting(ImageVector.vectorResource(R.drawable.ic_output_screen), Accent.Secondary, device.deviceName.orEmpty(), device.deviceAddress.orEmpty()) {
                            service.connect(device)
                        }
                    }
            }
            if (state.connected || state.connecting) {
                Rule()
                Setting(Icons.Outlined.Close, Accent.Error, "断开仪表", onClick = service::disconnect)
            }
        }
        Group("投屏") {
            Text(state.output, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
            Rule()
            var showScaleHere by remember { mutableStateOf(false) }
            Box {
                Setting(ImageVector.vectorResource(R.drawable.ic_output_screen), Accent.Secondary, "画面填充模式",
                    ProjectionService.scaleTitle(state.scale)) { showScaleHere = true }
                DropdownMenu(showScaleHere, { showScaleHere = false }) {
                    StreamProfile.Scale.values().forEach { mode ->
                        DropdownMenuItem(text = { Text(ProjectionService.scaleTitle(mode)) }, onClick = {
                            service.selectScale(mode)
                            showScaleHere = false
                        })
                    }
                }
            }
            Rule()
            if (state.outputRunning) {
                Setting(ImageVector.vectorResource(R.drawable.ic_stop_screen), Accent.Error, "停止仪表投屏") { service.pauseOutput() }
            } else {
                Setting(Icons.Outlined.PlayArrow, Accent.Primary, "投送 CarLife", enabled = state.connected && state.carLifeRunning) {
                    service.startOutput(false)
                }
                Rule()
                Setting(ImageVector.vectorResource(R.drawable.ic_test_grid), Accent.Tertiary, "动态测试图", enabled = state.connected) { service.startOutput(true) }
            }
        }
        Text("让仪表进入投屏模式，再扫描并选择对应设备。", Modifier.padding(horizontal = 8.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }

    private fun open(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
            .onFailure { android.widget.Toast.makeText(this, "找不到可打开此链接的应用", android.widget.Toast.LENGTH_SHORT).show() }
    }


    private fun hasWifiPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
        else Manifest.permission.ACCESS_FINE_LOCATION
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun scan() {
        if (hasWifiPermission()) projection?.scan()
        else permissions.launch(
            if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
            else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
        )
    }

    override fun onDestroy() {
        if (bound) unbindService(connection)
        super.onDestroy()
    }

    private fun openCarLink(activity: Activity, service: ProjectionService) {
        // 1. Xiaomi CarWith open settings / connection entry
        val miAction = Intent("miui.intent.action.UCAR_CONNECT_SETTINGS")
        if (runCatching { activity.startActivity(miAction) }.isSuccess) {
            service.record("已打开小米 CarWith，请进入百度 CarLife 无线连接并点击开始连接")
            return
        }
        // Some HyperOS builds only answer the app-settings action or the explicit CarWith screen.
        val miAppSettings = Intent("miui.intent.action.UCAR_APP_SETTINGS")
        if (runCatching { activity.startActivity(miAppSettings) }.isSuccess) {
            service.record("已打开小米 CarWith，请进入百度 CarLife 无线连接并点击开始连接")
            return
        }
        val miScreen = Intent().setComponent(
            ComponentName("com.miui.carlink", "com.carwith.launcher.settings.phone.UCarScreenSettingsActivity")
        )
        if (runCatching { activity.startActivity(miScreen) }.isSuccess) {
            service.record("已打开小米 CarWith，请进入百度 CarLife 无线连接并点击开始连接")
            return
        }
        val miLauncher = packageManager.getLaunchIntentForPackage("com.miui.carlink")
        if (miLauncher != null && runCatching { activity.startActivity(miLauncher) }.isSuccess) {
            service.record("已打开小米 CarWith，请进入百度 CarLife 无线连接并点击开始连接")
            return
        }
        // 2. Fallback: OPPO Car+
        val carPlus = "com.oplus.ocar"
        val direct = Intent().setComponent(ComponentName(carPlus, "$carPlus.CarlifeActivity"))
        if (runCatching { activity.startActivity(direct) }.isSuccess) return
        val menu = packageManager.getLaunchIntentForPackage(carPlus)
        if (menu != null && runCatching { activity.startActivity(menu) }.isSuccess) {
            service.record("已打开 Car+，请进入 CarLife 连接界面")
        } else {
            service.record("未自动跳转车联页，请手动打开小米 CarWith → 百度 CarLife 无线连接")
        }
    }
}


private enum class Accent { Primary, Secondary, Tertiary, Error }

@Composable
private fun Group(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (title != null) Text(
            title,
            Modifier.padding(horizontal = 8.dp),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
        )
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
    }
}

@Composable
private fun Rule() = HorizontalDivider(
    Modifier.padding(start = 72.dp, end = 20.dp),
    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .6f),
)

@Composable
private fun Setting(
    icon: ImageVector, accent: Accent, label: String, detail: String? = null,
    enabled: Boolean = true, external: Boolean = false, trailing: (@Composable () -> Unit)? = null, onClick: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val container = when (accent) {
        Accent.Primary -> colors.primaryContainer
        Accent.Secondary -> colors.secondaryContainer
        Accent.Tertiary -> colors.tertiaryContainer
        Accent.Error -> colors.errorContainer
    }
    val onContainer = when (accent) {
        Accent.Primary -> colors.onPrimaryContainer
        Accent.Secondary -> colors.onSecondaryContainer
        Accent.Tertiary -> colors.onTertiaryContainer
        Accent.Error -> colors.onErrorContainer
    }
    val action = if (onClick == null) Modifier else Modifier.clickable(enabled = enabled, onClick = onClick)
    Row(
        Modifier.fillMaxWidth().then(action).heightIn(min = 64.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(40.dp).background(
                container.copy(alpha = if (enabled) 1f else .5f),
                MaterialTheme.shapes.medium,
            ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = onContainer, modifier = Modifier.size(22.dp))
        }
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                label,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) colors.onSurface else colors.onSurfaceVariant,
            )
            if (detail != null) Text(
                detail,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
            )
        }
        if (trailing != null) trailing()
        else if (onClick != null && enabled) Icon(
            if (external) ImageVector.vectorResource(R.drawable.ic_external_link)
            else Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = if (external) colors.primary else colors.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

private class PreviewView(context: Context, private val service: ProjectionService) :
    SurfaceView(context), SurfaceHolder.Callback {
    private var surface: android.view.Surface? = null
    private var dragging = false
    private var lastX = 0f
    private var lastY = 0f

    init {
        holder.addCallback(this)
        contentDescription = "CarLife 画面与触控区域"
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surface = holder.surface
        service.attachPreview(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        cancelTouch()
        surface?.let(service::detachPreview)
        surface = null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = send(event, MotionEvent.ACTION_DOWN)
                if (dragging) parent.requestDisallowInterceptTouchEvent(true)
                return dragging
            }
            MotionEvent.ACTION_MOVE -> if (dragging) send(event, MotionEvent.ACTION_MOVE)
            MotionEvent.ACTION_UP -> {
                if (!dragging) return false
                send(event, MotionEvent.ACTION_UP)
                dragging = false
                parent.requestDisallowInterceptTouchEvent(false)
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelTouch()
                return true
            }
        }
        return dragging
    }

    override fun performClick(): Boolean = super.performClick()

    private fun send(event: MotionEvent, action: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        lastX = (event.x / width).coerceIn(0f, 1f)
        lastY = (event.y / height).coerceIn(0f, 1f)
        return service.touch(action, lastX, lastY)
    }

    private fun cancelTouch() {
        if (dragging) {
            service.touch(MotionEvent.ACTION_UP, lastX, lastY)
            parent?.requestDisallowInterceptTouchEvent(false)
            dragging = false
        }
    }
}
