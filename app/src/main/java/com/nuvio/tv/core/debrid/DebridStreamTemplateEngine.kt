package com.nuvio.tv.core.debrid

import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

internal data class DebridTemplateBytes(val value: Long)

private val WHITESPACE_REGEX = Regex("\\s+")
private const val TEMPLATE_CACHE_MAX_ENTRIES = 64

private sealed interface TemplateNode {
    data class Literal(val text: String) : TemplateNode
    data class FieldExpr(val fieldName: String, val transforms: List<ParsedTransform>) : TemplateNode
    data class ConditionalExpr(
        val orGroups: List<List<ParsedCondition>>,
        val trueBranch: List<TemplateNode>,
        val falseBranch: List<TemplateNode>
    ) : TemplateNode
}

private data class ParsedCondition(
    val fieldName: String,
    val ops: List<ParsedConditionOp>
)

private sealed interface ParsedConditionOp {
    data object Exists : ParsedConditionOp
    data object IsTrue : ParsedConditionOp
    data object IsFalse : ParsedConditionOp
    data class Contains(val target: String) : ParsedConditionOp
    data class Equals(val target: String) : ParsedConditionOp
    data class Gte(val target: Double?) : ParsedConditionOp
    data class Lte(val target: Double?) : ParsedConditionOp
    data class Gt(val target: Double?) : ParsedConditionOp
    data class Lt(val target: Double?) : ParsedConditionOp
}

private sealed interface ParsedTransform {
    data object Title : ParsedTransform
    data object Lower : ParsedTransform
    data object Upper : ParsedTransform
    data object Bytes : ParsedTransform
    data object Time : ParsedTransform
    data class Join(val separator: String) : ParsedTransform
    data class Replace(val from: String, val to: String) : ParsedTransform
    data object NoOp : ParsedTransform
}

