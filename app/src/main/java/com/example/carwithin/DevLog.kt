package com.example.carwithin

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaCodecList
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.RandomAccessFile
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 诊断日志（黑匣子）：默认开启，启动即写，一行一个 JSON（JSON Lines）。
 *
 * <p>每次进程启动是一轮（round），写入 filesDir/diagnostics/diag-&lt;轮次&gt;-&lt;pid&gt;-&lt;分片&gt;.jsonl。
 * 整个目录（含 incident/ 异常留档）上限 1 GiB，超过时从最旧文件开始删除；单文件 64 MiB 自动分片。
 * 每条记录都带墙上时间 ts、开机单调时钟 ms、4 位会话号 session、模块 mod 与级别 lvl，
 * 高频数据不进逐帧日志，只进每 10 秒一行的 dash 快照。
 *
 * <p>落盘用 [MmapLineWriter]（mmap）：进程崩溃/被强杀时最后几行仍在页缓存里；导出或异常留档时
 * 才 force。最近 3 分钟的日志同时留在内存环形缓冲里，断连、连续 3 秒无画面、崩溃会冻结成
 * incident/ 下的独立文件。导出把当前与历史轮次、incident、旧崩溃记录合并成单个 .jsonl，
 * 优先直接分享到微信。所有内容只在本机应用私有目录，导出前不联网。
 */
object DevLog {
    private const val PREFS = "devlog"
    private const val KEY_ENABLED = "dev_log_enabled"
    private const val KEY_DUMP = "dev_log_dump"
    private const val KEY_LAST_EXIT = "last_exit_check_at"
    private const val TAG = "CarWithin"
    private const val CAP_BYTES = 1L * 1024 * 1024 * 1024
    private const val MAX_FILE_BYTES = 64L * 1024 * 1024
    private const val MAP_CHUNK_BYTES = 1 shl 20
    private const val DEDUP_FLUSH_MS = 800L
    private const val DEDUP_MAX_COUNT = 500
    private const val DASH_INTERVAL_MS = 10_000L
    private const val STALL_MS = 3_000L
    private const val RING_WINDOW_MS = 180_000L
    private const val RING_MAX_CHARS = 2 * 1024 * 1024
    private const val INCIDENT_COOLDOWN_MS = 30_000L
    private const val INCIDENT_TAIL_BYTES = 512 * 1024
    private const val MAX_DUMP_BYTES = 4096

    private val tsFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX")
    private val stampFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    private class Rec(
        val category: String,
        val event: String,
        val dataJson: String,
        val ts: String,
        val ms: Long,
        val session: String,
        val mod: String,
        val lvl: String,
        val msg: String?,
    )
    private class Flush(val latch: CountDownLatch, val trim: Boolean)
    private class Incident(
        val kind: String,
        val detail: Map<String, Any?>,
        val session: String,
        val latch: CountDownLatch?,
    )
    private class RingLine(val ms: Long, val line: String)

    /** 一秒钟探针：投屏链路还活着但多久没新画面。由 ProjectionService 提供。 */
    data class StallProbe(
        val videoActive: Boolean = false,
        val videoFrameAgeMs: Long = -1,
        val outputActive: Boolean = false,
        val outputFrameAgeMs: Long = -1,
        val detail: Map<String, Any?> = emptyMap(),
    )

    @Volatile private var enabled = true
    @Volatile private var dumpEnabled = true
    @Volatile private var initialized = false
    private lateinit var app: Context
    private lateinit var dir: File
    private lateinit var incidentDir: File
    private lateinit var roundStart: String
    @Volatile private var sessionId = "----"
    @Volatile private var sessionStartedAt = 0L
    @Volatile private var snapshotProvider: (() -> Map<String, Any?>)? = null
    @Volatile private var stallProbe: (() -> StallProbe)? = null
    @Volatile private var exportLocked = false

