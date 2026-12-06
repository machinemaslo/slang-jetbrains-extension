package slanglsp.mcp

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.regex.Pattern

/** Searches the official LLM corpus locally and fetches selected official source pages. */
internal object OfficialSlangDocs {
    const val INDEX: String = "https://shader-slang.org/docs/llms.txt"
    const val REFERENCE: String = "https://shader-slang.org/docs/llms-full.txt"
    private const val MAX_BYTES = 256 * 1024
    private val CACHE_NANOS = Duration.ofHours(12).toNanos()
    private val STALE_RETRY_NANOS = Duration.ofMinutes(1).toNanos()
    private const val MAX_CACHED_PAGES = 24
    private val LINE_BREAK = Pattern.compile("\\R")
    private val HEADING: Pattern = Pattern.compile("^#{1,6}\\s+(.+)$")
    private val WORD: Pattern = Pattern.compile("[\\p{L}\\p{N}_]+")
    private val LINK: Pattern = Pattern.compile("\\[([^]]+)]\\((https://[^\\s)]+)\\)(.*)")
    private val LINK_DESCRIPTION_PREFIX = Pattern.compile("^\\s*:\\s*")
    private val PARAGRAPH_BREAK = Regex("\\n\\s*\\n")
    private val COMMON =
        setOf(
            "about",
            "and",
            "can",
            "does",
            "for",
            "how",
            "in",
            "is",
            "of",
            "slang",
            "the",
            "this",
            "to",
            "use",
            "using",
            "what",
            "with")
    private val downloads by lazy { Downloads(LinkedDocs.Fetcher(::download)) }

    @Throws(IOException::class, InterruptedException::class)
    fun lookup(query: String, sdkVersion: String?): String {
        require(!(query.isBlank() || query.length > 240)) { "Use a Slang topic or identifier (1–240 characters)." }
        val tag = LinkedDocs.releaseTag(sdkVersion)
        return search(downloads.corpus(), query, tag, downloads)
    }

    internal class Downloads(
        private val download: LinkedDocs.Fetcher,
        nanoTime: () -> Long = System::nanoTime,
    ) : LinkedDocs.Fetcher {
        private val corpusCache = DocumentationCache<Unit, Corpus>(nanoTime, 1, CACHE_NANOS, STALE_RETRY_NANOS)
        private val pages = DocumentationCache<String, CachedPage>(nanoTime, MAX_CACHED_PAGES, CACHE_NANOS)

        @Throws(IOException::class, InterruptedException::class)
        fun corpus(): Corpus = corpusCache.get(Unit) {
            parse(download.fetch(REFERENCE), download.fetch(INDEX))
        }

        override fun fetch(url: String): String = page(url).text

        override fun intrinsicIndex(): Map<String, String> = page(LinkedDocs.INTRINSIC_INDEX).intrinsicNames

        private fun page(url: String): CachedPage = pages.get(url) {
            val text = download.fetch(url)
            val names = if (url == LinkedDocs.INTRINSIC_INDEX) LinkedDocs.parseIntrinsicIndex(text) else emptyMap()
            CachedPage(text, names)
        }
    }

