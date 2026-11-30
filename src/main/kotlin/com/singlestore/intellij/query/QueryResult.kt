package com.singlestore.intellij.query

internal sealed interface QueryResult {
    data class Rows(val columns: List<String>, val rows: List<List<String?>>, val truncated: Boolean) : QueryResult
    data class Update(val affectedRows: Int) : QueryResult
}

internal data class QueryEntry(
    val sql: String,
    val results: List<QueryResult>? = null,
    val error: String? = null,
)
