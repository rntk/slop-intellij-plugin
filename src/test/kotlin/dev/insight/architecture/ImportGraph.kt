package dev.insight.architecture

/** A source file; [path] is relative to `src/main/kotlin/dev/insight`. */
internal data class SourceFile(
    val path: String,
    val text: String,
) {
    /**
     * The package below `dev.insight`, taken from the directory; empty for root-level files.
     * [misplacedFiles] reports files that declare another package.
     */
    val packageName: String get() = path.substringBeforeLast('/', "").replace('/', '.')

    /** The fully qualified package in the `package` declaration; null without one. */
    val declaredPackage: String?
        get() =
            PACKAGE_DECLARATION
                .find(codeOnly(text))
                ?.groupValues
                ?.get(1)
                ?.replace("`", "")
}

/** Files whose package declaration differs from their directory, which Kotlin allows. */
internal fun misplacedFiles(files: List<SourceFile>): List<String> =
    files
        .filter { it.declaredPackage != "$ROOT${it.packageName}".removeSuffix(".") }
        .map { "${it.path} declares ${it.declaredPackage ?: "no package"}" }

/** [file] (in [packageName]) refers to [target], a fully qualified `dev.insight` name. */
internal data class Reference(
    val file: String,
    val packageName: String,
    val target: String,
) {
    val sourceTop: String get() = packageName.substringBefore('.')

    /** Null for root-level declarations such as `dev.insight.InsightBundle`. */
    val targetTop: String?
        get() {
            val segments = target.removePrefix(ROOT).split('.')
            return segments.first().takeIf { segments.size > 1 && it.first().isLowerCase() }
        }

    val baselineLine: String get() = "$file -> $target"
}

/** Non-UI code below [from] must not import [forbidden]; [exempt] are the parts of [from] the rule skips. */
internal data class ForbiddenImport(
    val from: String,
    val forbidden: String,
    val exempt: List<String> = emptyList(),
) {
    fun matches(reference: Reference): Boolean =
        reference.packageName.isWithin(from) &&
            exempt.none { reference.packageName.isWithin(it) } &&
            reference.target.startsWith("$ROOT$forbidden.")
}

private const val ROOT = "dev.insight."

private val PACKAGE_DECLARATION = Regex("""^\s*package\s+([\w.`]+)""", RegexOption.MULTILINE)

private val QUALIFIED_NAME = Regex("""(?<![\w.])dev\s*\.\s*insight(?:\s*\.\s*\w+)+(?:\s*\.\s*\*)?""")

private fun String.isWithin(prefix: String): Boolean = this == prefix || startsWith("$prefix.")

/** Imports and fully qualified names in [file], ignoring comments and string literals. */
internal fun references(file: SourceFile): List<Reference> =
    codeOnly(file.text)
        .lines()
        .filterNot { it.startsWith("package ") }
        .joinToString("\n")
        .let { code ->
            QUALIFIED_NAME.findAll(code).map { match ->
                val name = match.value.filterNot { it.isWhitespace() }
                val lineStart = code.lastIndexOf('\n', match.range.first) + 1
                val imported = code.substring(lineStart, match.range.first).trim() == "import"
                Reference(file.path, file.packageName, if (imported) name else declarationName(name))
            }
        }.distinct()
        .toList()

/** Drops member access after a class name, e.g. `a.b.FinishReason.TRUNCATED` becomes `a.b.FinishReason`. */
private fun declarationName(name: String): String {
    val segments = name.split('.')
    val type = segments.indexOfFirst { it.first().isUpperCase() }
    return if (type < 0) name else segments.take(type + 1).joinToString(".")
}