    @Throws(IOException::class, InterruptedException::class)
    private fun download(url: String): String {
        if (Thread.interrupted()) {
            throw InterruptedException()
        }
        val connection = URI.create(url).toURL().openConnection() as HttpURLConnection
        connection.setInstanceFollowRedirects(false)
        connection.setConnectTimeout(3000)
        connection.setReadTimeout(3000)
        try {
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw IOException("Slang documentation returned HTTP " + connection.getResponseCode())
            }
            connection.getInputStream().use { input ->
                val bytes = input.readNBytes(MAX_BYTES + 1)
                if (bytes.size > MAX_BYTES) {
                    throw IOException("Slang documentation exceeds the download limit")
                }
                return String(bytes, StandardCharsets.UTF_8)
            }
        } finally {
            connection.disconnect()
        }
    }

    fun parse(reference: String, index: String): Corpus {
        val entries = ArrayList<Entry>()
        var heading = ""
        val section = StringBuilder()
        var fenced = false
        val headingMatcher = HEADING.matcher("")
        LINE_BREAK.splitAsStream(reference).use { lines ->
            for (line in lines.iterator()) {
                if (!fenced && headingMatcher.reset(line).matches()) {
                    addSection(entries, heading, section)
                    heading = headingMatcher.group(1)
                    section.setLength(0)
                } else {
                    section.append(line).append('\n')
                    if (line.trimStart().startsWith("```")) {
                        fenced = !fenced
                    }
                }
            }
        }
        addSection(entries, heading, section)
        val links = HashSet<String>()
        val linkMatcher = LINK.matcher("")
        val descriptionPrefix = LINK_DESCRIPTION_PREFIX.matcher("")
        LINE_BREAK.splitAsStream(index).use { lines ->
            for (line in lines.iterator()) {
                if (linkMatcher.reset(line).find()) {
                    val url = linkMatcher.group(2)
                    if (links.add(url)) {
                        val description = descriptionPrefix.reset(linkMatcher.group(3)).replaceFirst("").trim()
                        entries.add(Entry(linkMatcher.group(1), description, url))
                    }
                }
            }
        }
        return Corpus(entries.toList())
    }

    private fun addSection(entries: MutableList<Entry>, heading: String, section: StringBuilder) {
        if (heading.isNotBlank() && heading != "Table of Contents") {
            val excerpt = section.trim().toString()
            if (excerpt.isNotEmpty()) {
                entries.add(Entry(heading, excerpt, REFERENCE))
            }
        }
    }

    fun search(corpus: Corpus, query: String): String {
        try {
            return search(corpus, query, null, null)
        } catch (impossible: InterruptedException) {
            throw AssertionError(impossible)
        }
    }

    @Throws(InterruptedException::class)
    fun search(corpus: Corpus, query: String, tag: String?, fetcher: LinkedDocs.Fetcher?): String {
        val normalizedQuery = query.lowercase()
        val terms = words(normalizedQuery)
        terms.removeAll(COMMON)
        val phrase = normalizedQuery.trim()
        val ranked =
            corpus.entries
                .map { entry -> Match(entry, entry.score(terms, phrase)) }
                .filter { it.score > 0 }
                .sortedByDescending { it.score }
        val output = StringBuilder("Official Slang documentation. Upstream results may differ from your SDK.\n")
        var emitted = 0
        var expanded: String? = null
        if (fetcher != null) {
            val intrinsic = LinkedDocs.intrinsic(query, fetcher)
            if (intrinsic != null) {
                append(output, query.trim() + " (Core Module Reference)", intrinsic, terms, tag)
                emitted++
            } else {
                val candidates =
                    ranked
                        .asSequence()
                        .map(Match::entry)
                        .filter { LinkedDocs.sources(it.url, tag).isNotEmpty() }
                        .take(2)
                        .toList()
                for ((heading, _, url) in candidates) {
                    val page = LinkedDocs.fetchLinked(url, tag, fetcher)
                    if (page != null) {
                        append(output, heading, page, terms, tag)
                        expanded = url
                        emitted++
                        break
                    }
                }
            }
        }
        if (ranked.isEmpty() && emitted == 0) {
            return output
                .append("No direct match. See ")
                .append(INDEX)
                .append(" or the Core Module Reference: ")
                .append("https://docs.shader-slang.org/en/latest/external/core-module-reference/")
                .toString()
        }
        for (result in ranked) {
            val entry = result.entry
            if (entry.url == expanded) {
                continue
            }
            if (emitted == 3) {
                break
            }
            emitted++
            output.append("\n").append(entry.heading).append(" [upstream] — ").append(entry.url).append('\n')
            if (entry.excerpt.isNotBlank()) {
                output.append(entry.snippet(terms)).append('\n')
            }
        }
        return output.toString().trimEnd()
    }

    private fun append(
        output: StringBuilder,
        heading: String?,
        page: LinkedDocs.Page,
        terms: Set<String>,
        tag: String?
    ) {
        output
            .append('\n')
            .append(heading)
            .append(if (page.matched) " [SDK $tag]" else " [upstream]")
            .append(" — ")
            .append(page.url)
            .append('\n')
            .append(Excerpt(page.text).matching(terms))
            .append('\n')
    }

    private fun words(normalized: String): MutableSet<String> {
        val terms = HashSet<String>()
        val matcher = WORD.matcher(normalized)
        while (matcher.find()) {
            terms.add(matcher.group())
        }
        return terms
    }

    private class Excerpt(private val text: String) {
        val terms: Set<String> by lazy { words(text.lowercase()) }

        private class Paragraph(val text: String, val terms: Set<String>)

        private val paragraphs by lazy {
            text.split(PARAGRAPH_BREAK).dropLastWhile { it.isEmpty() }.map { Paragraph(it, words(it.lowercase())) }
        }

        fun matching(query: Set<String>): String {
            val limit = 700
            if (text.length <= limit) {
                return text
            }
            val sections = paragraphs
            var best = 0
            var most = -1
            for ((i, paragraph) in sections.withIndex()) {
                val matches = query.count { it in paragraph.terms }
                if (matches > most) {
                    most = matches
                    best = i
                }
            }
            val snippet = buildString(limit + 1) {
                for (index in best until sections.size) {
                    if (index > best) append("\n\n")
                    if (length > limit) break

                    val paragraph = sections[index].text
                    append(paragraph, 0, minOf(paragraph.length, limit + 1 - length))
                    if (length > limit) break
                }
            }
            return (if (best == 0) "" else "…\n") +
                (if (snippet.length <= limit) snippet else snippet.substring(0, limit).trimEnd() + "…")
        }
    }

    internal data class Entry(val heading: String, val excerpt: String, val url: String) {
        private val normalizedHeading = heading.lowercase()
        private val titleTerms = words(normalizedHeading)
        private val body = Excerpt(excerpt)

        fun score(terms: Set<String>, phrase: String): Int {
            var total = if (phrase in normalizedHeading) 12 else 0
            for (term in terms) {
                total += if (term in titleTerms) 5 else if (term in body.terms) 1 else 0
            }
            return total
        }

        fun snippet(terms: Set<String>): String = body.matching(terms)
    }

    @JvmRecord internal data class Corpus(val entries: List<Entry>)

    @JvmRecord private data class CachedPage(val text: String, val intrinsicNames: Map<String, String>)

    @JvmRecord private data class Match(val entry: Entry, val score: Int)
}
