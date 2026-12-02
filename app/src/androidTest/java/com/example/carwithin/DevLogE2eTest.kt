package com.example.carwithin

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * BDD end-to-end test for the always-on diagnostics log.
 *
 * Given the always-on JSONL diagnostics log, When the app records a message,
 * Then one-tap export contains the environment snapshot, the message and round metadata.
 */
@RunWith(AndroidJUnit4::class)
class DevLogE2eTest {

    @Test
    fun givenMessagesRecorded_thenExportContainsSnapshotsAndLogs() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        DevLog.init(context)
        DevLog.setEnabled(context, true)

        val marker = "e2e-devlog-" + System.currentTimeMillis()
        val session = DevLog.beginSession()
        DevLog.i("E2E", marker)
        DevLog.flushNow()
        DevLog.incident("e2e", mapOf("marker" to marker))
        DevLog.flushNow()

        val report = DevLog.buildJsonExport().readText()
        assertTrue("缺少导出头", report.contains("\"format\":\"jsonl") && report.contains("2\""))
        assertTrue("缺少设备快照", report.contains("\"category\":\"device\""))
        assertTrue("缺少音频快照", report.contains("\"category\":\"audio\""))
        assertTrue("消息未写入日志", report.contains(marker))
        assertTrue("缺少轮次记录", report.contains("\"category\":\"round\""))
        assertTrue("缺少会话号", report.contains("\"session\":\"$session\""))
        assertTrue("缺少单调时钟", report.contains("\"ms\":"))
        assertTrue("缺少模块标签", report.contains("\"mod\":\"system\""))
        assertTrue("缺少异常留档", report.contains("\"category\":\"incident\""))
    }
}