/** [source] without comments and literal text; code inside string templates is kept. */
internal fun codeOnly(source: String): String {
    val code = StringBuilder()
    var i = 0

    fun skipComment() {
        var depth = 0
        do {
            when {
                source.startsWith("/*", i) -> depth++.also { i += 2 }
                source.startsWith("*/", i) -> depth--.also { i += 2 }
                else -> i++
            }
        } while (depth > 0 && i < source.length)
    }

    fun scan(inTemplate: Boolean) {
        var braces = 0

        fun skipLiteral(quote: String) {
            i += quote.length
            while (i < source.length && !source.startsWith(quote, i)) {
                when {
                    quote != "\"\"\"" && source[i] == '\\' -> i += 2
                    quote != "'" && source.startsWith("\${", i) -> {
                        i += 2
                        code.append(' ')
                        scan(inTemplate = true)
                        code.append(' ')
                    }
                    else -> i++
                }
            }
            i += quote.length
        }

        while (i < source.length) {
            when {
                source.startsWith("//", i) -> while (i < source.length && source[i] != '\n') i++
                source.startsWith("/*", i) -> skipComment()
                source.startsWith("\"\"\"", i) -> {
                    skipLiteral("\"\"\"")
                    // A raw string may end in extra quotes that belong to its text.
                    while (i < source.length && source[i] == '"') i++
                }
                source[i] == '"' -> skipLiteral("\"")
                source[i] == '\'' -> skipLiteral("'")
                inTemplate && source[i] == '}' && braces == 0 -> {
                    i++
                    return
                }
                else -> {
                    if (source[i] == '{') braces++
                    if (source[i] == '}') braces--
                    code.append(source[i++])
                }
            }
        }
    }
    scan(inTemplate = false)
    return code.toString()
}

/**
 * References that break the rules: a top-level package may import only packages in strictly lower [layers]
 * (listed lowest first), and nothing matched by [forbidden]. Unlisted packages are reported by [unlistedPackages].
 */
internal fun violations(
    references: List<Reference>,
    layers: List<Set<String>>,
    forbidden: List<ForbiddenImport>,
): List<Reference> {
    val layerOf = layers.withIndex().flatMap { (index, names) -> names.map { it to index } }.toMap()
    return references.filter { reference ->
        val source = layerOf[reference.sourceTop]
        val target = layerOf[reference.targetTop]
        val upward = reference.sourceTop != reference.targetTop && source != null && target != null && target >= source
        upward || forbidden.any { it.matches(reference) }
    }
}

internal fun unlistedPackages(
    packages: Collection<String>,
    layers: List<Set<String>>,
): List<String> = (packages.toSet() - layers.flatten().toSet()).sorted()

internal data class BaselineDiff(
    /** Violations missing from the baseline. */
    val added: List<String>,
    /** Baseline lines that no longer occur. */
    val stale: List<String>,
)

internal fun compareWithBaseline(
    violations: List<Reference>,
    baseline: List<String>,
): BaselineDiff {
    val current = violations.map { it.baselineLine }.toSet()
    return BaselineDiff((current - baseline.toSet()).sorted(), (baseline.toSet() - current).sorted())
}

/** Edges between top-level packages. */
internal fun packageGraph(references: List<Reference>): Map<String, Set<String>> =
    references
        .mapNotNull { reference ->
            val target = reference.targetTop
            if (reference.sourceTop.isEmpty() || target == null || target == reference.sourceTop) {
                null
            } else {
                reference.sourceTop to target
            }
        }.groupBy({ it.first }, { it.second })
        .mapValues { it.value.toSet() }

/** Tarjan's algorithm. */
internal fun stronglyConnectedComponents(graph: Map<String, Set<String>>): List<Set<String>> {
    val index = mutableMapOf<String, Int>()
    val low = mutableMapOf<String, Int>()
    val stack = mutableListOf<String>()
    val components = mutableListOf<Set<String>>()

    fun visit(node: String) {
        index[node] = index.size
        low[node] = index.getValue(node)
        stack += node
        for (next in graph[node].orEmpty()) {
            if (next !in index) {
                visit(next)
                low[node] = minOf(low.getValue(node), low.getValue(next))
            } else if (next in stack) {
                low[node] = minOf(low.getValue(node), index.getValue(next))
            }
        }
        if (low[node] == index[node]) {
            val component = mutableSetOf<String>()
            do {
                val member = stack.removeAt(stack.lastIndex)
                component += member
            } while (member != node)
            components += component
        }
    }
    graph.keys.forEach { if (it !in index) visit(it) }
    return components
}
