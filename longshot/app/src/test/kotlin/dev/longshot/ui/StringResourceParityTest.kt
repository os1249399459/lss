package dev.longshot.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8.4: the two string files must stay in lockstep.
 *
 * This reads the XML directly instead of going through Android, so it runs on CI
 * with no device and catches the two ways i18n silently breaks:
 *  - a key added to one language and forgotten in the other (falls back silently,
 *    so the user sees English inside a Chinese UI);
 *  - a placeholder present in one and missing in the other (`%1$d` dropped, or
 *    written `%d` so positional formatting scrambles).
 */
class StringResourceParityTest {

    private val en = parse("src/main/res/values/strings.xml")
    private val zh = parse("src/main/res/values-zh-rCN/strings.xml")

    private fun resolve(path: String): File {
        // Gradle runs unit tests with the module dir as CWD; fall back to the repo
        // layout so the test also works when invoked from the repo root.
        val direct = File(path)
        if (direct.exists()) return direct
        return File("longshot/app/$path")
    }

    private fun parse(path: String): Map<String, String> {
        val file = resolve(path)
        assertTrue("missing $path (looked in ${file.absolutePath})", file.exists())
        val text = file.readText()
        // Minimal, dependency-free extraction: name="..." then the element body.
        val out = LinkedHashMap<String, String>()
        val re = Regex("""<string\s+name="([^"]+)"\s*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
        for (m in re.findAll(text)) out[m.groupValues[1]] = m.groupValues[2]
        return out
    }

    private fun placeholders(s: String): List<String> =
        Regex("""%\d+\$[sd]""").findAll(s).map { it.value }.sorted().toList()

    @Test
    fun `both languages define the same keys`() {
        assertEquals("keys only in English", emptySet<String>(), en.keys - zh.keys)
        assertEquals("keys only in Chinese", emptySet<String>(), zh.keys - en.keys)
    }

    @Test
    fun `every placeholder matches between languages`() {
        val mismatched = en.keys.filter { placeholders(en.getValue(it)) != placeholders(zh.getValue(it)) }
            .map { "$it: en=${placeholders(en.getValue(it))} zh=${placeholders(zh.getValue(it))}" }
        assertEquals("placeholder mismatches", emptyList<String>(), mismatched)
    }

    @Test
    fun `app name is translated`() {
        assertEquals("LongShot", en["app_name"])
        assertEquals("长截图", zh["app_name"])
    }

    @Test
    fun `the truncation notice keeps both numbers and both languages`() {
        // Acceptance pins this sentence's meaning, so its shape is asserted.
        assertTrue(en.getValue("truncation_notice").contains("%1\$d"))
        assertTrue(en.getValue("truncation_notice").contains("%2\$d"))
        assertTrue(zh.getValue("truncation_notice").contains("%1\$d"))
        assertTrue(zh.getValue("truncation_notice").contains("%2\$d"))
        assertTrue(zh.getValue("truncation_notice").contains("已截断"))
    }

    @Test
    fun `the missing-screen reason differs from the blurry reason in both languages`() {
        // P8.3 requires the two failures to be distinguishable; a translation that
        // collapsed them would undo that.
        assertTrue(en.getValue("seam_reason_missing_screen") !=
            en.getValue("seam_reason_unreliable"))
        assertTrue(zh.getValue("seam_reason_missing_screen") !=
            zh.getValue("seam_reason_unreliable"))
        assertTrue(zh.getValue("seam_reason_missing_screen").contains("漏截"))
        assertTrue(zh.getValue("seam_reason_unreliable").contains("模糊"))
    }

    @Test
    fun `the truncation sentence formats correctly in both languages`() {
        // The acceptance list pins these two sentences, so they are formatted exactly
        // as Android would and compared verbatim.
        assertEquals(
            "Truncated at 5 screens. 1 picked screenshot(s) were not used.",
            String.format(en.getValue("truncation_notice"), 5, 1),
        )
        assertEquals(
            "已截断至5屏。有1张选中的截图未被使用。",
            String.format(zh.getValue("truncation_notice"), 5, 1),
        )
    }

    @Test
    fun `the seam dialog formats in Chinese without leaking placeholders`() {
        // XML stores the newline as the two characters \ and n; Android converts it
        // at render time, so the test does the same before comparing.
        val template = zh.getValue("seam_error_message").replace("\\n", "\n")
        val out = String.format(template, 1, 2, zh.getValue("seam_reason_missing_screen"))
        assertEquals(
            "第 1 屏与第 2 屏之间拼接失败。\n未找到重叠区域，您可能漏截了一屏。\n请重新截图或调整裁剪范围。",
            out,
        )
        assertTrue("no % may survive formatting", !out.contains("%"))
    }

    @Test
    fun `the complex-seam sentence is verbatim in both languages`() {
        // P8.5.1 pins this text, so a translation "improvement" must fail the build.
        assertEquals(
            "Failed to find overlap. This often happens with screenshots of images or " +
                "complex replies. Please re-capture ensuring consecutive screens have " +
                "enough identical content.",
            en.getValue("seam_reason_complex"),
        )
        assertEquals(
            "无法找到重叠区域。这通常发生在截取包含嵌套图片或复杂引用的回复时。" +
                "请确保连续截图之间有足够的相同内容并重新截取。",
            zh.getValue("seam_reason_complex"),
        )
        // A single-button dialog needs this label in both languages.
        assertEquals("OK", en.getValue("action_ok"))
        assertEquals("确定", zh.getValue("action_ok"))
        // Export blocked by an unresolved seam must not reuse the policy wording: the
        // user was being told to look at the wrong cause.
        assertTrue(en.getValue("export_blocked_seam") != en.getValue("export_blocked"))
        assertTrue(zh.getValue("export_blocked_seam") != zh.getValue("export_blocked"))
    }

    @Test
    fun `Chinese strings carry no untranslated English sentences`() {
        // Short tokens that are legitimately identical (PNG, LongShot, Picture paths)
        // are allowed; a long run of ASCII words inside a zh string is a miss.
        val allowed = setOf("app_name", "tile_label", "export_png")
        val offenders = zh.filterKeys { it !in allowed }
            .filterValues { Regex("""[A-Za-z]{4,}(\s+[A-Za-z]{4,}){2,}""").containsMatchIn(it) }
            .keys
        assertEquals("untranslated zh entries", emptySet<String>(), offenders)
    }
}
