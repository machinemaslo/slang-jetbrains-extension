package slanglsp.editor.documentation

import slanglsp.server.BuiltinFiles

/** Published Slang reference URLs; Quick Documentation never fetches the reference index. */
internal object ReferencePages {
    private const val DOCS = "https://docs.shader-slang.org/en/latest/"
    private const val REFERENCE = DOCS + "external/core-module-reference/"
    private val pages by lazy {
        checkNotNull(ReferencePages::class.java.getResourceAsStream("/documentation/standard-library.tsv"))
            .bufferedReader().useLines { lines ->
                lines.filterNot { it.startsWith('#') }.associate { row ->
                    row.substringBefore('\t') to row.substringAfter('\t')
                }
            }
    }

    fun isPublished(name: String): Boolean = name in pages

    fun forBuiltin(name: String, signature: String): String? {
        // A member belongs to the type's reference page, not to a global with the same name.
        val member = Regex("""([\p{L}_][\p{L}\p{N}_]*)(?:\s*<.*>)?\.${Regex.escape(name)}(?=$|[\s<(])""")
        val owner = member.find(signature)?.groupValues?.get(1)
        return pages[owner ?: name]?.let { REFERENCE + it }
    }

    fun forCompletion(name: String, signature: String, documentation: String): String? {
        val location = definitionFooter(documentation)?.groupValues?.get(1)
        return when {
            location == "core" || location == "glsl" || location?.let(BuiltinFiles::moduleName) != null ->
                forBuiltin(name, signature)
            // slangd normally omits definition locations for completion. Search instead of
            // assigning a standard-library declaration to a potentially shadowing symbol.
            location == null && isPublished(name) -> "${DOCS}search.html?q=$name"
            else -> null
        }
    }
}
