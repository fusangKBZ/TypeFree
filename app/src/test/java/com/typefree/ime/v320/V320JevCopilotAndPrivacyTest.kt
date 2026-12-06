package com.typefree.ime.v320

import com.typefree.ime.bubble.ChatScreenContextExtractor
import com.typefree.ime.bubble.RawScreenTextNode
import com.typefree.ime.ime.KeyboardTabMode
import com.typefree.ime.ime.chrome.TopBarSlotPolicy
import com.typefree.ime.privacy.ImagePrivacyGuard
import com.typefree.ime.privacy.LocalPiiRedactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V320JevCopilotAndPrivacyTest {

    private fun resolveProjectRoot(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        return if (File(cwd, "app/src/main").exists()) {
            cwd
        } else {
            cwd.parentFile ?: cwd
        }
    }

    @Test
    fun localPiiRedactor_gb11643IdCardAndLuhnBankCardValidation() {
        // Valid GB 11643-1999 18-digit ID card
        val validId = "11010519491231002X"
        // Invalid check digit (last char changed from X to 1)
        val invalidIdChecksum = "110105194912310021"
        assertTrue(LocalPiiRedactor.isValidCnIdCard18(validId))
        assertFalse(LocalPiiRedactor.isValidCnIdCard18(invalidIdChecksum))

        // Valid Luhn 19-digit bank card
        val validBankCard = "6222020200001234562"
        assertTrue("Expected valid Luhn bank card", LocalPiiRedactor.isValidLuhnBankCard(validBankCard))
        val invalidLuhnOrderNo = "6222020200001234560"
        assertFalse("Order number failing Luhn must not be treated as bank card", LocalPiiRedactor.isValidLuhnBankCard(invalidLuhnOrderNo))

        val input = "身份证 $validId，普通单号 $invalidIdChecksum，卡号 $validBankCard，订单 $invalidLuhnOrderNo"
        val session = LocalPiiRedactor.redactText(input, context = null)
        val redacted = session.redactedText

        assertTrue(redacted.contains("[证件号_1]"))
        assertTrue("Invalid checksum 18-digit number should not be redacted as ID card", redacted.contains(invalidIdChecksum))
        assertTrue(redacted.contains("[银行卡_1]"))
        assertTrue("Invalid Luhn number should not be redacted as bank card", redacted.contains(invalidLuhnOrderNo))
        assertTrue(session.hasHighRiskCredentials)

        // High-risk credentials must NEVER be restored by restoreSafePlaceholders
        val modelDraft = "已核对您的 [证件号_1] 与 [银行卡_1]"
        val restored = session.restoreSafePlaceholders(modelDraft)
        assertEquals(modelDraft, restored)
    }

    @Test
    fun localPiiRedactor_gitleaksSecretsPasswordsOtpAndReversibleContactPlaceholders() {
        val raw = """
            请联系我手机 13812345678，邮箱 founder@typefree.ai，
            收货地址：北京市海淀区中关村南大街1号院3号楼502室，取件码 3-2-1048。
            另外这是测试密钥 sk-proj-1234567890abcdefghij，登录密码是 MySecretPass99!，验证码 839201。
        """.trimIndent()

        val node = RawScreenTextNode(
            text = raw,
            boundsTop = 200,
            boundsBottom = 320,
            boundsLeft = 40,
            boundsRight = 680
        )
        val session = LocalPiiRedactor.redactText(raw, context = null, sourceNodes = listOf(node))
        val redacted = session.redactedText

        assertFalse(redacted.contains("13812345678"))
        assertFalse(redacted.contains("founder@typefree.ai"))
        assertFalse(redacted.contains("中关村南大街1号院3号楼502室"))
        assertFalse(redacted.contains("sk-proj-1234567890abcdefghij"))
        assertFalse(redacted.contains("MySecretPass99!"))
        assertFalse(redacted.contains("839201"))

        assertTrue(redacted.contains("[手机号_1]"))
        assertTrue(redacted.contains("[邮箱_1]"))
        assertTrue(redacted.contains("[地址_1]"))
        assertTrue(redacted.contains("[密钥_1]"))
        assertTrue(redacted.contains("[敏感口令_1]"))
        assertTrue(redacted.contains("[验证码_1]"))
        assertTrue(session.hasHighRiskCredentials)
        assertTrue(session.redactedNodeBounds.isNotEmpty())

        // Reversible contact info is restored locally before committing to editor,
        // while high-risk secrets/passwords/OTPs are NEVER restored!
        val llmReply = "好的，稍后发到您手机 [手机号_1] 或邮箱 [邮箱_1]，寄往 [地址_1]，绝不泄露 [密钥_1] [敏感口令_1] [验证码_1]"
        val restored = session.restoreSafePlaceholders(llmReply)
        assertTrue(restored.contains("13812345678"))
        assertTrue(restored.contains("founder@typefree.ai"))
        assertTrue(restored.contains("北京市海淀区中关村南大街1号院3号楼502室"))
        assertTrue("API key placeholder must remain redacted", restored.contains("[密钥_1]"))
        assertTrue("Password placeholder must remain redacted", restored.contains("[敏感口令_1]"))
        assertTrue("OTP placeholder must remain redacted", restored.contains("[验证码_1]"))
        assertFalse(restored.contains("sk-proj-1234567890abcdefghij"))
        assertFalse(restored.contains("MySecretPass99!"))
        assertFalse(restored.contains("839201"))
    }

    @Test
    fun imagePrivacyGuard_dropsOnHighRiskOrSettingDisabled_andComputesCharcoalMaskRects() {
        assertTrue(
            ImagePrivacyGuard.shouldDropScreenshot(
                chatContextSendScreenshot = false,
                hasHighRiskCredentials = false,
                hasPasswordNode = false,
                isIncognito = false,
                isBlacklistedPackage = false
            )
        )
        assertTrue(
            ImagePrivacyGuard.shouldDropScreenshot(
                chatContextSendScreenshot = true,
                hasHighRiskCredentials = true,
                hasPasswordNode = false,
                isIncognito = false,
                isBlacklistedPackage = false
            )
        )
        assertTrue(
            ImagePrivacyGuard.shouldDropScreenshot(
                chatContextSendScreenshot = true,
                hasHighRiskCredentials = false,
                hasPasswordNode = true,
                isIncognito = false,
                isBlacklistedPackage = false
            )
        )
        assertFalse(
            ImagePrivacyGuard.shouldDropScreenshot(
                chatContextSendScreenshot = true,
                hasHighRiskCredentials = false,
                hasPasswordNode = false,
                isIncognito = false,
                isBlacklistedPackage = false
            )
        )

        val rawNodeRect = intArrayOf(100, 300, 500, 360)
        val masked = ImagePrivacyGuard.computeMaskedRectsOnCroppedBitmap(
            rawScreenRects = listOf(rawNodeRect),
            cropTopPx = 100,
            cropHeightPx = 1000,
            sourceWidthPx = 1000,
            targetWidthPx = 500,
            targetHeightPx = 500,
            expandPaddingPx = 4
        )
        assertEquals(1, masked.size)
        val r = masked.first()
        // X: 100 * 0.5 - 4 = 46; Right: 500 * 0.5 + 4 = 254
        // Y: (300 - 100) * 0.5 - 4 = 96; Bottom: (360 - 100) * 0.5 + 4 = 134
        assertEquals(46, r[0])
        assertEquals(96, r[1])
        assertEquals(254, r[2])
        assertEquals(134, r[3])
        assertEquals(0xFF18181B.toInt(), ImagePrivacyGuard.CHARCOAL_MASK_COLOR)
    }

    @Test
    fun passwordNodeHardCircuitBreaker_blocksContextExtractionWhenAnyVisiblePasswordNodeExists() {
        val nodesWithPassword = listOf(
            RawScreenTextNode(
                text = "李总：下午三点签合同",
                boundsTop = 300,
                boundsBottom = 380,
                boundsLeft = 60,
                boundsRight = 600,
                className = "android.widget.TextView",
                isEditable = false,
                isPassword = false,
                isVisibleToUser = true
            ),
            RawScreenTextNode(
                text = "••••••",
                boundsTop = 500,
                boundsBottom = 580,
                boundsLeft = 60,
                boundsRight = 600,
                className = "android.widget.EditText",
                isEditable = true,
                isPassword = true,
                isVisibleToUser = true
            )
        )
        assertTrue(ChatScreenContextExtractor.hasAnyVisiblePasswordNode(nodesWithPassword))

        val extracted = ChatScreenContextExtractor.extractChatContext(
            packageName = "com.tencent.mm",
            appName = "微信",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = nodesWithPassword
        )
        assertFalse("Full-screen password node must trigger hard circuit-breaker", extracted.hasContext)
        assertTrue(extracted.messages.isEmpty())
    }

    @Test
    fun topBarSlotPolicy_preservesUndoPriority() {
        val slots = TopBarSlotPolicy.resolveLeftSlots(
            activeTab = KeyboardTabMode.QWERTY,
            isComposing = false,
            hasUndoSnapshot = true,
            hasFreshClipboardBanner = true,
            hasActiveSelection = false
        )
        assertTrue("Undo button must always retain highest priority", slots.showUndoButton)
        assertTrue(slots.showVoicePenPill)
    }

    @Test
    fun v320ArchitectureGuard_keyboardScreenUnder650Lines() {
        val root = resolveProjectRoot()
        val keyboardScreenFile = File(root, "app/src/main/java/com/typefree/ime/ime/KeyboardScreen.kt")
        val lineCount = keyboardScreenFile.readLines().size
        assertTrue(
            "KeyboardScreen.kt must remain <= 650 lines in v3.2.0, actual: $lineCount",
            lineCount <= 650
        )
    }
}