    private val queue = ArrayBlockingQueue<Any>(8192)
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "diag-writer").apply { isDaemon = true } }
    private val telemetry = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "diag-telemetry").apply { isDaemon = true } }

    @Volatile private var fileWriter: MmapLineWriter? = null
    @Volatile private var currentFile: File? = null
    @Volatile private var written = 0L
    private var part = 0
    @Volatile private var dropped = 0L
    @Volatile private var writtenEvents = 0L
    @Volatile private var incidentFiles = 0
    @Volatile private var lastStatsLogAt = 0L
    private var lastDashAt = 0L
    private var videoStalled = false
    private var outputStalled = false

    // 写线程私有：连续重复记录合并
    private var pending: Rec? = null
    private var pendingKey = ""
    private var pendingCount = 0
    private var pendingFirst = ""
    private var pendingLast = ""
    private var lastRecAt = 0L

    // 最近 3 分钟环形缓冲（写线程写，任意线程读，短锁保护）
    private val ringLock = Any()
    private val ring = ArrayDeque<RingLine>()
    private var ringChars = 0

    private val incidentLock = Any()
    private val lastIncidentAt = HashMap<String, Long>()

    private var monitorsInstalled = false
    private var crashInstalled = false

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            app = context.applicationContext
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            enabled = prefs.getBoolean(KEY_ENABLED, true)
            dumpEnabled = prefs.getBoolean(KEY_DUMP, true)
            dir = File(app.filesDir, "diagnostics").apply { mkdirs() }
            incidentDir = File(dir, "incident").apply { mkdirs() }
            roundStart = stampFormat.format(LocalDateTime.now())
            initialized = true
            lastDashAt = SystemClock.elapsedRealtime()
            writer.execute { drainLoop() }
            installCrashHandler()
            installSystemMonitors()
            if (enabled) {
                openRound()
                record("session", "start", linkedMapOf<String, Any?>(
                    "app" to app.packageName,
                    "version" to BuildConfig.VERSION_NAME,
                    "versionCode" to BuildConfig.VERSION_CODE,
                    "pid" to android.os.Process.myPid(),
                    "round" to roundStart,
                    "enabled" to enabled,
                    "dump" to dumpEnabled,
                ), "system", "I", null)
                reportPreviousExit()
                startupSnapshot()
            } else {
                cleanupSpace()
            }
            telemetry.scheduleWithFixedDelay({
                if (enabled) runCatching { tick() }
            }, 1, 1, TimeUnit.SECONDS)
        }
    }

    fun isEnabled(): Boolean = enabled

    @JvmStatic
    fun isDumpEnabled(): Boolean = dumpEnabled

    fun setDumpEnabled(context: Context, on: Boolean) {
        init(context)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_DUMP, on).apply()
        dumpEnabled = on
        record("settings", "dump", linkedMapOf("enabled" to on), "system", "I", null)
    }

    fun setEnabled(context: Context, on: Boolean) {
        init(context)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()
        if (on) {
            enabled = true
            if (fileWriter == null) {
                openRound()
                record("session", "start", linkedMapOf<String, Any?>(
                    "app" to app.packageName, "version" to BuildConfig.VERSION_NAME,
                    "versionCode" to BuildConfig.VERSION_CODE, "pid" to android.os.Process.myPid(),
                    "round" to roundStart, "enabled" to true), "system", "I", null)
            }
            record("app", "log", linkedMapOf<String, Any?>("message" to "诊断日志已开启"), "system", "I", "诊断日志已开启")
        } else {
            record("app", "log", linkedMapOf<String, Any?>("message" to "诊断日志已关闭"), "system", "I", "诊断日志已关闭")
            enabled = false
        }
        flushNow()
    }

    /** 一次投屏尝试生成一个 4 位会话号；同一次骑行断连重连各算一次。 */
    fun beginSession(): String {
        val id = String.format(Locale.US, "%04x", kotlin.random.Random.nextInt(0x10000))
        sessionId = id
        sessionStartedAt = SystemClock.elapsedRealtime()
        record("session", "begin", linkedMapOf("session" to id), "system", "I", null)
        return id
    }

    fun endSession(reason: String) {
        if (sessionId == "----") return
        val duration = if (sessionStartedAt == 0L) -1L else SystemClock.elapsedRealtime() - sessionStartedAt
        record("session", "end", linkedMapOf(
            "session" to sessionId, "reason" to reason, "durationMs" to duration), "system", "I", null)
        sessionId = "----"
        sessionStartedAt = 0L
    }

    /** ProjectionService 注册实时快照，让周期记录也能带上投屏/PXC/CarLife 状态。 */
    fun setSnapshotProvider(provider: (() -> Map<String, Any?>)?) {
        snapshotProvider = provider
    }

    /** 注册 1 秒健康探针：连续 3 秒无新画面会被冻结成 incident。 */
    fun setStallProbe(probe: (() -> StallProbe)?) {
        stallProbe = probe
    }

    /** 立即写一条实时快照，供服务启动后补齐上下文。 */
    fun snapshotNow() {
        if (!initialized) return
        telemetry.execute { if (enabled) runCatching { dashboard() } }
    }

    @JvmStatic
    fun i(tag: String, message: String) {
        android.util.Log.i(tag, message)
        record("app", "log", linkedMapOf<String, Any?>("tag" to tag, "message" to message),
            moduleForTag(tag), "I", message)
    }

    @JvmStatic
    fun w(tag: String, message: String) {
        android.util.Log.w(tag, message)
        record("app", "log", linkedMapOf<String, Any?>("tag" to tag, "message" to "WARN " + message),
            moduleForTag(tag), "W", message)
    }

    fun log(message: String) = i(TAG, message)

    /** 每秒性能统计只落盘每 10 秒一次，UI 仍每秒更新。 */
    fun videoStats(message: String) {
        android.util.Log.i("Perf", message)
        val now = SystemClock.elapsedRealtime()
        if (now - lastStatsLogAt < DASH_INTERVAL_MS) return
        lastStatsLogAt = now
        record("app", "log", linkedMapOf<String, Any?>("tag" to "Perf", "message" to message), "video", "I", message)
    }

    /** 结构化事件：mod = transport/protocol/video/audio/touch/system。 */
    fun event(mod: String, event: String, data: Map<String, Any?> = emptyMap(), lvl: String = "I") {
        record("event", event, data, mod, lvl, null)
    }

    /**
     * 原始报文 Hex Dump（默认开启）。视频帧绝不调用；控制帧最多 4 KiB，超出标记 truncated。
     * Java 侧用 DevLog.dump(...)。
     */
    @JvmStatic
    fun dump(module: String, label: String, bytes: ByteArray) {
        if (!dumpEnabled || bytes.isEmpty()) return
        val n = minOf(bytes.size, MAX_DUMP_BYTES)
        val hex = StringBuilder(n * 2)
        for (i in 0 until n) {
            val v = bytes[i].toInt() and 0xFF
            hex.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0x0F])
        }
        record("app", "dump", linkedMapOf(
            "label" to label,
            "bytes" to bytes.size,
            "truncated" to (n < bytes.size),
            "hex" to hex.toString(),
        ), module, "D", null)
    }

    /** 异常自动留档：冻结最近 3 分钟日志到 incident/ 独立文件。同类 30 秒内只留一次。 */
    fun incident(kind: String, detail: Map<String, Any?> = emptyMap()) {
        if (!initialized || !enabled) return
        val now = SystemClock.elapsedRealtime()
        synchronized(incidentLock) {
            if (now - (lastIncidentAt[kind] ?: 0L) < INCIDENT_COOLDOWN_MS) return
            lastIncidentAt[kind] = now
        }
        if (!queue.offer(Incident(kind, detail, sessionId, null))) dropped++
    }

    fun incidentCount(): Int = incidentFiles

    fun statusLine(): String = if (!initialized) "未初始化" else
        "会话 " + sessionId + " · 本轮 " + (written / 1024) + " KiB · 事件 " + writtenEvents +
            " · 异常留档 " + incidentCount() + " · 上限 1 GB"

    fun currentDiagnosticPath(): String = currentFile?.absolutePath.orEmpty()

    private fun moduleForTag(tag: String): String = when {
        tag.startsWith("CarLife") -> "protocol"
        tag == "Transport" -> "transport"
        tag == "Mirror" || tag == "Perf" -> "video"
        tag == "PXC" -> "protocol"
        tag == "Touch" -> "touch"
        tag == "Audio" -> "audio"
        else -> "system"
    }

    private fun record(
        category: String,
        event: String,
        data: Map<String, Any?>,
        mod: String,
        lvl: String,
        msg: String?,
    ) {
        if (!enabled || !initialized || exportLocked) return
        val json = runCatching { JSONObject.wrap(data)?.toString() ?: "{}" }.getOrDefault("{}")
        val rec = Rec(category, event, json, tsFormat.format(OffsetDateTime.now()),
            SystemClock.elapsedRealtime(), sessionId, mod, lvl, msg)
        if (!queue.offer(rec)) dropped++
    }

    // ---------------------------------------------------------------- 写线程：合并 + 落盘

    private fun drainLoop() {
        val batch = ArrayList<Any>(256)
        while (true) {
            try {
                val first = queue.poll(500, TimeUnit.MILLISECONDS)
                if (first == null) {
                    flushPending()
                    continue
                }
                batch.clear()
                batch.add(first)
                queue.drainTo(batch, 255)
                for (item in batch) {
                    when (item) {
                        is Flush -> {
                            flushPending()
                            flushFile(item.trim)
                            item.latch.countDown()
                        }
                        is Incident -> {
                            flushPending()
                            runCatching { writeIncidentFile(item.kind, item.detail, item.session) }
                            flushFile(true)
                            item.latch?.countDown()
                        }
                        is Rec -> accept(item)
                        else -> Unit
                    }
                }
                if (pending != null && SystemClock.elapsedRealtime() - lastRecAt > DEDUP_FLUSH_MS) flushPending()
            } catch (interrupted: InterruptedException) {
                return
            } catch (failure: Throwable) {
                android.util.Log.w(TAG, "diag write failed: " + failure.message)
            }
        }
    }

    private fun accept(rec: Rec) {
        lastRecAt = SystemClock.elapsedRealtime()
        val key = rec.mod + "\u0000" + rec.lvl + "\u0000" + rec.category + "\u0000" + rec.event + "\u0000" + rec.dataJson
        val p = pending
        if (p != null && key == pendingKey) {
            pendingCount++
            pendingLast = rec.ts
            if (pendingCount >= DEDUP_MAX_COUNT) flushPending()
            return
        }
        flushPending()
        pending = rec
        pendingKey = key
        pendingCount = 1
        pendingFirst = rec.ts
        pendingLast = rec.ts
    }

    private fun flushPending() {
        val p = pending ?: return
        pending = null
        pendingKey = ""
        val count = pendingCount
        pendingCount = 0
        val obj = JSONObject()
        obj.put("ts", pendingFirst)
        obj.put("ms", p.ms)
        obj.put("session", p.session)
        obj.put("mod", p.mod)
        obj.put("lvl", p.lvl)
        obj.put("category", p.category)
        obj.put("event", p.event)
        if (p.msg != null) obj.put("msg", p.msg)
        if (count > 1) {
            obj.put("count", count)
            obj.put("lastTs", pendingLast)
        }
        obj.put("data", JSONObject(p.dataJson))
        writeLine(obj.toString())
    }

    private fun flushFile(trim: Boolean) {
        runCatching { if (trim) fileWriter?.trim() else fileWriter?.flush() }
    }

    /** 等待写线程把队列与合并缓冲落盘；导出与崩溃留档前调用。 */
    fun flushNow(timeoutMs: Long = 2000, trim: Boolean = true) {
        if (!initialized) return
        val latch = CountDownLatch(1)
        if (!queue.offer(Flush(latch, trim))) {
            flushFile(trim)
            return
        }
        runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    @Synchronized
    private fun writeLine(line: String) {
        try {
            if (fileWriter == null || (fileWriter?.size ?: 0L) >= MAX_FILE_BYTES) rollFile()
            val out = fileWriter ?: return
            out.append(line)
            written = out.size
            writtenEvents++
            addRing(line)
        } catch (failure: Throwable) {
            android.util.Log.w(TAG, "diag append failed: " + failure.message)
            runCatching { fileWriter?.close() }
            fileWriter = null
        }
    }

    @Synchronized
    private fun rollFile() {
        runCatching { fileWriter?.close() }
        fileWriter = null
        openRound()
    }

    @Synchronized
    private fun openRound() {
        part++
        val file = File(dir, "diag-" + roundStart + "-" + android.os.Process.myPid() + "-" +
            String.format(Locale.US, "%02d", part) + ".jsonl")
        currentFile = file
        fileWriter = MmapLineWriter(file, MAP_CHUNK_BYTES)
        written = 0
        writeLine(jsonLine("session", "file", linkedMapOf<String, Any?>(
            "name" to file.name, "part" to part, "capBytes" to CAP_BYTES,
            "maxFileBytes" to MAX_FILE_BYTES, "mmap" to true)))
        cleanupSpace()
    }

    /** 1 GiB 上限：diag 与 incident 一起按最后修改时间从最旧删，绝不删当前文件。 */
    private fun cleanupSpace() {
        val files = ArrayList<File>()
        dir.listFiles { f -> f.isFile && f.name.startsWith("diag-") && f.name.endsWith(".jsonl") }
            ?.let { files.addAll(it) }
        incidentDir.listFiles { f -> f.isFile }?.let { files.addAll(it) }
        if (files.isEmpty()) {
            incidentFiles = 0
            return
        }
        files.sortBy { it.lastModified() }
        var total = files.sumOf { it.length() }
        val reserve = 8L * 1024 * 1024
        for (file in files) {
            if (total <= CAP_BYTES - reserve) break
            if (file == currentFile) continue
            val size = file.length()
            if (file.delete()) total -= size
        }
        incidentFiles = incidentDir.listFiles { f -> f.isFile }?.size ?: 0
    }

    private fun addRing(line: String) {
        val now = SystemClock.elapsedRealtime()
        synchronized(ringLock) {
            ring.addLast(RingLine(now, line))
            ringChars += line.length
            while (ring.isNotEmpty() &&
                (now - ring.first.ms > RING_WINDOW_MS || ringChars > RING_MAX_CHARS)) {
                ringChars -= ring.removeFirst().line.length
            }
        }
    }

    private fun ringSnapshot(): List<String> = synchronized(ringLock) {
        ring.map { it.line }
    }

    private fun jsonLine(category: String, event: String, data: Map<String, Any?>): String {
        val obj = JSONObject()
        obj.put("ts", tsFormat.format(OffsetDateTime.now()))
        obj.put("ms", SystemClock.elapsedRealtime())
        obj.put("session", sessionId)
        obj.put("mod", "system")
        obj.put("lvl", "I")
        obj.put("category", category)
        obj.put("event", event)
        obj.put("data", JSONObject.wrap(data) ?: JSONObject())
        return obj.toString()
    }

    // ---------------------------------------------------------------- 异常留档

    private fun writeIncidentFile(kind: String, detail: Map<String, Any?>, session: String) {
        val file = File(incidentDir, "incident-" + stampFormat.format(LocalDateTime.now()) + "-" +
            session + "-" + safeName(kind) + ".jsonl")
        val snapshot = ringSnapshot()
        val meta = linkedMapOf<String, Any?>(
            "kind" to kind,
            "detail" to detail,
            "session" to session,
            "device" to (Build.MANUFACTURER + " " + Build.MODEL),
            "android" to Build.VERSION.RELEASE,
            "app" to BuildConfig.VERSION_NAME,
            "windowMs" to RING_WINDOW_MS,
            "lines" to snapshot.size,
            "snapshot" to runCatching { snapshotProvider?.invoke() }.getOrNull(),
        )
        incidentFiles++
        BufferedWriter(FileWriter(file)).use { out ->
            out.write(jsonLine("incident", "meta", meta))
            out.newLine()
            for (line in snapshot) {
                out.write(line)
                out.newLine()
            }
        }
        cleanupSpace()
    }

    private fun safeName(value: String): String =
        value.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(40)

    private fun tick() {
        val probe = stallProbe
        if (probe != null) runCatching { checkStalls(probe.invoke()) }
        val now = SystemClock.elapsedRealtime()
        if (now - lastDashAt >= DASH_INTERVAL_MS) {
            lastDashAt = now
            runCatching { dashboard() }
        }
    }

    private fun checkStalls(probe: StallProbe) {
        if (probe.videoActive && probe.videoFrameAgeMs >= STALL_MS) {
            if (!videoStalled) {
                videoStalled = true
                val detail = linkedMapOf<String, Any?>(
                    "ageMs" to probe.videoFrameAgeMs, "probe" to probe.detail)
                event("video", "stall", detail, "W")
                incident("video_stall", detail)
            }
        } else if (videoStalled) {
            videoStalled = false
            event("video", "recovered", linkedMapOf("ageMs" to probe.videoFrameAgeMs))
        }
        if (probe.outputActive && probe.outputFrameAgeMs >= STALL_MS) {
            if (!outputStalled) {
                outputStalled = true
                val detail = linkedMapOf<String, Any?>(
                    "ageMs" to probe.outputFrameAgeMs, "probe" to probe.detail)
                event("video", "output_stall", detail, "W")
                incident("output_stall", detail)
            }
        } else if (outputStalled) {
            outputStalled = false
            event("video", "output_recovered", linkedMapOf("ageMs" to probe.outputFrameAgeMs))
        }
    }

    // ---------------------------------------------------------------- 快照

    private fun startupSnapshot() {
        record("device", "build", linkedMapOf<String, Any?>(
            "manufacturer" to Build.MANUFACTURER, "model" to Build.MODEL,
            "device" to Build.DEVICE, "product" to Build.PRODUCT,
            "android" to Build.VERSION.RELEASE, "sdk" to Build.VERSION.SDK_INT,
            "abis" to Build.SUPPORTED_ABIS.joinToString(","),
            "fingerprint" to Build.FINGERPRINT,
        ), "system", "I", null)
        record("cpu", "snapshot", cpuSnapshot(), "system", "I", null)
        record("memory", "snapshot", memorySnapshot(), "system", "I", null)
        record("battery", "snapshot", batterySnapshot(), "system", "I", null)
        record("thermal", "snapshot", thermalSnapshot(), "system", "I", null)
        record("audio", "snapshot", audioSnapshot(), "system", "I", null)
        record("bluetooth", "snapshot", bluetoothSnapshot(), "system", "I", null)
        record("wifi", "snapshot", wifiSnapshot(), "system", "I", null)
        record("network", "interfaces", linkedMapOf("list" to interfacesSnapshot()), "system", "I", null)
        record("carwith", "packages", carwithSnapshot(), "system", "I", null)
        record("settings", "projection", settingsMap("projection"), "system", "I", null)
        record("settings", "handlebar", settingsMap("handlebar"), "system", "I", null)
        record("dash", "note", linkedMapOf(
            "message" to "车机侧不开放日志接口；PXC 协商/帧计数/未知帧见 diagnostics 与 app 日志",
            "dump" to dumpEnabled), "system", "I", null)
    }

    /** 一条仪表盘快照，替代原来每 60 秒的多行快照，降低常态写入量。 */
    private var lastMusicActive: Boolean? = null

    private var lastThermalStatus: Int? = null

    private fun dashboard() {
        val thermal = thermalSnapshot()
        val thermalStatus = thermal["thermalStatus"] as? Int
        if (thermalStatus != null && thermalStatus != lastThermalStatus) {
            if (lastThermalStatus != null) {
                event("system", "thermal", linkedMapOf(
                    "from" to lastThermalStatus, "to" to thermalStatus), "W")
            }
            lastThermalStatus = thermalStatus
        }
        val audio = audioSnapshot()
        val musicActive = audio["musicActive"] as? Boolean
        if (musicActive != null && musicActive != lastMusicActive) {
            if (lastMusicActive != null) {
                event("audio", if (musicActive) "playback_start" else "playback_stop")
            }
            lastMusicActive = musicActive
        }
        val data = linkedMapOf<String, Any?>(
            "cpu" to cpuSnapshot(),
            "memory" to memorySnapshot(),
            "battery" to batterySnapshot(),
            "thermal" to thermal,
            "audio" to audio,
            "bluetooth" to bluetoothSnapshot(),
            "wifi" to wifiSnapshot(),
            "network" to linkedMapOf("list" to interfacesSnapshot()),
            "diagnostics" to runCatching { snapshotProvider?.invoke() }.getOrNull(),
        )
        record("dash", "snapshot", data, "system", "I", null)
    }

    private fun readProc(path: String): String = runCatching { File(path).readText().trim() }.getOrDefault("")

    private fun cpuSnapshot(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "cores" to Runtime.getRuntime().availableProcessors(),
        "loadavg" to readProc("/proc/loadavg"),
        "stat" to readProc("/proc/stat").lineSequence().firstOrNull().orEmpty(),
        "processCpuTicks" to runCatching {
            val line = File("/proc/self/stat").readText()
            val rest = line.substring(line.lastIndexOf(')') + 2).split(' ')
            rest[11].toLong() + rest[12].toLong()
        }.getOrDefault(-1L),
        "maxHeapMb" to Runtime.getRuntime().maxMemory() / 1024 / 1024,
    )

    private fun memorySnapshot(): Map<String, Any?> = runCatching {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        linkedMapOf<String, Any?>(
            "availMb" to mi.availMem / 1024 / 1024,
            "totalMb" to mi.totalMem / 1024 / 1024,
            "lowMemory" to mi.lowMemory,
            "thresholdMb" to mi.threshold / 1024 / 1024,
        )
    }.getOrElse { linkedMapOf<String, Any?>("error" to it.message) }

    private fun batterySnapshot(): Map<String, Any?> = runCatching {
        val intent = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val bm = app.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        linkedMapOf<String, Any?>(
            "capacity" to bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),
            "chargeCounter" to bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER),
            "temperatureC" to (intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)?.div(10.0) ?: -1.0),
            "voltageMv" to (intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1),
            "status" to (intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1),
        )
    }.getOrElse { linkedMapOf<String, Any?>("error" to it.message) }

    private fun thermalSnapshot(): Map<String, Any?> = runCatching {
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        linkedMapOf<String, Any?>(
            "thermalStatus" to (if (Build.VERSION.SDK_INT >= 29) pm.currentThermalStatus else -1),
            "powerSave" to pm.isPowerSaveMode,
            "deviceIdle" to (if (Build.VERSION.SDK_INT >= 23) pm.isDeviceIdleMode else false),
        )
    }.getOrElse { linkedMapOf<String, Any?>("error" to it.message) }

    private fun audioSnapshot(): Map<String, Any?> = runCatching {
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        linkedMapOf<String, Any?>(
            "musicVolume" to am.getStreamVolume(AudioManager.STREAM_MUSIC),
            "musicMax" to am.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
            "musicActive" to am.isMusicActive,
            "outputs" to am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map {
                linkedMapOf<String, Any?>("name" to it.productName, "type" to it.type)
            },
        )
    }.getOrElse { linkedMapOf<String, Any?>("error" to it.message) }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun bluetoothSnapshot(): Map<String, Any?> = runCatching {
        val bm = app.getSystemService(android.bluetooth.BluetoothManager::class.java)
        val adapter = bm?.adapter
        val bonded: Any = try {
            adapter?.bondedDevices?.map {
                linkedMapOf<String, Any?>("name" to it.name, "address" to it.address)
            } ?: emptyList<Any>()
        } catch (e: SecurityException) { "permission_denied" }
        linkedMapOf<String, Any?>(
            "supported" to (adapter != null),
            "enabled" to runCatching { adapter?.isEnabled }.getOrNull(),
            "name" to runCatching { adapter?.name }.getOrNull(),
            "bonded" to bonded,
        )
    }.getOrElse { linkedMapOf<String, Any?>("error" to it.message) }

    @Suppress("DEPRECATION")
    private fun wifiSnapshot(): Map<String, Any?> = runCatching {
        val wm = app.getSystemService(android.net.wifi.WifiManager::class.java)
        val info = runCatching { wm?.connectionInfo }.getOrNull()
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        linkedMapOf<String, Any?>(
            "enabled" to runCatching { wm?.isWifiEnabled }.getOrNull(),
            "ssid" to runCatching { info?.ssid }.getOrNull(),
            "bssid" to runCatching { info?.bssid }.getOrNull(),
            "rssi" to runCatching { info?.rssi }.getOrNull(),
            "linkSpeedMbps" to runCatching { info?.linkSpeed }.getOrNull(),
            "frequencyMhz" to runCatching { info?.frequency }.getOrNull(),
            "ip" to intToIp(runCatching { info?.ipAddress }.getOrNull() ?: 0),
            "wifiTransport" to (caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ?: false),
            "validated" to (caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: false),
            "downKbps" to (caps?.linkDownstreamBandwidthKbps ?: 0),
            "upKbps" to (caps?.linkUpstreamBandwidthKbps ?: 0),
        )
    }.getOrElse { linkedMapOf<String, Any?>("error" to it.message) }

    private fun intToIp(value: Int): String =
        (value and 0xFF).toString() + "." + (value shr 8 and 0xFF) + "." +
            (value shr 16 and 0xFF) + "." + (value shr 24 and 0xFF)

    private fun interfacesSnapshot(): List<Map<String, Any?>> = runCatching<List<Map<String, Any?>>> {
        java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback }
            .map { ni ->
                linkedMapOf<String, Any?>(
                    "name" to ni.name,
                    "addresses" to java.util.Collections.list(ni.inetAddresses)
                        .filterIsInstance<java.net.Inet4Address>().map { it.hostAddress.orEmpty() },
                )
            }
    }.getOrElse { emptyList() }

    @Suppress("DEPRECATION")
    private fun carwithSnapshot(): Map<String, Any?> {
        val pm = app.packageManager
        val packages = listOf(
            "com.miui.carlink", "com.baidu.carlife.xiaomi", "com.baidu.carlife",
            "com.oplus.ocar", "com.baidu.carlife.oppo", "com.tencent.mm",
        )
        val result = linkedMapOf<String, Any?>()
        for (pkg in packages) {
            result[pkg] = runCatching {
                val info = pm.getPackageInfo(pkg, 0)
                linkedMapOf<String, Any?>(
                    "installed" to true,
                    "versionName" to info.versionName,
                    "versionCode" to (if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()),
                )
            }.getOrElse { linkedMapOf<String, Any?>("installed" to false) }
        }
        return result
    }

    /** 内测阶段不做脱敏：Wi-Fi 密码、MAC、蓝牙名原样保留，方便定位配对问题。 */
    private fun settingsMap(name: String): Map<String, Any?> = runCatching {
        val prefs = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        val out = linkedMapOf<String, Any?>()
        for ((key, value) in prefs.all) out[key] = value
        out
    }.getOrElse { linkedMapOf<String, Any?>("error" to it.message) }

    // ---------------------------------------------------------------- 系统存活

    private fun installSystemMonitors() {
        if (monitorsInstalled) return
        monitorsInstalled = true
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            }
            ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    when (intent.action) {
                        Intent.ACTION_SCREEN_ON -> event("system", "screen_on")
                        Intent.ACTION_SCREEN_OFF -> event("system", "screen_off")
                        Intent.ACTION_USER_PRESENT -> event("system", "user_present")
                        PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> event("system", "power_save", linkedMapOf(
                            "enabled" to runCatching {
                                (app.getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode
                            }.getOrNull()))
                        PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> event("system", "device_idle", linkedMapOf(
                            "idle" to runCatching {
                                (app.getSystemService(Context.POWER_SERVICE) as PowerManager).isDeviceIdleMode
                            }.getOrNull()))
                    }
                }
            }, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        runCatching {
            app.registerComponentCallbacks(object : ComponentCallbacks2 {
                override fun onTrimMemory(level: Int) {
                    event("system", "trim_memory", linkedMapOf(
                        "level" to level, "name" to trimName(level)), "W")
                }
                override fun onLowMemory() {
                    event("system", "low_memory", emptyMap(), "W")
                }
                override fun onConfigurationChanged(newConfig: Configuration) = Unit
            })
        }
        installAudioMonitor()
    }

    private fun trimName(level: Int): String = when (level) {
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> "RUNNING_MODERATE"
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "RUNNING_LOW"
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "RUNNING_CRITICAL"
        ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> "UI_HIDDEN"
        ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "BACKGROUND"
        ComponentCallbacks2.TRIM_MEMORY_MODERATE -> "MODERATE"
        ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "COMPLETE"
        else -> level.toString()
    }

    /** 音频焦点/通道切换只记状态变化，不逐帧写；用于排查导航播报顶掉音乐、头盔耳机没声。 */
    private fun installAudioMonitor() {
        runCatching {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val handler = Handler(Looper.getMainLooper())
            am.registerAudioDeviceCallback(object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                    val sinks = addedDevices.filter { it.isSink }.map(::audioDevice)
                    if (sinks.isNotEmpty()) event("audio", "device_added", linkedMapOf("devices" to sinks))
                }
                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                    val sinks = removedDevices.filter { it.isSink }.map(::audioDevice)
                    if (sinks.isNotEmpty()) event("audio", "device_removed", linkedMapOf("devices" to sinks))
                }
            }, handler)
        }
    }

    private fun audioDevice(info: AudioDeviceInfo): Map<String, Any?> = linkedMapOf(
        "name" to info.productName, "type" to info.type, "id" to info.id, "sink" to info.isSink)

    /** 上次进程退出的原因：把系统强杀/ANR/Native 崩溃补成一条可读记录，并保留上一轮末尾日志。 */
    private fun reportPreviousExit() {
        if (Build.VERSION.SDK_INT < 30) return
        runCatching {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val lastCheck = prefs.getLong(KEY_LAST_EXIT, 0L)
            val now = System.currentTimeMillis()
            val cutoff = maxOf(lastCheck, now - 24 * 60 * 60 * 1000L)
            val exits = am.getHistoricalProcessExitReasons(app.packageName, 0, 5)
            var latestCrash = false
            var crashReason = ""
            for (info in exits) {
                if (info.timestamp < cutoff) continue
                val reason = exitReason(info.reason)
                val detail = linkedMapOf<String, Any?>(
                    "reason" to reason,
                    "reasonCode" to info.reason,
                    "timestamp" to info.timestamp,
                    "description" to info.description,
                    "importance" to info.importance,
                    "rssKb" to info.rss,
                    "pssKb" to info.pss,
                )
                record("system", "previous_exit", detail, "system", "W", null)
                if (isCrashReason(info.reason)) {
                    latestCrash = true
                    crashReason = reason
                }
            }
            prefs.edit().putLong(KEY_LAST_EXIT, now).apply()
            if (latestCrash) preservePreviousRound(crashReason)
        }
    }

    private fun isCrashReason(reason: Int): Boolean =
        reason == ApplicationExitInfo.REASON_CRASH ||
            reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
            reason == ApplicationExitInfo.REASON_ANR ||
            reason == ApplicationExitInfo.REASON_LOW_MEMORY ||
            reason == ApplicationExitInfo.REASON_SIGNALED ||
            reason == ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE ||
            reason == ApplicationExitInfo.REASON_INITIALIZATION_FAILURE

    @Suppress("DEPRECATION")
    private fun exitReason(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "exit_self"
        ApplicationExitInfo.REASON_SIGNALED -> "signaled"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low_memory"
        ApplicationExitInfo.REASON_CRASH -> "crash_java"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash_native"
        ApplicationExitInfo.REASON_ANR -> "anr"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization_failure"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission_change"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive_resource_usage"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "user_requested"
        ApplicationExitInfo.REASON_USER_STOPPED -> "user_stopped"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency_died"
        ApplicationExitInfo.REASON_OTHER -> "other"
        ApplicationExitInfo.REASON_FREEZER -> "freezer"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "package_state_change"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "package_updated"
        else -> "reason_$reason"
    }

    /** Native/ANR 崩溃时上一轮来不及冻结：新进程启动时把上一轮日志尾部搬进 incident/。 */
    private fun preservePreviousRound(reason: String) {
        val previous = dir.listFiles { f ->
            f.isFile && f.name.startsWith("diag-") && f.name.endsWith(".jsonl") && f != currentFile
        }?.maxByOrNull { it.lastModified() } ?: return
        val lines = tailJsonLines(previous, INCIDENT_TAIL_BYTES)
        if (lines.isEmpty()) return
        runCatching {
            val file = File(incidentDir, "incident-" + stampFormat.format(LocalDateTime.now()) + "-" +
                sessionId + "-previous-" + safeName(reason) + ".jsonl")
            BufferedWriter(FileWriter(file)).use { out ->
                out.write(jsonLine("incident", "previous_round", linkedMapOf(
                    "kind" to "previous_exit",
                    "reason" to reason,
                    "source" to previous.name,
                    "lines" to lines.size,
                )))
                out.newLine()
                for (line in lines) {
                    out.write(line)
                    out.newLine()
                }
            }
            incidentFiles++
            cleanupSpace()
        }
    }

    private fun tailJsonLines(file: File, maxBytes: Int): List<String> = runCatching {
        val length = file.length()
        if (length <= 0) return emptyList()
        val start = (length - maxBytes).coerceAtLeast(0)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val bytes = ByteArray((length - start).toInt())
            raf.readFully(bytes)
            val lines = String(bytes, Charsets.UTF_8).lineSequence()
                .filter { it.startsWith("{") }
                .toList()
            if (start > 0) lines.drop(1) else lines
        }
    }.getOrDefault(emptyList())

    // ---------------------------------------------------------------- 崩溃

    private fun installCrashHandler() {
        if (crashInstalled) return
        crashInstalled = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                flushNow(500, trim = false)
                val ring = ringSnapshot()
                val file = File(incidentDir, "crash-" + stampFormat.format(LocalDateTime.now()) + "-" +
                    sessionId + ".log")
                file.writeText(buildString {
                    append("崩溃线程：").append(thread.name).append('\n')
                    append(environment()).append('\n')
                    append(error.stackTraceToString()).append('\n')
                    append("== 最近 ").append(RING_WINDOW_MS / 1000).append(" 秒日志 ==\n")
                    ring.forEach { append(it).append('\n') }
                })
                cleanupSpace()
            }
            previous?.uncaughtException(thread, error)
        }
    }

    fun environment(): String = buildString {
        appendLine("== 环境 ==")
        appendLine("设备: " + Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.DEVICE + "/" + Build.PRODUCT + ")")
        appendLine("系统: Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ") / " + Build.DISPLAY)
        appendLine("ABI: " + Build.SUPPORTED_ABIS.joinToString(",") + " / 指纹: " + Build.FINGERPRINT)
        appendLine("应用: " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + "), 包名 " + app.packageName)
        runCatching {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            appendLine("内存: 可用 " + mi.availMem / 1024 / 1024 + " MB / 总计 " + mi.totalMem / 1024 / 1024 + " MB，低内存=" + mi.lowMemory)
            appendLine("CPU 核心: " + Runtime.getRuntime().availableProcessors() + "，进程堆上限 " + Runtime.getRuntime().maxMemory() / 1024 / 1024 + " MB")
        }
        runCatching {
            val bm = app.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            appendLine("电池: " + bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) + "%，充电计数 " +
                bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER))
        }
        if (Build.VERSION.SDK_INT >= 29) runCatching {
            val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            appendLine("热状态: " + pm.currentThermalStatus + "，省电模式=" + pm.isPowerSaveMode +
                "，Doze=" + pm.isDeviceIdleMode)
        }
        runCatching {
            val dm = app.resources.displayMetrics
            appendLine("屏幕: " + dm.widthPixels + "×" + dm.heightPixels + " @" + dm.densityDpi + "dpi")
        }
        runCatching {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            appendLine("音频: 媒体音量 " + am.getStreamVolume(AudioManager.STREAM_MUSIC) + "/" + max +
                "，音乐活动=" + am.isMusicActive + "，车把控制=" + HandlebarBridge.isEnabled(app) + "/" + HandlebarBridge.storedMode(app))
        }
        appendLine("诊断日志: " + currentDiagnosticPath() + "（" + written + " B / 本轮）")
        appendLine("诊断会话: " + sessionId + "，mmap=" + true + "，hexDump=" + dumpEnabled +
            "，异常留档=" + incidentCount())
        appendLine()
    }

    /**
     * H.264 编解码器列表供售后日志参考；JSONL 导出不再使用它，保留给环境文本。
     */
    fun codecSummary(): String = buildString {
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (info.supportedTypes.none { it.contains("avc", true) }) continue
            appendLine("  " + info.name + " 编码=" + info.isEncoder)
        }
    }

    // ---------------------------------------------------------------- 导出

    /**
     * 一键导出：把当前与历史轮次、incident、旧崩溃日志合并成单个 .jsonl，并附带当前环境与实时快照。
     * 用流式复制，避免把 1 GiB 历史一次性读进内存。
     */
    fun buildJsonExport(extra: Map<String, Any?> = emptyMap()): File {
        exportLocked = true
        try {
            flushNow()
            val outDir = File(app.cacheDir, "devlogs").apply { mkdirs() }
            val file = File(outDir, "CarWithin-diagnostics-" + stampFormat.format(LocalDateTime.now()) + ".jsonl")
            BufferedWriter(FileWriter(file)).use { out ->
                fun line(category: String, event: String, data: Map<String, Any?>) {
                    out.write(jsonLine(category, event, data))
                    out.newLine()
                }
                line("meta", "export", linkedMapOf<String, Any?>(
                    "app" to app.packageName,
                    "version" to BuildConfig.VERSION_NAME,
                    "versionCode" to BuildConfig.VERSION_CODE,
                    "exportedAt" to tsFormat.format(OffsetDateTime.now()),
                    "format" to "jsonl/2",
                    "capBytes" to CAP_BYTES,
                    "maxFileBytes" to MAX_FILE_BYTES,
                    "mmap" to true,
                    "session" to sessionId,
                    "droppedLines" to dropped,
                    "incidents" to incidentCount(),
                    "dump" to dumpEnabled,
                ))
                line("device", "build", linkedMapOf(
                    "manufacturer" to Build.MANUFACTURER, "model" to Build.MODEL,
                    "android" to Build.VERSION.RELEASE, "sdk" to Build.VERSION.SDK_INT,
                    "fingerprint" to Build.FINGERPRINT))
                line("cpu", "snapshot", cpuSnapshot())
                line("memory", "snapshot", memorySnapshot())
                line("battery", "snapshot", batterySnapshot())
                line("thermal", "snapshot", thermalSnapshot())
                line("audio", "snapshot", audioSnapshot())
                line("bluetooth", "snapshot", bluetoothSnapshot())
                line("wifi", "snapshot", wifiSnapshot())
                line("carwith", "packages", carwithSnapshot())
                line("settings", "projection", settingsMap("projection"))
                line("settings", "handlebar", settingsMap("handlebar"))
                line("diagnostics", "snapshot", extra)

                val rounds = dir.listFiles { f -> f.isFile && f.name.startsWith("diag-") && f.name.endsWith(".jsonl") }
                    ?.sortedBy { it.name } ?: emptyList()
                for (round in rounds) {
                    line("round", "file", linkedMapOf<String, Any?>(
                        "name" to round.name,
                        "bytes" to round.length(),
                        "modified" to round.lastModified(),
                    ))
                    copyJsonLines(round, out)
                }

                val incidents = incidentDir.listFiles { f -> f.isFile }?.sortedBy { it.name } ?: emptyList()
                for (incident in incidents) {
                    line("incident", "file", linkedMapOf<String, Any?>(
                        "name" to incident.name,
                        "bytes" to incident.length(),
                        "modified" to incident.lastModified(),
                    ))
                    if (incident.name.endsWith(".jsonl")) copyJsonLines(incident, out)
                    else runCatching {
                        line("crash", "file", linkedMapOf<String, Any?>(
                            "name" to incident.name,
                            "content" to incident.readText(),
                        ))
                    }
                }
                val crashes = dir.listFiles { f -> f.isFile && f.name.startsWith("crash-") }
                    ?.sortedBy { it.name } ?: emptyList()
                for (crash in crashes) {
                    line("crash", "file", linkedMapOf<String, Any?>(
                        "name" to crash.name,
                        "content" to runCatching { crash.readText() }.getOrDefault(""),
                    ))
                }
            }
            return file
        } finally {
            exportLocked = false
        }
    }

    /** 复制 JSONL；跳过 mmap 预分配产生的尾部 NUL 行。 */
    private fun copyJsonLines(file: File, out: BufferedWriter) {
        runCatching {
            BufferedReader(file.reader()).useLines { lines ->
                for (entry in lines) {
                    if (entry.startsWith("{")) {
                        out.write(entry)
                        out.newLine()
                    }
                }
            }
        }
    }

    /** 一键分享全链路日志：优先直接给微信，没有微信则弹系统分享框。 */
    fun shareJson(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "CarWithin 诊断日志")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = android.content.ClipData.newRawUri("CarWithin 诊断日志", uri)
        }
        val wechat = Intent(send).setPackage("com.tencent.mm")
        val target = if (wechat.resolveActivity(context.packageManager) != null) wechat
                     else Intent.createChooser(send, "分享诊断日志")
        if (context !is android.app.Activity) target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(target)
    }
}
