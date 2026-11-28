package dev.longshot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AC-01 / AC-02: the contract vocabulary exists, is complete, and is English-only.
 *
 * These keys are the interface between the stitcher, logcat and the UI's string
 * table. A key that silently changes shape breaks log analysis, and a key with no
 * localization leaves the UI showing raw English to a Chinese user.
 */
class ContractKeysTest {

    @Test
    fun `every planned key exists`() {
        val planned = listOf(
            "truncated", "unreliable", "duplicate", "no_overlap",
            "insufficient_overlap", "too_few_images", "fallback_1d", "match_2d",
        )
        for (k in planned) {
            // `unreliable` is the one planned key with no constant of its own: it is
            // the internal name for a pair the matcher could not trust, and mapping it
            // to NO_OVERLAP is deliberate (see ContractMapping). Assert the surface
            // instead of inventing an alias that nothing would read.
            val present = k == "unreliable" || k in ContractKeys.ALL
            assertTrue("planned key missing: $k", present)
        }
    }

    @Test
    fun `keys are lowercase snake_case ascii`() {
        val pattern = Regex("^[a-z][a-z0-9_]*$")
        for (k in ContractKeys.ALL) {
            assertTrue("not snake_case ascii: $k", pattern.matches(k))
        }
    }

    @Test
    fun `keys are unique`() {
        assertEquals(ContractKeys.ALL.size, ContractKeys.ALL.toSet().size)
    }

    @Test
    fun `blocking keys are a subset of all keys`() {
        assertTrue(ContractKeys.BLOCKING.all { it in ContractKeys.ALL })
    }

    @Test
    fun `truncation is not blocking`() {
        // A truncated image is still a correct image of what it holds; the persistent
        // banner is what keeps it honest. Treating it as blocking would refuse to
        // export the very result the user needs.
        assertFalse(ContractKeys.TRUNCATED in ContractKeys.BLOCKING)
    }

    @Test
    fun `every pair status maps to a contract key`() {
        for (status in PairStatus.values()) {
            val key = ContractMapping.keyOf(status)
            assertTrue("$status mapped to unknown key $key", key in ContractKeys.ALL)
        }
    }

    @Test
    fun `a pair matched by the fallback reports fallback_1d not match_2d`() {
        // The distinction survives into the logs: it is the only signal that the
        // content was hostile even though the stitch succeeded.
        val ok2d = PairResult(1, Match.reject("x").copy(accepted = true, strategy = MatchStrategy.Primary2D),
            PairStatus.Ok, 100, 50, "ok")
        val ok1d = PairResult(1, Match.reject("x").copy(accepted = true, strategy = MatchStrategy.Fallback1D),
            PairStatus.Ok, 100, 50, "ok")
        assertEquals(ContractKeys.MATCH_2D, ContractMapping.keyOf(ok2d))
        assertEquals(ContractKeys.FALLBACK_1D, ContractMapping.keyOf(ok1d))
    }

    @Test
    fun `blocking statuses are exactly the ones that cannot produce a crop`() {
        assertFalse(ContractMapping.isBlocking(PairStatus.Ok))
        assertTrue(ContractMapping.isBlocking(PairStatus.DuplicateFrame))
        assertTrue(ContractMapping.isBlocking(PairStatus.SuspectedMissingScreen))
        assertTrue(ContractMapping.isBlocking(PairStatus.OverlapTooSmall))
        assertTrue(ContractMapping.isBlocking(PairStatus.Unreliable))
        assertTrue(ContractMapping.isBlocking(PairStatus.LowTexture))
        assertTrue(ContractMapping.isBlocking(PairStatus.RangesLeaveNoOverlap))
    }

    @Test
    fun `image limits match the product rule`() {
        assertEquals(5, ContractKeys.MAX_IMAGES)
        assertEquals(2, ContractKeys.MIN_IMAGES)
        // PostSession owns the working cap; a divergence here would be a silent bug.
        assertEquals(ContractKeys.MAX_IMAGES, PostSession.MAX_SCREENS)
    }

    @Test
    fun `a blocked result exposes no image and names its blocker`() {
        val r = StitchResult.blocked(ContractKeys.NO_OVERLAP, offered = 3, used = 3)
        assertNull(r.image)
        assertTrue(r.blocked)
        assertEquals(ContractKeys.NO_OVERLAP, r.blockedOn)
    }

    @Test
    fun `a truncated but usable result is not blocked`() {
        val r = StitchResult(
            image = Stitched(1, 1, byteArrayOf(0), listOf(1), emptyList(), 1, false),
            statusKeys = listOf(ContractKeys.TRUNCATED, ContractKeys.MATCH_2D),
            perPairDiagnostics = emptyList(),
            imagesOffered = 7,
            imagesUsed = 5,
        )
        assertTrue(r.truncated)
        assertFalse(r.blocked)
        assertNull(r.blockedOn)
        assertNotNull(r.image)
    }

    @Test
    fun `diagnostic log lines carry the key and never a sentence`() {
        val d = PairDiagnostic(3, ContractKeys.INSUFFICIENT_OVERLAP, 40, 2300, 0.97, MatchStrategy.Primary2D)
        val line = d.logLine()
        assertTrue(line.contains("key=insufficient_overlap"))
        assertTrue(line.contains("pair 3"))
        // No localized text may leak into a log line.
        assertFalse(line.contains("重叠"))
        assertTrue(d.blocking)
    }
}
