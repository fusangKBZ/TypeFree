package com.typefree.ime.v321

import com.typefree.ime.bubble.CapturedChatContext
import com.typefree.ime.bubble.ChatScreenContextExtractor
import com.typefree.ime.bubble.RawScreenTextNode
import com.typefree.ime.bubble.TypeFreeAccessibilityService
import com.typefree.ime.bubble.ViewportOcrExtractor
import com.typefree.ime.data.AppSettings
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ChatScreenContextExtractorTest {

    @After
    fun tearDown() {
        TypeFreeAccessibilityService.debugSimulatedNodesForTest = null
        TypeFreeAccessibilityService.debugSimulatedScreenshotBase64ForTest = null
        ViewportOcrExtractor.debugSimulatedOcrNodesForTest = null
    }

    @Test
    fun fig1RealDeviceRegression_filtersMobileQqAvatarCards_RoleBadges_andDingTalkGroupHeaders() {
        val noiseSamples = listOf(
            "[管理员]",
            "【管理员】",
            "玄冰是仓鼠 资料卡",
            "张三的头像",
            "李四 个人资料卡",
            "归属于 蚂蚁集团",
            "内部群",
            "外部群",
            "全员群",
            "部门群",
            "动画表情",
            "查看原图"
        )
        for (noise in noiseSamples) {
            assertTrue(
                "Expected '$noise' to be filtered as UI/avatar noise",
                ChatScreenContextExtractor.isNoiseText(noise)
            )
        }

        // Simulate Fig 1 Mobile QQ NT accessibility tree where bubble text is custom Canvas (not in A11y tree)
        // and only group header, avatar profile card, role badge, and sender nickname exist in A11y:
        val qqNoiseOnlyNodes = listOf(
            RawScreenTextNode(
                text = "玄冰是仓鼠 资料卡",
                boundsTop = 420,
                boundsBottom = 510,
                boundsLeft = 28,
                boundsRight = 118,
                className = "android.widget.ImageView"
            ),
            RawScreenTextNode(
                text = "[管理员]",
                boundsTop = 420,
                boundsBottom = 460,
                boundsLeft = 136,
                boundsRight = 236,
                className = "android.widget.TextView"
            ),
            RawScreenTextNode(
                text = "玄冰是仓鼠",
                boundsTop = 420,
                boundsBottom = 460,
                boundsLeft = 248,
                boundsRight = 420,
                className = "android.widget.TextView"
            ),
            RawScreenTextNode(
                text = "张三的头像",
                boundsTop = 640,
                boundsBottom = 730,
                boundsLeft = 28,
                boundsRight = 118,
                className = "android.widget.ImageView"
            ),
            RawScreenTextNode(
                text = "归属于 蚂蚁集团",
                boundsTop = 220,
                boundsBottom = 260,
                boundsLeft = 120,
                boundsRight = 420,
                className = "android.widget.TextView"
            ),
            RawScreenTextNode(
                text = "内部群",
                boundsTop = 220,
                boundsBottom = 260,
                boundsLeft = 440,
                boundsRight = 540,
                className = "android.widget.TextView"
            )
        )

        val extracted = ChatScreenContextExtractor.extractChatContext(
            nodes = qqNoiseOnlyNodes,
            screenWidth = 1080,
            screenHeight = 2400,
            packageName = "com.tencent.mobileqq",
            appName = "QQ"
        )
        assertTrue(
            "Mobile QQ avatar/role/nickname nodes must never be mistaken for chat messages: ${extracted.formattedMessages}",
            extracted.messages.isEmpty()
        )
    }

    @Test
    fun mergeAccessibilityAndOcrMessages_fillsZeroA11yFromOcr_andDeduplicatesOverlappingBubbles() {
        // Case 1: 0 A11y messages + 2 OCR messages (Mobile QQ NT custom Canvas bubbles)
        val ocrOnly = listOf(
            "[对方] 不对百度除了ocr之外是屎",
            "[对方] 豆包语音识别比它强太多了"
        )
        val mergedFromEmpty = ChatScreenContextExtractor.mergeAccessibilityAndOcrMessages(
            a11yMessages = emptyList(),
            ocrMessages = ocrOnly,
            maxMessages = 10
        )
        assertEquals(2, mergedFromEmpty.size)
        assertEquals("[对方] 不对百度除了ocr之外是屎", mergedFromEmpty[0])
        assertEquals("[对方] 豆包语音识别比它强太多了", mergedFromEmpty[1])

        // Case 2: Partial A11y + OCR with overlapping message (punctuation/space variance) + new custom bubble
        val a11yList = listOf(
            "[对方] 不对，百度除了 OCR 之外是屎！"
        )
        val ocrList = listOf(
            "[对方] 不对百度除了ocr之外是屎",
            "[我] 确实，我们直接上端侧离线OCR"
        )
        val mergedOverlap = ChatScreenContextExtractor.mergeAccessibilityAndOcrMessages(
            a11yMessages = a11yList,
            ocrMessages = ocrList,
            maxMessages = 10
        )
        assertEquals(2, mergedOverlap.size)
        assertEquals("[对方] 不对，百度除了 OCR 之外是屎！", mergedOverlap[0])
        assertEquals("[我] 确实，我们直接上端侧离线OCR", mergedOverlap[1])
    }

    @Test
    fun viewportOcrPipeline_runsEvenWhenSendScreenshotDisabled_andDropsScreenshotOnHighRiskOcr() = runBlocking {
        // 1. Inverse coordinate mapping verification
        val mapped = ViewportOcrExtractor.mapOcrLineToScreenNode(
            text = "不对百度除了ocr之外是屎",
            left = 96,
            top = 200,
            right = 460,
            bottom = 250,
            cropX = 0,
            cropY = 211,
            scaleRatio = 720f / 1080f
        )
        assertNotNull(mapped)
        assertEquals(144, mapped!!.boundsLeft)
        assertEquals(211 + 300, mapped.boundsTop)

        // 2. When chatContextSendScreenshot == false (or pure-text model), OCR still extracts custom Canvas text
        // and syncs redactionSession + messageCount back into CapturedChatContext, while screenshotJpegBase64 stays ""
        TypeFreeAccessibilityService.debugSimulatedNodesForTest = "com.tencent.mobileqq" to listOf(
            RawScreenTextNode(
                text = "玄冰是仓鼠 资料卡",
                boundsTop = 420,
                boundsBottom = 510,
                boundsLeft = 28,
                boundsRight = 118,
                className = "android.widget.ImageView"
            )
        )
        ViewportOcrExtractor.debugSimulatedOcrNodesForTest = listOf(
            RawScreenTextNode(
                text = "不对百度除了ocr之外是屎",
                boundsTop = 520,
                boundsBottom = 600,
                boundsLeft = 140,
                boundsRight = 680
            ),
            RawScreenTextNode(
                text = "有事打我电话 13812345678",
                boundsTop = 660,
                boundsBottom = 740,
                boundsLeft = 140,
                boundsRight = 660
            )
        )
        TypeFreeAccessibilityService.debugSimulatedScreenshotBase64ForTest = "SIMULATED_JPEG_BASE64"

        val textOnlySettings = AppSettings(
            chatContextReplyEnabled = true,
            chatContextDisclosureAccepted = true,
            chatContextSendScreenshot = false
        )
        val outcomeTextOnly = TypeFreeAccessibilityService.captureChatViewportOutcomeIfAvailable(
            expectedPackage = "com.tencent.mobileqq",
            settings = textOnlySettings,
            isIncognitoMode = false,
            isPasswordInput = false,
            ignoreChatContextForTurn = false
        )
        assertNotNull(outcomeTextOnly)
        assertEquals("", outcomeTextOnly!!.screenshotJpegBase64)
        assertEquals(2, outcomeTextOnly.mergedMessages.size)
        assertEquals("[对方] 不对百度除了ocr之外是屎", outcomeTextOnly.mergedMessages[0])
        assertTrue(outcomeTextOnly.mergedMessages[1].contains("[手机号_1]"))
        assertEquals(1, outcomeTextOnly.redactionSession.redactionCount)

        val syncedCtx = CapturedChatContext(
            packageName = "com.tencent.mobileqq",
            appName = "QQ"
        ).withViewportOutcome(outcomeTextOnly)
        assertEquals(2, syncedCtx.messageCount)
        assertEquals(1, syncedCtx.redactionCount)
        assertEquals("", syncedCtx.screenshotJpegBase64)

        // 3. When chatContextSendScreenshot == true, but OCR detects a high-risk OTP credential in custom Canvas,
        // screenshotJpegBase64 is immediately circuit-broken to "" while redacted text context is preserved
        ViewportOcrExtractor.debugSimulatedOcrNodesForTest = listOf(
            RawScreenTextNode(
                text = "登录验证码是 849201 请勿泄露",
                boundsTop = 520,
                boundsBottom = 600,
                boundsLeft = 140,
                boundsRight = 680
            )
        )
        val screenshotEnabledSettings = textOnlySettings.copy(chatContextSendScreenshot = true)
        val outcomeHighRisk = TypeFreeAccessibilityService.captureChatViewportOutcomeIfAvailable(
            expectedPackage = "com.tencent.mobileqq",
            settings = screenshotEnabledSettings,
            isIncognitoMode = false,
            isPasswordInput = false,
            ignoreChatContextForTurn = false
        )
        assertNotNull(outcomeHighRisk)
        assertTrue(outcomeHighRisk!!.redactionSession.hasHighRiskCredentials)
        assertEquals("High-risk OCR credential must drop screenshot immediately", "", outcomeHighRisk.screenshotJpegBase64)
        assertTrue(outcomeHighRisk.mergedMessages.first().contains("[验证码_1]"))
    }

    @Test
    fun accessibilityConfigAndGradleVersion_matchV321Spec() {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val root = if (File(cwd, "app/src/main").exists()) cwd else (cwd.parentFile ?: cwd)

        val a11yXml = File(root, "app/src/main/res/xml/accessibility_service_config.xml").readText()
        assertTrue(
            "accessibility_service_config.xml must declare android:canTakeScreenshot=\"true\"",
            a11yXml.contains("android:canTakeScreenshot=\"true\"")
        )

        val gradleProps = File(root, "gradle.properties").readText()
        val versionCodeMatch = Regex("""TYPEFREE_VERSION_CODE=(\d+)""").find(gradleProps)
        val versionNameMatch = Regex("""TYPEFREE_VERSION_NAME=([0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.-]+)?)""").find(gradleProps)
        assertNotNull("gradle.properties must define TYPEFREE_VERSION_CODE", versionCodeMatch)
        assertNotNull("gradle.properties must define SemVer TYPEFREE_VERSION_NAME", versionNameMatch)
        assertTrue((versionCodeMatch!!.groupValues[1].toInt()) >= 30)

        val gradleKts = File(root, "app/build.gradle.kts").readText()
        assertTrue(gradleKts.contains("TYPEFREE_VERSION_CODE"))
        assertTrue(gradleKts.contains("TYPEFREE_VERSION_NAME"))
        assertTrue(gradleKts.contains("com.google.mlkit:text-recognition-chinese:16.0.1"))

        assertTrue(ChatScreenContextExtractor.isSupportedMessagingApp("com.alibaba.aliding"))
    }
}
