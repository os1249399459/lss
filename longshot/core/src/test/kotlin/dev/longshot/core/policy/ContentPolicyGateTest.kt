package dev.longshot.core.policy

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Policy contract: fail-open, and the three-state distinction.
 *
 * These tests exist because the failure mode that matters is not "the checker
 * said no" — it is "the checker broke and the app stopped working".
 */
class ContentPolicyGateTest {

    private class Throwing(override val name: String = "boom") : ContentPolicy {
        override suspend fun check(page: PolicyPage): PolicyResult =
            throw IllegalStateException("model not loaded: secret user text")
    }

    private class Rejecting(override val name: String = "reject") : ContentPolicy {
        override suspend fun check(page: PolicyPage): PolicyResult =
            PolicyResult.Rejected("thing_found")
    }

    @Test
    fun `throwing policy is logged and does not block`() = runTest {
        val logs = ArrayList<String>()
        val gate = ContentPolicyGate(listOf(NoopContentPolicy(), Throwing()), logs::add)
        val d = gate.evaluate(PolicyPage(sourceCount = 3))

        assertTrue("a broken checker must not block stitching", d.allowed)
        assertEquals(listOf("boom"), d.unavailable)
        assertTrue(logs.any { it.startsWith("policy_unavailable policy=boom") })
        // The exception MESSAGE is not logged: it can carry OCR text.
        assertFalse(logs.any { it.contains("secret user text") })
    }

    @Test
    fun `unavailable alone still allows`() = runTest {
        val gate = ContentPolicyGate(listOf(MissingCheckerPolicy("ocr")), {})
        val d = gate.evaluate(PolicyPage())
        assertTrue(d.allowed)
        assertEquals(listOf("ocr"), d.unavailable)
        assertTrue(d.rejections.isEmpty())
    }

    @Test
    fun `rejection blocks export but is reported`() = runTest {
        val logs = ArrayList<String>()
        val gate = ContentPolicyGate(listOf(NoopContentPolicy(), Rejecting()), logs::add)
        val d = gate.evaluate(PolicyPage())
        assertFalse(d.allowed)
        assertTrue(d.rejections.single().contains("thing_found"))
        assertTrue(logs.any { it.startsWith("policy_rejected policy=reject") })
    }

    @Test
    fun `rejection plus exception is a rejection`() = runTest {
        val gate = ContentPolicyGate(listOf(Throwing(), Rejecting()), {})
        val d = gate.evaluate(PolicyPage())
        assertFalse(d.allowed)
        assertEquals(listOf("boom"), d.unavailable)
    }

    @Test
    fun `empty policy list allows by default`() = runTest {
        val d = ContentPolicyGate(emptyList(), {}).evaluate(PolicyPage())
        assertTrue(d.allowed)
        assertTrue(d.unavailable.isEmpty())
    }

    @Test
    fun `screen budget policy rejects over-limit pages`() = runTest {
        val gate = ContentPolicyGate(listOf(ScreenBudgetPolicy(5)), {})
        assertTrue(gate.evaluate(PolicyPage(sourceCount = 5)).allowed)
        assertFalse(gate.evaluate(PolicyPage(sourceCount = 6)).allowed)
    }

    @Test
    fun `cancellation is not swallowed into unavailable`() = runTest {
        val cancelling = object : ContentPolicy {
            override val name = "cancel"
            override suspend fun check(page: PolicyPage): PolicyResult =
                throw kotlinx.coroutines.CancellationException("cancelled")
        }
        val gate = ContentPolicyGate(listOf(cancelling), {})
        try {
            gate.evaluate(PolicyPage())
            throw AssertionError("CancellationException must propagate")
        } catch (e: kotlinx.coroutines.CancellationException) {
            // expected: a cancelled stitch must stop, not degrade to Unavailable
        }
    }
}
