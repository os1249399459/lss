// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core.policy

/**
 * Outcome of a local content check.
 *
 * Three states, not two. Rejected means the checker looked and said no;
 * Unavailable means it could not form an opinion (checker not bundled, model
 * missing, checker threw). Collapsing Unavailable into Rejected is what turns a
 * debug session into a blocked UI, which is the exact failure this interface
 * exists to prevent.
 */
sealed class PolicyResult {
    data object Allowed : PolicyResult()
    data class Rejected(val reason: String) : PolicyResult()
    data class Unavailable(val error: String) : PolicyResult()
}

/** Text, not pixels: policies see what a page says, never the screenshot. */
data class PolicyPage(
    val text: List<String> = emptyList(),
    val sourceCount: Int = 0,
    val truncated: Boolean = false,
)

/**
 * Local content check. Implementations MUST NOT perform network I/O, and MUST
 * NOT throw for expected failures — return [PolicyResult.Unavailable] instead.
 * The gate catches throws anyway, so a policy that does throw degrades to
 * Unavailable rather than killing the run.
 */
interface ContentPolicy {
    val name: String
    suspend fun check(page: PolicyPage): PolicyResult
}

/** What the gate decided, and why. */
data class PolicyDecision(
    val allowed: Boolean,
    val results: List<Pair<String, PolicyResult>>,
) {
    val unavailable: List<String>
        get() = results.filter { it.second is PolicyResult.Unavailable }.map { it.first }

    val rejections: List<String>
        get() = results.filter { it.second is PolicyResult.Rejected }
            .map { it.first to (it.second as PolicyResult.Rejected).reason }
            .map { "${it.first}: ${it.second}" }
}

/**
 * Runs the configured policies and applies the fail-open rule.
 *
 * Order of rules:
 * 1. Any Rejected -> not allowed. A rejection still does not stop stitching;
 *    it only blocks export until the user overrides.
 * 2. A throw from any policy -> logged as `policy_unavailable` with the
 *    exception CLASS ONLY (messages can echo OCR text) and skipped.
 * 3. No rejection + at least one Unavailable -> allowed, and [PolicyDecision.unavailable]
 *    is non-empty so the UI can say the check did not run.
 *
 * @param onLog structured logger; the app passes a logcat writer with tag `StitchApp`.
 */
class ContentPolicyGate(
    private val policies: List<ContentPolicy>,
    private val onLog: (String) -> Unit = {},
) {
    suspend fun evaluate(page: PolicyPage): PolicyDecision {
        val results = ArrayList<Pair<String, PolicyResult>>(policies.size)
        for (policy in policies) {
            val outcome = try {
                policy.check(page)
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                // Class name only: a policy exception can carry OCR text.
                PolicyResult.Unavailable(t.javaClass.simpleName)
            }
            when (outcome) {
                is PolicyResult.Unavailable ->
                    onLog("policy_unavailable policy=${policy.name} error=${outcome.error}")
                is PolicyResult.Rejected ->
                    onLog("policy_rejected policy=${policy.name} reason=${outcome.reason}")
                PolicyResult.Allowed -> Unit
            }
            results.add(policy.name to outcome)
        }
        val rejected = results.any { it.second is PolicyResult.Rejected }
        return PolicyDecision(allowed = !rejected, results = results)
    }
}

/** Ships by default so a build with no checker still stitches and previews. */
class NoopContentPolicy(override val name: String = "noop") : ContentPolicy {
    override suspend fun check(page: PolicyPage): PolicyResult = PolicyResult.Allowed
}

/**
 * A checker that is not installed in this build.
 *
 * Unavailable, not Rejected: the honest answer is "no opinion", and the gate
 * turns it into a logged, non-blocking warning.
 */
class MissingCheckerPolicy(
    override val name: String,
    private val why: String = "checker_not_bundled",
) : ContentPolicy {
    override suspend fun check(page: PolicyPage): PolicyResult = PolicyResult.Unavailable(why)
}

/**
 * Resource guard behind the same interface: a page built from more screens than
 * allowed is rejected. Not moderation — it exists so the reject path is
 * exercised by real code and not only by tests.
 */
class ScreenBudgetPolicy(private val maxScreens: Int = 5) : ContentPolicy {
    override val name: String = "screen_budget"
    override suspend fun check(page: PolicyPage): PolicyResult =
        if (page.sourceCount > maxScreens) {
            PolicyResult.Rejected("screen_budget_exceeded(${page.sourceCount}>$maxScreens)")
        } else {
            PolicyResult.Allowed
        }
}
