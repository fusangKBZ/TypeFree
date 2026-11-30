package com.typefree.ime.v362

import com.typefree.ime.ime.KeyGestureConfig
import com.typefree.ime.ui.screens.KeyGestureActionKind
import com.typefree.ime.ui.screens.KeyGestureBindingSpec
import com.typefree.ime.ui.screens.KeyGestureConfigCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V362EndToEndAcceptanceTest {

    @Test
    fun `KeyGestureConfig and KeyGestureConfigCodec share 100 percent identical JSON format and delta preserves EN defaults`() {
        val coreDefaultCn = KeyGestureConfig.defaultProfile(isChinese = true, showNumberRow = false)
        val uiDefault = KeyGestureConfigCodec.defaultProfile()

        assertEquals(KeyGestureConfig.toJson(coreDefaultCn), KeyGestureConfigCodec.toJson(uiDefault))

        val editedSwipe = uiDefault.swipeUp.toMutableMap().apply {
            put('q', KeyGestureBindingSpec(KeyGestureActionKind.COMMIT_PAIRED, text = "【", rightText = "】", label = "【】"))
        }
        val deltaJson = KeyGestureConfigCodec.toDeltaJson(uiDefault.copy(swipeUp = editedSwipe))
        assertTrue(deltaJson.contains("\"q\""))
        assertFalse("Delta JSON should not freeze untouched Chinese long-press keys", deltaJson.contains("\"f\""))

        // Overlaying delta JSON onto EN default keeps EN `f -> $` while applying custom `q -> 【】`
        val enRuntimeProfile = KeyGestureConfig.fromJson(
            json = deltaJson,
            fallback = KeyGestureConfig.defaultProfile(isChinese = false, showNumberRow = false)
        )
        assertEquals("【", enRuntimeProfile.resolveSwipeUp('q')?.text)
        assertEquals("】", enRuntimeProfile.resolveSwipeUp('q')?.rightText)
        assertEquals("$", enRuntimeProfile.resolveLongPress('f')?.text)
    }
}
