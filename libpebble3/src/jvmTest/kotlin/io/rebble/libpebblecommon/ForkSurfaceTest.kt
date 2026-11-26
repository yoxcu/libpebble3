package io.rebble.libpebblecommon

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * stoandl: the fork adds no public API. jvmMain and nonJvmMain are fork-owned, and everything declared there
 * is `internal` (or private); the one exception is `public actual`, the actual of an upstream public expect
 * (AppContext, PhoneNetworkMonitor, ...), which must keep its expect's visibility. explicitApi() already
 * forces a modifier on every declaration, so a written `public ` is the only way one becomes public.
 *
 * [MOVED_UPSTREAM_PUBLIC] names the upstream public declarations the fork only moved into these source sets;
 * they keep upstream's visibility (other upstream modules use them). Each entry must still be found, so the
 * list can't go stale.
 *
 * The scan ignores comments, string and char literals. Gradle runs jvmTest in the project directory
 * (libpebble3/libpebble3); `-Dlibpebble3.projectDir=` overrides it.
 */
internal class ForkSurfaceTest {

    @Test
    fun forkSourcesDeclareNoPublicApiButPublicActuals() {
        val src = File(System.getProperty("libpebble3.projectDir") ?: ".", "src")
        val jvmMain = File(src, "jvmMain")
        assertTrue(jvmMain.isDirectory, "jvmMain not found at ${jvmMain.absolutePath}")
        val files = listOf(jvmMain, File(src, "nonJvmMain"))
            .filter { it.isDirectory }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .sortedBy { it.path }
        assertTrue(files.isNotEmpty(), "no Kotlin sources under ${jvmMain.absolutePath}")

        val allowed = MOVED_UPSTREAM_PUBLIC.toMutableSet()
        val violations = files.flatMap { file ->
            val path = file.relativeTo(src).invariantSeparatorsPath
            publicDeclarations(file.readText()).filterNot { (_, text) ->
                allowed.firstOrNull { (p, decl) -> p == path && text.startsWith(decl) }
                    ?.also { allowed.remove(it) } != null
            }.map { (line, text) -> "$path:$line: $text" }
        }
        assertTrue(allowed.isEmpty(), "MOVED_UPSTREAM_PUBLIC entries not found (stale?): $allowed")
        if (violations.isNotEmpty()) {
            fail(
                "fork code in jvmMain/nonJvmMain must be internal (only `public actual` of a public expect " +
                    "is allowed):\n" + violations.joinToString("\n")
            )
        }
    }

    @Test
    fun scannerSeesOnlyCode() {
        val code = """
            // public class InLineComment
            /* public class InBlock /* public nested */ still comment */
            /** KDoc: public API */
            internal val s = "public class InString ${'$'}{ "public nested" } and \" public"
            internal val raw = ${"\"\"\""}public raw ${'$'}{"x"} public${"\"\"\""}
            internal val c = '"'
            public actual class Allowed internal constructor()
            public  actual fun alsoAllowed() {}
            public fun leaked() {}
            @Suppress("x") public val leakedToo = 1
        """.trimIndent()
        val found = publicDeclarations(code).map { it.first }
        assertEquals(listOf(9, 10), found)
    }

    private companion object {
        // Possessive `\s++`: a plain `\s+` would backtrack one space short of `public  actual` and match.
        private val PUBLIC_NOT_ACTUAL = Regex("""\bpublic\s++(?!actual\b)""")

        /**
         * (path under src, declaration prefix) of upstream public declarations the fork moved here unchanged.
         * SpeexAudioFrameDecoder: upstream commonMain, moved to nonJvmMain because its codec library has no jvm
         * variant (DESIGN 3.2); upstream's `pebble` module binds it (watchModule.kt), so it stays public.
         */
        private val MOVED_UPSTREAM_PUBLIC = setOf(
            "nonJvmMain/kotlin/io/rebble/libpebblecommon/voice/SpeexAudioFrameDecoder.kt" to
                "public class SpeexAudioFrameDecoder ",
        )

        /** (1-based line, source line) for each `public ` modifier that isn't `public actual`. */
        fun publicDeclarations(source: String): List<Pair<Int, String>> {
            val code = blankCommentsAndLiterals(source)
            val lines = source.lines()
            return PUBLIC_NOT_ACTUAL.findAll(code).map { m ->
                val line = code.substring(0, m.range.first).count { it == '\n' } + 1
                line to lines[line - 1].trim()
            }.toList()
        }

        /**
         * The source with comments and string/char literal contents replaced by spaces (newlines kept, so
         * offsets and line numbers still match). Handles nested block comments, raw strings and `${...}`
         * templates (whose code may hold further strings).
         */
        fun blankCommentsAndLiterals(s: String): String {
            val out = StringBuilder(s)
            fun blank(i: Int) {
                if (out[i] != '\n') out[i] = ' '
            }

            // Mode stack: CODE frames carry the brace depth that ends a `${` template.
            val stack = ArrayDeque<IntArray>() // [mode, depth]
            val code = 0
            val str = 1
            val raw = 2
            stack.addLast(intArrayOf(code, 0))
            var i = 0
            while (i < s.length) {
                val top = stack.last()
                val c = s[i]
                val next = if (i + 1 < s.length) s[i + 1] else '\u0000'
                when (top[0]) {
                    code -> when {
                        c == '/' && next == '/' -> {
                            while (i < s.length && s[i] != '\n') blank(i++)
                            continue
                        }
                        c == '/' && next == '*' -> {
                            var depth = 0
                            while (i < s.length) {
                                if (s.startsWith("/*", i)) {
                                    depth++; blank(i); blank(i + 1); i += 2
                                } else if (s.startsWith("*/", i)) {
                                    depth--; blank(i); blank(i + 1); i += 2
                                    if (depth == 0) break
                                } else blank(i++)
                            }
                            continue
                        }
                        s.startsWith("\"\"\"", i) -> {
                            stack.addLast(intArrayOf(raw, 0)); i += 3; continue
                        }
                        c == '"' -> {
                            stack.addLast(intArrayOf(str, 0)); i++; continue
                        }
                        c == '\'' -> {
                            // char literal: '\x', '\uXXXX' or 'x'
                            var j = i + 1
                            if (j < s.length && s[j] == '\\') j += 2
                            while (j < s.length && s[j] != '\'' && s[j] != '\n') j++
                            for (k in i + 1 until minOf(j, s.length)) blank(k)
                            i = j + 1
                            continue
                        }
                        c == '{' -> top[1]++
                        c == '}' -> {
                            if (top[1] == 0 && stack.size > 1) {
                                stack.removeLast() // end of a ${...} template, back in its string
                                i++
                                continue
                            }
                            top[1]--
                        }
                    }

                    str -> when {
                        c == '\\' -> {
                            blank(i); if (i + 1 < s.length) blank(i + 1); i += 2; continue
                        }
                        c == '"' -> {
                            stack.removeLast(); i++; continue
                        }
                        c == '$' && next == '{' -> {
                            stack.addLast(intArrayOf(code, 0)); i += 2; continue
                        }
                        else -> blank(i)
                    }

                    raw -> when {
                        s.startsWith("\"\"\"", i) -> {
                            // a raw string ends at the last quote of a run of three or more
                            var j = i
                            while (j < s.length && s[j] == '"') j++
                            for (k in i until j - 3) blank(k)
                            stack.removeLast(); i = j; continue
                        }
                        c == '$' && next == '{' -> {
                            stack.addLast(intArrayOf(code, 0)); i += 2; continue
                        }
                        else -> blank(i)
                    }
                }
                i++
            }
            return out.toString()
        }
    }
}
