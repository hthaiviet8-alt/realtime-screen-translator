package com.translator.translator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationFallbackPolicyTest {

    @Test
    fun resolveFailure_returnsMarkedOriginalWhenEnabled() {
        val policy = TranslationFallbackPolicy(initialEnabled = true)

        val failed = policy.resolveFailure("Hello world", isTimeout = false)
        assertNotNull(failed)
        assertEquals("[OCR] Hello world", failed!!.text)
        assertTrue(failed.isFallback)
        assertEquals(TranslationBlockOutcome.FALLBACK_FAILED, failed.outcome)

        val timeout = policy.resolveFailure("Press start", isTimeout = true)
        assertNotNull(timeout)
        assertEquals("[OCR] Press start", timeout!!.text)
        assertTrue(timeout.isFallback)
        assertEquals(TranslationBlockOutcome.FALLBACK_TIMEOUT, timeout.outcome)
    }

    @Test
    fun resolveFailure_returnsNullWhenDisabledInDebugSettings() {
        val policy = TranslationFallbackPolicy(initialEnabled = false)

        assertNull(policy.resolveFailure("Hello world", isTimeout = false))
        assertNull(policy.resolveFailure("Press start", isTimeout = true))
        assertNull(policy.resolveModelUnavailable("Loading..."))
    }

    @Test
    fun resolveModelUnavailable_marksFallbackWhenEnabled() {
        val policy = TranslationFallbackPolicy(initialEnabled = true)

        val content = policy.resolveModelUnavailable("Continue")
        assertNotNull(content)
        assertEquals("[Tải gói] Continue", content!!.text)
        assertTrue(content.isFallback)
        assertEquals(TranslationBlockOutcome.FALLBACK_MODEL_UNAVAILABLE, content.outcome)
    }

    @Test
    fun toggleAndSummary_emitExpectedStructuredLogs() {
        val logs = mutableListOf<Pair<String, String>>()
        val policy = TranslationFallbackPolicy(
            initialEnabled = true,
            logger = { ev, detail -> logs.add(ev to detail) }
        )

        policy.logScanSummary(
            generation = 4L,
            totalBlocks = 5,
            fallbackBlocks = 2,
            failedCount = 1,
            timeoutCount = 1
        )
        assertFalse(policy.toggle("notification_action"))
        assertTrue(policy.toggle("notification_action"))

        assertEquals(3, logs.size)
        assertEquals("fallback_summary", logs[0].first)
        assertTrue(logs[0].second.contains("gen=4"))
        assertTrue(logs[0].second.contains("total=5"))
        assertTrue(logs[0].second.contains("fallback=2"))
        assertTrue(logs[0].second.contains("failed=1"))
        assertTrue(logs[0].second.contains("timeout=1"))
        assertEquals("fallback_setting_changed", logs[1].first)
        assertTrue(logs[1].second.contains("enabled=false"))
        assertTrue(logs[2].second.contains("enabled=true"))
    }
}