@Singleton
class DebridStreamTemplateEngine @Inject constructor() {
    private val compiledCache = object : LinkedHashMap<String, List<TemplateNode>>(TEMPLATE_CACHE_MAX_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<TemplateNode>>?): Boolean {
            return size > TEMPLATE_CACHE_MAX_ENTRIES
        }
    }

    fun render(template: String, values: Map<String, Any?>): String {
        if (template.isEmpty()) return ""
        val nodes = getOrCompile(template)
        return renderNodes(nodes, values)
    }

    private fun getOrCompile(template: String): List<TemplateNode> {
        synchronized(compiledCache) {
            compiledCache[template]?.let { return it }
        }
        val compiled = compile(template)
        synchronized(compiledCache) {
            compiledCache[template] = compiled
        }
        return compiled
    }

    private fun compile(template: String): List<TemplateNode> {
        if (template.isEmpty()) return emptyList()
        val nodes = mutableListOf<TemplateNode>()
        var index = 0
        while (index < template.length) {
            val start = template.indexOf('{', index)
            if (start < 0) {
                if (index < template.length) {
                    nodes += TemplateNode.Literal(template.substring(index))
                }
                break
            }
            if (start > index) {
                nodes += TemplateNode.Literal(template.substring(index, start))
            }
            val end = findPlaceholderEnd(template, start + 1)
            if (end < 0) {
                nodes += TemplateNode.Literal(template.substring(start))
                break
            }
            val expression = template.substring(start + 1, end)
            compileExpression(expression)?.let { nodes += it }
            index = end + 1
        }
        return nodes
    }

    private fun compileExpression(expression: String): TemplateNode? {
        val bracket = findTopLevelChar(expression, '[')
        if (bracket >= 0 && expression.endsWith("]")) {
            val condition = expression.substring(0, bracket)
            val branches = parseBranches(expression.substring(bracket + 1, expression.length - 1))
            return TemplateNode.ConditionalExpr(
                orGroups = compileCondition(condition),
                trueBranch = compile(branches.first),
                falseBranch = compile(branches.second)
            )
        }

        val tokens = splitOps(expression)
        if (tokens.isEmpty()) return null
        val transforms = tokens.drop(1).map(::compileTransform)
        return TemplateNode.FieldExpr(fieldName = tokens.first(), transforms = transforms)
    }

    private fun compileCondition(expression: String): List<List<ParsedCondition>> {
        val tokens = splitOps(expression).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return emptyList()
        val groups = mutableListOf<MutableList<ParsedCondition>>()
        var currentGroup = mutableListOf<ParsedCondition>()
        var index = 0
        while (index < tokens.size) {
            when (tokens[index]) {
                "or" -> {
                    groups += currentGroup
                    currentGroup = mutableListOf()
                    index++
                }
                "and" -> index++
                else -> {
                    val field = tokens[index]
                    index++
                    val ops = mutableListOf<ParsedConditionOp>()
                    while (index < tokens.size &&
                        tokens[index] != "and" &&
                        tokens[index] != "or" &&
                        !tokens[index].isFieldPath()
                    ) {
                        compileConditionOp(tokens[index])?.let { ops += it }
                        index++
                    }
                    currentGroup += ParsedCondition(fieldName = field, ops = ops)
                }
            }
        }
        groups += currentGroup
        return groups
    }

    private fun compileConditionOp(op: String): ParsedConditionOp? {
        return when {
            op == "exists" -> ParsedConditionOp.Exists
            op == "istrue" -> ParsedConditionOp.IsTrue
            op == "isfalse" -> ParsedConditionOp.IsFalse
            op.startsWith("~=") -> ParsedConditionOp.Contains(op.drop(2).trim())
            op.startsWith("~") -> ParsedConditionOp.Contains(op.drop(1).trim())
            op.startsWith("=") -> ParsedConditionOp.Equals(op.drop(1).trim())
            op.startsWith(">=") -> ParsedConditionOp.Gte(op.drop(2).trim().toDoubleOrNull())
            op.startsWith("<=") -> ParsedConditionOp.Lte(op.drop(2).trim().toDoubleOrNull())
            op.startsWith(">") -> ParsedConditionOp.Gt(op.drop(1).trim().toDoubleOrNull())
            op.startsWith("<") -> ParsedConditionOp.Lt(op.drop(1).trim().toDoubleOrNull())
            else -> null
        }
    }

    private fun compileTransform(op: String): ParsedTransform {
        return when {
            op == "title" -> ParsedTransform.Title
            op == "lower" -> ParsedTransform.Lower
            op == "upper" -> ParsedTransform.Upper
            op == "bytes" -> ParsedTransform.Bytes
            op == "time" -> ParsedTransform.Time
            op.startsWith("join(") -> {
                val separator = parseArgs(op).firstOrNull() ?: ", "
                ParsedTransform.Join(separator)
            }
            op.startsWith("replace(") -> {
                val args = parseArgs(op)
                if (args.size < 2) ParsedTransform.NoOp else ParsedTransform.Replace(args[0], args[1])
            }
            else -> ParsedTransform.NoOp
        }
    }

    private fun renderNodes(nodes: List<TemplateNode>, values: Map<String, Any?>): String {
        if (nodes.isEmpty()) return ""
        val out = StringBuilder()
        renderNodesInto(nodes, values, out)
        return out.toString()
    }

    private fun renderNodesInto(nodes: List<TemplateNode>, values: Map<String, Any?>, out: StringBuilder) {
        for (node in nodes) {
            when (node) {
                is TemplateNode.Literal -> out.append(node.text)
                is TemplateNode.FieldExpr -> {
                    var value: Any? = values[node.fieldName]
                    for (transform in node.transforms) {
                        value = applyTransform(value, transform)
                    }
                    out.append(valueToText(value))
                }
                is TemplateNode.ConditionalExpr -> {
                    val branch = if (evaluateCondition(node.orGroups, values)) node.trueBranch else node.falseBranch
                    renderNodesInto(branch, values, out)
                }
            }
        }
    }

    private fun evaluateCondition(orGroups: List<List<ParsedCondition>>, values: Map<String, Any?>): Boolean {
        if (orGroups.isEmpty()) return false
        for (group in orGroups) {
            if (group.isEmpty()) continue
            var allTrue = true
            for (condition in group) {
                if (!evaluateSingleCondition(values[condition.fieldName], condition.ops)) {
                    allTrue = false
                    break
                }
            }
            if (allTrue) return true
        }
        return false
    }

    private fun evaluateSingleCondition(value: Any?, ops: List<ParsedConditionOp>): Boolean {
        if (ops.isEmpty()) return isTruthy(value)
        var result = false
        var hasResult = false
        for (op in ops) {
            when (op) {
                ParsedConditionOp.Exists -> {
                    result = exists(value)
                    hasResult = true
                }
                ParsedConditionOp.IsTrue -> {
                    result = if (hasResult) result else asBoolean(value) == true
                    hasResult = true
                }
                ParsedConditionOp.IsFalse -> {
                    result = if (hasResult) !result else asBoolean(value) == false
                    hasResult = true
                }
                is ParsedConditionOp.Contains -> {
                    result = containsText(value, op.target)
                    hasResult = true
                }
                is ParsedConditionOp.Equals -> {
                    result = equalsText(value, op.target)
                    hasResult = true
                }
                is ParsedConditionOp.Gte -> {
                    result = compareNumber(value, op.target) { left, right -> left >= right }
                    hasResult = true
                }
                is ParsedConditionOp.Lte -> {
                    result = compareNumber(value, op.target) { left, right -> left <= right }
                    hasResult = true
                }
                is ParsedConditionOp.Gt -> {
                    result = compareNumber(value, op.target) { left, right -> left > right }
                    hasResult = true
                }
                is ParsedConditionOp.Lt -> {
                    result = compareNumber(value, op.target) { left, right -> left < right }
                    hasResult = true
                }
            }
        }
        return result
    }

    private fun applyTransform(value: Any?, op: ParsedTransform): Any? {
        return when (op) {
            ParsedTransform.Title -> valueToText(value).titleCased()
            ParsedTransform.Lower -> valueToText(value).lowercase()
            ParsedTransform.Upper -> valueToText(value).uppercase()
            ParsedTransform.Bytes -> asNumber(value)?.let { formatBytes(it) }.orEmpty()
            ParsedTransform.Time -> asNumber(value)?.let { formatTime(it) }.orEmpty()
            is ParsedTransform.Join -> {
                when (value) {
                    is Iterable<*> -> value.mapNotNull { valueToText(it).takeIf { text -> text.isNotBlank() } }.joinToString(op.separator)
                    else -> valueToText(value)
                }
            }
            is ParsedTransform.Replace -> valueToText(value).replace(op.from, op.to)
            ParsedTransform.NoOp -> value
        }
    }

    private fun findPlaceholderEnd(text: String, start: Int): Int {
        var quote: Char? = null
        var index = start
        while (index < text.length) {
            val char = text[index]
            if (quote != null) {
                if (char == quote && (index == 0 || text[index - 1] != '\\')) {
                    quote = null
                }
            } else {
                when (char) {
                    '\'', '"' -> quote = char
                    '}' -> return index
                }
            }
            index++
        }
        return -1
    }

    private fun findTopLevelChar(text: String, target: Char): Int {
        var quote: Char? = null
        var parenDepth = 0
        text.forEachIndexed { index, char ->
            if (quote != null) {
                if (char == quote && (index == 0 || text[index - 1] != '\\')) quote = null
                return@forEachIndexed
            }
            when (char) {
                '\'', '"' -> quote = char
                '(' -> parenDepth++
                ')' -> parenDepth = (parenDepth - 1).coerceAtLeast(0)
                target -> if (parenDepth == 0) return index
            }
        }
        return -1
    }

    private fun splitOps(text: String): List<String> {
        val tokens = mutableListOf<String>()
        var quote: Char? = null
        var parenDepth = 0
        var start = 0
        var index = 0
        while (index < text.length) {
            val char = text[index]
            if (quote != null) {
                if (char == quote && text.getOrNull(index - 1) != '\\') quote = null
                index++
                continue
            }
            when (char) {
                '\'', '"' -> quote = char
                '(' -> parenDepth++
                ')' -> parenDepth = (parenDepth - 1).coerceAtLeast(0)
                ':' -> {
                    if (parenDepth == 0 && text.getOrNull(index + 1) == ':') {
                        tokens += text.substring(start, index).trim()
                        index += 2
                        start = index
                        continue
                    }
                }
            }
            index++
        }
        tokens += text.substring(start).trim()
        return tokens.filter { it.isNotEmpty() }
    }

    private fun parseBranches(text: String): Pair<String, String> {
        val split = findBranchSeparator(text)
        if (split < 0) return parseQuoted(text) to ""
        return parseQuoted(text.substring(0, split)) to parseQuoted(text.substring(split + 2))
    }

    private fun findBranchSeparator(text: String): Int {
        var quote: Char? = null
        text.forEachIndexed { index, char ->
            if (quote != null) {
                if (char == quote && text.getOrNull(index - 1) != '\\') quote = null
                return@forEachIndexed
            }
            when (char) {
                '\'', '"' -> quote = char
                '|' -> if (text.getOrNull(index + 1) == '|') return index
            }
        }
        return -1
    }

    private fun parseArgs(op: String): List<String> {
        val start = op.indexOf('(')
        val end = op.lastIndexOf(')')
        if (start < 0 || end <= start) return emptyList()
        val body = op.substring(start + 1, end)
        val args = mutableListOf<String>()
        var quote: Char? = null
        var argStart = 0
        body.forEachIndexed { index, char ->
            if (quote != null) {
                if (char == quote && body.getOrNull(index - 1) != '\\') quote = null
                return@forEachIndexed
            }
            when (char) {
                '\'', '"' -> quote = char
                ',' -> {
                    args += parseQuoted(body.substring(argStart, index))
                    argStart = index + 1
                }
            }
        }
        args += parseQuoted(body.substring(argStart))
        return args
    }

    private fun parseQuoted(raw: String): String {
        val trimmed = raw.trim()
        val unquoted = if (
            trimmed.length >= 2 &&
            ((trimmed.first() == '"' && trimmed.last() == '"') ||
                (trimmed.first() == '\'' && trimmed.last() == '\''))
        ) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }
        return unquoted
            .replace("\\n", "\n")
            .replace("\\\"", "\"")
            .replace("\\'", "'")
            .replace("\\\\", "\\")
    }

    private fun String.isFieldPath(): Boolean {
        return startsWith("stream.") || startsWith("service.") || startsWith("addon.")
    }

    private fun exists(value: Any?): Boolean {
        return when (value) {
            null -> false
            is String -> value.isNotBlank()
            is Iterable<*> -> value.any()
            is Array<*> -> value.isNotEmpty()
            else -> true
        }
    }

    private fun isTruthy(value: Any?): Boolean {
        return when (value) {
            is Boolean -> value
            is DebridTemplateBytes -> value.value != 0L
            is Number -> value.toDouble() != 0.0
            else -> exists(value)
        }
    }

    private fun asBoolean(value: Any?): Boolean? {
        return when (value) {
            is Boolean -> value
            is String -> value.toBooleanStrictOrNull()
            else -> null
        }
    }

    private fun asNumber(value: Any?): Double? {
        return when (value) {
            is DebridTemplateBytes -> value.value.toDouble()
            is Number -> value.toDouble()
            is String -> value.toDoubleOrNull()
            else -> null
        }
    }

    private fun compareNumber(value: Any?, target: Double?, compare: (Double, Double) -> Boolean): Boolean {
        val left = asNumber(value) ?: return false
        val right = target ?: return false
        return compare(left, right)
    }

    private fun equalsText(value: Any?, target: String): Boolean {
        val normalized = target.trim()
        return when (value) {
            is Iterable<*> -> value.any { valueToText(it).trim().equals(normalized, ignoreCase = true) }
            else -> valueToText(value).trim().equals(normalized, ignoreCase = true)
        }
    }

    private fun containsText(value: Any?, target: String): Boolean {
        val normalized = target.trim()
        return when (value) {
            is Iterable<*> -> value.any { valueToText(it).contains(normalized, ignoreCase = true) }
            else -> valueToText(value).contains(normalized, ignoreCase = true)
        }
    }

    private fun valueToText(value: Any?): String {
        return when (value) {
            null -> ""
            is DebridTemplateBytes -> formatBytes(value.value.toDouble())
            is Iterable<*> -> value.mapNotNull { valueToText(it).takeIf { text -> text.isNotBlank() } }.joinToString(", ")
            is Double -> if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()
            is Float -> if (value % 1f == 0f) value.toLong().toString() else value.toString()
            else -> value.toString()
        }
    }

    private fun String.titleCased(): String {
        return split(WHITESPACE_REGEX)
            .joinToString(" ") { word ->
                if (word.isBlank()) {
                    word
                } else {
                    word.lowercase(Locale.US).replaceFirstChar { char ->
                        if (char.isLowerCase()) char.titlecase(Locale.US) else char.toString()
                    }
                }
            }
    }

    private fun formatBytes(value: Double): String {
        val bytes = abs(value)
        if (bytes < 1024.0) return "${value.toLong()} B"
        val units = listOf("KB", "MB", "GB", "TB")
        var current = bytes
        var unitIndex = -1
        while (current >= 1024.0 && unitIndex < units.lastIndex) {
            current /= 1024.0
            unitIndex++
        }
        val signed = if (value < 0) -current else current
        return if (signed % 1.0 == 0.0) {
            "${signed.toLong()} ${units[unitIndex]}"
        } else {
            String.format(Locale.US, "%.1f %s", signed, units[unitIndex])
        }
    }

    private fun formatTime(value: Double): String {
        val seconds = value.toLong()
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val remainingSeconds = seconds % 60
        return when {
            hours > 0 -> "${hours}h ${minutes}m"
            minutes > 0 -> "${minutes}m ${remainingSeconds}s"
            else -> "${remainingSeconds}s"
        }
    }
}
