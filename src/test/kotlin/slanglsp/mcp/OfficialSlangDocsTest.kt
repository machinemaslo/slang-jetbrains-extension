package slanglsp.mcp

import java.io.IOException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import slanglsp.mcp.LinkedDocs.releaseTag
import slanglsp.mcp.LinkedDocs.sources

internal class OfficialSlangDocsTest {
    @Test
    fun interruptedLookupStopsWaitingWithoutCancellingTheSharedDownload() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        val url = "https://raw.githubusercontent.com/shader-slang/slang/master/docs/faq.md"
        val downloads = OfficialSlangDocs.Downloads({
            requests.incrementAndGet()
            started.countDown()
            check(release.await(15, SECONDS))
            "A page shared by both lookups."
        })
        val first = FutureTask { downloads.fetch(url) }
        val second = FutureTask { downloads.fetch(url) }
        val caller = Thread.ofVirtual().start(first)
        try {
            Assertions.assertTrue(started.await(5, SECONDS))
            val survivor = Thread.ofVirtual().start(second)
            val deadline = System.nanoTime() + SECONDS.toNanos(5)
            while (survivor.state != Thread.State.WAITING && System.nanoTime() - deadline < 0) {
                Thread.sleep(1)
            }
            Assertions.assertEquals(Thread.State.WAITING, survivor.state)

            caller.interrupt()
            val failure = Assertions.assertThrows(ExecutionException::class.java) { first.get(5, SECONDS) }
            Assertions.assertInstanceOf(InterruptedException::class.java, failure.cause)
            Assertions.assertFalse(second.isDone)
        } finally {
            release.countDown()
        }
        Assertions.assertEquals("A page shared by both lookups.", second.get(5, SECONDS))
        Assertions.assertEquals(1, requests.get())
    }

    @Test
    fun staleCorpusRefreshFailureWaitsBeforeRetryingAndColdFailuresDoNot() {
        var now = 0L
        var reference = "## Old guide\nOriginal content."
        var fail = true
        val requests = mutableListOf<String>()
        val downloads = OfficialSlangDocs.Downloads({ url ->
            requests.add(url)
            if (fail) throw IOException("offline")
            if (url == OfficialSlangDocs.REFERENCE) reference else ""
        }, { now })

        Assertions.assertThrows(IOException::class.java) { downloads.corpus() }
        fail = false
        val original = downloads.corpus()
        Assertions.assertEquals(3, requests.size)

        now += Duration.ofHours(12).toNanos()
        fail = true
        Assertions.assertSame(original, downloads.corpus())
        Assertions.assertEquals(4, requests.size)

        now += Duration.ofSeconds(59).toNanos()
        fail = false
        reference = "## New guide\nNew content."
        Assertions.assertSame(original, downloads.corpus())
        Assertions.assertEquals(4, requests.size)

        now += Duration.ofSeconds(1).toNanos()
        Assertions.assertEquals("New guide", downloads.corpus().entries.single().heading)
        Assertions.assertEquals(6, requests.size)
    }

    @Test
    fun findsRelevantCitedExcerptsWithoutReturningTheWholeReference() {
        val content =
            OfficialSlangDocs.parse(
                """
                # Slang Language Documentation

                ## Automatic Differentiation
                Unrelated section.

                ## Generics
                ### Generic Value Parameters
                A parameter declared with `let` takes a value known at specialization time.

                ```slang
                #define COUNT 4
                void run<let N : int>() {}
                ```
                
                """
                    .trimIndent(),
                """
                - [Generics](https://docs.shader-slang.org/generics): Generic value parameters and constraints.
                
                """
                    .trimIndent())
        val result: String = OfficialSlangDocs.search(content, "generic value parameters")
        Assertions.assertTrue(result.contains(OfficialSlangDocs.REFERENCE), result)
        Assertions.assertTrue(result.contains("https://docs.shader-slang.org/generics"), result)
        Assertions.assertTrue(result.contains("run<let N : int>"), result)
        Assertions.assertFalse(result.contains("Unrelated section"), result)
    }

    @Test
    fun capsLongMatchesAndPointsUnmatchedQueriesAtTheOfficialIndex() {
        val content = OfficialSlangDocs.parse("## Generics\n" + "generic ".repeat(500), "")
        Assertions.assertTrue(OfficialSlangDocs.search(content, "generics").length < 1000)
        Assertions.assertTrue(OfficialSlangDocs.search(content, "no-such-intrinsic").contains(OfficialSlangDocs.INDEX))
    }

    @Test
    fun parsesMixedLineEndingsAndKeepsTheFirstEntryForAnIndexUrl() {
        val reference = "## First\r\nIntroduction.\r```slang\u0085# not a heading\u2028```\u2029" +
            "## Second\u000bDetails.\u000c"
        val index = "- [First topic](https://shader-slang.org/first) : First description.\r\n" +
            "- [Ignored alias](https://shader-slang.org/first)\u2028" +
            "- [Third topic](https://shader-slang.org/third): Third description.\r"

        val entries = OfficialSlangDocs.parse(reference, index).entries
        Assertions.assertEquals(listOf("First", "Second", "First topic", "Third topic"), entries.map { it.heading })
        Assertions.assertEquals("Introduction.\n```slang\n# not a heading\n```", entries.first().excerpt)
        Assertions.assertEquals("First description.", entries[2].excerpt)
    }

    @Test
    fun preservesTheExcerptLimitAtParagraphBoundaries() {
        for (length in 698..700) {
            val paragraph = "needle " + "x".repeat(length - 7)
            val corpus = OfficialSlangDocs.parse("## Guide\n$paragraph\n\nTrailing paragraph.", "")
            Assertions.assertTrue(OfficialSlangDocs.search(corpus, "needle").endsWith("$paragraph…"))
        }

        val paragraph = "needle " + "x".repeat(693)
        val corpus = OfficialSlangDocs.parse("## Guide\nOpening paragraph.\n\n$paragraph", "")
        Assertions.assertTrue(OfficialSlangDocs.search(corpus, "needle").endsWith("…\n$paragraph"))
    }

    @Test
    fun searchesTheSameCorpusWithDifferentCaseAndParagraphMatches() {
        val filler = "More details follow. ".repeat(45)
        val corpus = OfficialSlangDocs.parse(
            "## Instructions\n\nIntroduction. $filler\n\n" +
                "Wave operations use cross lanes. $filler\n\nTexture instructions can gather samples.",
            "",
        )
        val wave = OfficialSlangDocs.search(corpus, "CROSS LANES")
        val texture = OfficialSlangDocs.search(corpus, "texture gather")
        Assertions.assertTrue(wave.contains("…\nWave operations"), wave)
        Assertions.assertTrue(texture.contains("…\nTexture instructions"), texture)
        Assertions.assertEquals(wave, OfficialSlangDocs.search(corpus, "cross lanes"))
    }

    @Test
    @Throws(Exception::class)
    fun followsRankedGuideAndPrefersTheRequestedRelease() {
        val corpus =
            OfficialSlangDocs.parse(
                "## Generics\nAn upstream overview.",
                """
                - [Interfaces and Generics](https://shader-slang.com/slang/user-guide/interfaces-generics): Generic constraints.
                - [Unrelated](https://github.com/shader-slang/slang/tree/master/examples/triangle): Triangle.
                
                """
                    .trimIndent())
        val requests = ArrayList<String?>()
        val result: String =
            OfficialSlangDocs.search(corpus, "generic constraints", releaseTag("2026.22")) { url: String? ->
                requests.add(url)
                """
                    ---
                    layout: user-guide
                    ---
                    A generic constraint limits the types you can pass.
                    
                    """
                    .trimIndent()
            }
        Assertions.assertEquals(
            mutableListOf<String?>(
                "https://raw.githubusercontent.com/shader-slang/slang/v2026.22/docs/user-guide/06-interfaces-generics.md"),
            requests)
        Assertions.assertTrue(result.contains("[SDK v2026.22]"), result)
        Assertions.assertTrue(result.contains("limits the types"), result)
        Assertions.assertFalse(result.contains("layout: user-guide"), result)
    }

    @Test
    @Throws(Exception::class)
    fun fallsBackToUpstreamThenPreservesTheIndexWhenNeitherPageIsAvailable() {
        val corpus =
            OfficialSlangDocs.parse(
                "",
                """
                - [Hello World Compute](https://github.com/shader-slang/slang/tree/master/examples/hello-world): Minimal compute example.
                
                """
                    .trimIndent())
        val result: String =
            OfficialSlangDocs.search(corpus, "hello world", "v2026.22") { url ->
                if (url.contains("/v2026.22/")) {
                    throw IOException("not found")
                }
                "A runnable Slang example."
            }
        Assertions.assertTrue(
            result.contains("[upstream]") && result.contains("/master/examples/hello-world/README.md"), result)
        val offline: String =
            OfficialSlangDocs.search(corpus, "hello world", "v2026.22") {
                throw IOException("unavailable")
            }
        Assertions.assertTrue(offline.contains("Minimal compute example."), offline)
    }

    @Test
    @Throws(Exception::class)
    fun retrievesExactIntrinsicFromThePublishedIndexAndIgnoresPageNavigation() {
        val requests = ArrayList<String?>()
        val result: String =
            OfficialSlangDocs.search(OfficialSlangDocs.parse("", ""), "Saturate", null) { url: String? ->
                requests.add(url)
                if (url!!.endsWith("index.html")) {
                    """
                    <a href="../saturate.html">Wrong path</a>
                    <a href="saturate.html">saturate</a>
                    
                    """
                        .trimIndent()
                } else {
                    """
                    <nav>Unrelated navigation</nav>
                    <article role="main"><h1>saturate</h1><pre>float saturate(float x);</pre>
                    <p>Clamps x to [0, 1].</p></article>
                    
                    """
                        .trimIndent()
                }
            }
        Assertions.assertEquals(2, requests.size)
        Assertions.assertTrue(requests.last()!!.endsWith("/global-decls/saturate.html"), requests.toString())
        Assertions.assertTrue(result.contains("float saturate(float x);"), result)
        Assertions.assertFalse(result.contains("Unrelated navigation"), result)
    }

    @Test
    fun reusesTheParsedIntrinsicIndexUntilThePageExpires() {
        var now = 0L
        var index = """
            <a href="../saturate.html">outside the index</a>
            <a href="SaTuRaTe.html">first spelling</a>
            <a href="saturate.html">duplicate spelling</a>
            <a href="sub/dot.html">not a direct child</a>
        """.trimIndent()
        val requests = mutableListOf<String>()
        val downloads = OfficialSlangDocs.Downloads({ url ->
            requests.add(url)
            if (url == LinkedDocs.INTRINSIC_INDEX) index else "<article>Reference page.</article>"
        }, { now })

        val names = downloads.intrinsicIndex()
        Assertions.assertEquals(mapOf("saturate" to "SaTuRaTe"), names)
        Assertions.assertSame(names, downloads.intrinsicIndex())
        Assertions.assertTrue(LinkedDocs.intrinsic("SATURATE", downloads)!!.url.endsWith("/SaTuRaTe.html"))
        Assertions.assertNull(LinkedDocs.intrinsic("dot", downloads))
        Assertions.assertEquals(2, requests.size)

        now += Duration.ofHours(12).toNanos()
        index = """<a href="dot.html">dot</a>"""
        Assertions.assertNull(LinkedDocs.intrinsic("saturate", downloads))
        Assertions.assertTrue(LinkedDocs.intrinsic("dot", downloads)!!.url.endsWith("/dot.html"))
        Assertions.assertEquals(4, requests.size)
    }

    @Test
    fun onlyExpandsRecognizedOfficialLinksAndReleaseTags() {
        Assertions.assertTrue(sources("https://shader-slang.org.example/slang/user-guide/compiling", null).isEmpty())
        Assertions.assertTrue(
            sources("https://github.com/shader-slang/slang/blob/master/docs/../test.md", null).isEmpty())
        Assertions.assertTrue(
            sources("https://github.com/shader-slang/slang/blob/master/docs/faq.md?x=1", null).isEmpty())
        Assertions.assertThrows<IllegalArgumentException?>(IllegalArgumentException::class.java) {
            releaseTag("../master")
        }
    }
}
