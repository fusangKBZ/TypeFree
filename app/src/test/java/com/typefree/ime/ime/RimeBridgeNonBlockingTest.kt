package com.typefree.ime.ime

import com.typefree.rime.RimeBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class RimeBridgeNonBlockingTest {

    @Test
    fun interactiveCalls_doNotBlockDuringDeploy_andFlushPendingSchemaAndOptionsAfterDeploy() {
        val bridge = RimeBridge()
        val deployStarted = CountDownLatch(1)
        val releaseDeploy = CountDownLatch(1)
        val appliedSchemas = ArrayList<String>()
        val appliedOptions = ConcurrentHashMap<String, Boolean>()

        bridge.deployHookForTest = { schemaId ->
            deployStarted.countDown()
            assertTrue("Test timed out waiting to release deploy", releaseDeploy.await(5, TimeUnit.SECONDS))
            appliedSchemas.add("deploy:$schemaId")
            true
        }
        bridge.selectSchemaHookForTest = { schemaId ->
            appliedSchemas.add("select:$schemaId")
            true
        }
        bridge.setOptionHookForTest = { opt, value ->
            appliedOptions[opt] = value
        }

        val deployFinished = CountDownLatch(1)
        var deployResult = false
        val worker = thread(name = "test-rime-deploy") {
            deployResult = bridge.deploy("rime_ice")
            deployFinished.countDown()
        }

        assertTrue("Deploy should start promptly", deployStarted.await(2, TimeUnit.SECONDS))
        assertTrue("Bridge should report isDeploying=true while deploying", bridge.isDeploying)

        // Simulate Main Thread / IME calling selectSchema, setOption, getOption, clearComposition while deploy holds nativeLock
        val t0 = System.nanoTime()
        assertFalse(bridge.selectSchema("double_pinyin_flypy_14"))
        bridge.setOption("_incognito", true)
        bridge.setOption("fixed_candidate_order", false)
        assertTrue(bridge.getOption("_incognito"))
        assertFalse(bridge.getOption("fixed_candidate_order"))
        bridge.clearComposition()
        assertFalse(bridge.processKey('a'.code))
        assertTrue(bridge.getContext().candidates.isEmpty())
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

        assertTrue(
            "Interactive RimeBridge calls must never block Main Thread during deploy (elapsed=${elapsedMs}ms)",
            elapsedMs < 80L
        )
        // Pending schema/options have not touched hooks yet because deploy still owns nativeLock
        assertTrue(appliedOptions.isEmpty())

        // Release deploy and wait for completion
        releaseDeploy.countDown()
        assertTrue(deployFinished.await(3, TimeUnit.SECONDS))
        worker.join(2000)

        assertTrue(deployResult)
        assertFalse(bridge.isDeploying)
        assertTrue(bridge.isDeployed)
        assertEquals("double_pinyin_flypy_14", bridge.activeSchemaId)
        assertEquals(listOf("deploy:rime_ice", "select:double_pinyin_flypy_14"), appliedSchemas)
        assertEquals(true, appliedOptions["_incognito"])
        assertEquals(false, appliedOptions["fixed_candidate_order"])
    }
}
