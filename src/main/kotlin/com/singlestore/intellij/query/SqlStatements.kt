package com.singlestore.intellij.query

internal data class SqlStatement(val sql: String, val start: Int, val end: Int)

private data class ParsedSql(val statements: List<SqlStatement>, val delimiters: List<Pair<Int, String>>)

private val delimiterDirective = Regex("""^\s*DELIMITER(?:\s+(\S+))?\s*$""", RegexOption.IGNORE_CASE)

private fun parseSql(text: String, initialDelimiter: String = ";", strict: Boolean = true): ParsedSql {
    val statements = mutableListOf<SqlStatement>()
    val delimiters = mutableListOf<Pair<Int, String>>()
    var delimiter = initialDelimiter
    var start = 0
    var firstCode = -1
    var i = 0

    fun markCode() {
        if (firstCode < 0) firstCode = i
    }

    while (i < text.length) {
        if ((i == 0 || text[i - 1] == '\n') && firstCode < 0) {
            val lineEnd = text.indexOf('\n', i).let { if (it < 0) text.length else it }
            val directive = delimiterDirective.matchEntire(text.substring(i, lineEnd).removeSuffix("\r"))
            if (directive != null) {
                delimiter = directive.groupValues[1]
                require(delimiter.isNotEmpty()) { "DELIMITER requires a non-empty delimiter." }
                i = if (lineEnd < text.length) lineEnd + 1 else lineEnd
                delimiters.add(i to delimiter)
                start = i
                continue
            }
        }
        if (text.startsWith(delimiter, i)) {
            if (firstCode >= 0) statements.add(SqlStatement(text.substring(start, i).trim(), firstCode, i + delimiter.length))
            i += delimiter.length
            start = i
            firstCode = -1
            continue
        }
        when {
            text[i] == '\'' || text[i] == '"' || text[i] == '`' -> {
                markCode()
                val quote = text[i++]
                var closed = false
                while (i < text.length) {
                    if (text[i] == '\\' && i + 1 < text.length) {
                        i += 2
                    } else if (text[i] == quote) {
                        if (i + 1 < text.length && text[i + 1] == quote) i += 2
                        else {
                            i++
                            closed = true
                            break
                        }
                    } else i++
                }
                require(closed || !strict) { "Unterminated quoted SQL value or identifier." }
            }
            text[i] == '#' || (text.startsWith("--", i) && (i + 2 == text.length || text[i + 2].isWhitespace())) -> {
                i = text.indexOf('\n', i).let { if (it < 0) text.length else it }
            }
            text.startsWith("/*", i) -> {
                if (text.startsWith("/*!", i)) markCode()
                val end = text.indexOf("*/", i + 2)
                require(end >= 0 || !strict) { "Unterminated SQL comment." }
                i = if (end < 0) text.length else end + 2
            }
            else -> {
                if (!text[i].isWhitespace()) markCode()
                i++
            }
        }
    }
    if (firstCode >= 0) statements.add(SqlStatement(text.substring(start).trim(), firstCode, text.length))
    return ParsedSql(statements, delimiters)
}

internal fun statementsInSelection(text: String, start: Int, end: Int): List<SqlStatement> {
    require(start in 0..end && end <= text.length) { "Invalid SQL selection." }
    val delimiter = parseSql(text.substring(0, start), strict = false).delimiters.lastOrNull()?.second ?: ";"
    return parseSql(text.substring(start, end), delimiter).statements
}

internal fun statementAtCursor(text: String, offset: Int): SqlStatement? {
    require(offset in 0..text.length) { "Invalid cursor position." }
    val parsed = parseSql(text, strict = false)
    val statement = parsed.statements.firstOrNull { offset >= it.start && offset < it.end }
        ?: parsed.statements.lastOrNull { offset == text.length && it.end == offset }
        ?: return null
    val delimiter = parsed.delimiters.lastOrNull { it.first <= statement.start }?.second ?: ";"
    parseSql(statement.sql, delimiter)
    return statement
}
