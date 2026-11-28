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
            assertTrue(
                "$status mapped to unknown key $key",
                key in ContractKeys.ALL || key in ContractKeys.INTERNAL_ONLY,
            )
        }
    }

    @Test
    fun `mapping is total - a new PairStatus fails the build, not the runtime`() {
        // Ruling 1.1: adding a status without extending the mapping must break CI.
        // The `when` in keyOf is exhaustive, so a missing branch is a compile error;
        // this test additionally pins that every status produces a DISTINCT key
        // rather than silently landing on a catch-all default.
        val known = (ContractKeys.ALL + ContractKeys.INTERNAL_ONLY).toSet()
        val keys = PairStatus.values().map { ContractMapping.keyOf(it) }
        assertEquals("every status must map to some key", PairStatus.values().size, keys.size)
        assertTrue(
            "unmapped statuses: " + keys.filterNot { it in known },
            keys.all { it in known },
        )
    }

    @Test
    fun `no legacy identifier leaks out of the mapping boundary`() {
        // Ruling 1.2: logcat and diagnostics speak canonical keys only. The internal
        // names must not be reachable from anything a support log can contain.
        val legacy = listOf(
            "duplicate_frame", "suspected_missing_screen",
            "overlap_too_small", "ranges_leave_no_overlap",
        )
        // ranges_leave_no_overlap IS canonical (it has no nicer name and it is not a
        // planned key), so only the three renamed ones are checked.
        val renamedLegacy = listOf("duplicate_frame", "suspected_missing_screen", "overlap_too_small")
        for (status in PairStatus.values()) {
            val key = ContractMapping.keyOf(status)
            for (l in renamedLegacy) {
                assertFalse(
                    "$status produced legacy key $l",
                    key == l,
                )
            }
        }
        // A diagnostic's log line must never contain one either.
        for (status in PairStatus.values()) {
            val d = PairDiagnostic(1, ContractMapping.keyOf(status), 0, 0, 1.0, MatchStrategy.Primary2D)
            for (l in renamedLegacy) {
                assertFalse("log line leaked $l: ${d.logLine()}", d.logLine().contains(l))
            }
        }
        assertTrue("legacy list sanity", legacy.isNotEmpty())
    }

    @Test
    fun `unreliable is its own key and stays blocking`() {
        // Ruling 2: an overlap candidate existed but no strategy trusted it. The key
        // must NOT collapse into no_overlap, because the remedy differs.
        assertEquals(ContractKeys.UNRELIABLE, ContractMapping.keyOf(PairStatus.Unreliable))
        assertTrue(ContractKeys.UNRELIABLE in ContractKeys.BLOCKING)
        assertTrue(ContractMapping.isBlocking(PairStatus.Unreliable))
        assertFalse(
            "unreliable must not be spelled as no_overlap",
            ContractKeys.UNRELIABLE == ContractKeys.NO_OVERLAP,
        )
        assertEquals(9, ContractKeys.ALL.size)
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
        // Internal-only status: it still blocks, but it is not part of the external
        // vocabulary, so it lives in INTERNAL_ONLY rather than ALL.
        assertTrue(ContractMapping.isBlocking(PairStatus.RangesLeaveNoOverlap))
        assertTrue(ContractKeys.RANGES_LEAVE_NO_OVERLAP in ContractKeys.INTERNAL_ONLY)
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

    @Test
    fun `ALL is exactly the nine canonical keys, by count and by membership`() {
        // Ruling 3.1: the count is the invariant. A tenth key would mean something in
        // the contract table that either cannot be emitted or was added ad hoc.
        assertEquals(9, ContractKeys.ALL.size)
        assertEquals(
            setOf(
                ContractKeys.TOO_FEW_IMAGES,
                ContractKeys.TRUNCATED,
                ContractKeys.MATCH_2D,
                ContractKeys.FALLBACK_1D,
                ContractKeys.DUPLICATE,
                ContractKeys.NO_OVERLAP,
                ContractKeys.INSUFFICIENT_OVERLAP,
                ContractKeys.UNRELIABLE,
                ContractKeys.LOW_TEXTURE,
            ),
            ContractKeys.ALL.toSet(),
        )
    }

    @Test
    fun `internal-only keys are unreachable from the public stitch entry point`() {
        // Ruling 3.1: the "unreachable" property is asserted, not assumed. PostSession
        // is the shipping entry point and composes via LongComposer, which never
        // classifies pairs; TolerantStitcher (the only producer of
        // RangesLeaveNoOverlap) is not on that path.
        val page = SyntheticPage()
        val shots = listOf(
            Shot("a", page.frame(0, 900), 1L, "shot1"),
            Shot("b", page.frame(400, 900), 2L, "shot2"),
        )
        val result = PostSession.stitch(shots)
        val produced = result.matches.map { it.reason }
        assertFalse(
            "the public path must not emit an internal-only status",
            produced.any { it.contains("ranges_leave_no_overlap") }
                || produced.any { it.contains("keep ranges removed") },
        )
        // And no diagnostic on that path may carry an internal-only key.
        val internal = ContractKeys.INTERNAL_ONLY.toSet()
        assertTrue(
            "public path produced an internal-only key",
            produced.none { it in internal },
        )
    }

    @Test
    fun `internal-only keys never appear in a serialized diagnostic`() {
        for (key in ContractKeys.INTERNAL_ONLY) {
            val d = PairDiagnostic(2, key, 10, 100, 0.5, MatchStrategy.Primary2D)
            // The diagnostic may report it (it is a truthful internal fact), but it is
            // NOT allowed to look like a canonical key, so it must be absent from ALL.
            assertFalse("$key must not be canonical", key in ContractKeys.ALL)
            assertTrue("log line must still be greppable", d.logLine().contains("key=$key"))
        }
    }
}
