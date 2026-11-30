package com.singlestore.intellij.wasm

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.util.Locale

internal data class SchemaObject(
    val name: String,
    val kind: String,
    val detail: String? = null,
    val children: List<SchemaObject> = emptyList(),
)

internal class SchemaCapture {
    private var refreshId: Long? = null
    private val results = mutableMapOf<String, JsonObject>()

    @Synchronized
    fun capture(id: Long, request: JsonObject, result: JsonObject) {
        val key = queryKey(request.get("sql").asString) ?: return
        if (refreshId != id) {
            refreshId = id
            results.clear()
        }
        results[key] = result
    }

    @Synchronized
    fun commit(id: Long): List<SchemaObject> {
        check(refreshId == id) { "No metadata was captured for schema refresh $id" }
        try {
            check(results.containsKey("SCHEMATA")) { "Schema refresh did not return databases" }
            return SchemaCatalogBuilder(results).build()
        } finally {
            refreshId = null
            results.clear()
        }
    }

    @Synchronized
    fun discard(id: Long) {
        if (refreshId == id) {
            refreshId = null
            results.clear()
        }
    }

    private fun queryKey(sql: String): String? {
        val normalized = sql.trim().replace(Regex("\\s+"), " ")
        val table = Regex("^SELECT .+ FROM INFORMATION_SCHEMA\\.([A-Z_]+)$", RegexOption.IGNORE_CASE)
            .matchEntire(normalized)?.groupValues?.get(1)?.uppercase(Locale.ROOT)
        if (table in METADATA_TABLES) return table
        val upper = normalized.uppercase(Locale.ROOT)
        if (upper in SHOW_QUERIES) return upper
        val extensions = Regex("^SHOW EXTENSIONS FROM (.+)$", RegexOption.IGNORE_CASE).matchEntire(normalized)
        return extensions?.groupValues?.get(1)?.let { "EXTENSIONS:$it" }
    }

    companion object {
        private val METADATA_TABLES = setOf(
            "SCHEMATA", "TABLES", "COLUMNS", "STATISTICS", "PIPELINES", "LINKS",
            "AGGREGATE_FUNCTIONS", "ROUTINES", "PARAMETERS", "PROJECTIONS", "LEAVES",
            "AGGREGATORS", "RESOURCE_POOLS", "GROUPS", "USERS", "ROLES",
            "CHARACTER_SETS", "COLLATIONS", "USER_VARIABLES",
        )
        private val SHOW_QUERIES = setOf(
            "SHOW GROUPS", "SHOW ROLES", "SHOW RESULT TABLES",
            "SHOW SESSION VARIABLES EXTENDED", "SHOW GLOBAL VARIABLES EXTENDED",
        )
    }
}

private class SchemaCatalogBuilder(private val results: Map<String, JsonObject>) {
    private class Node(val name: String, val kind: String, val detail: String? = null) {
        val children = mutableListOf<Node>()
        fun freeze(): SchemaObject = SchemaObject(
            name, kind, detail,
            children.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }).map { it.freeze() },
        )
    }

    private val roots = mutableListOf<Node>()
    private val databases = mutableMapOf<String, Node>()
    private val tables = mutableMapOf<Pair<String, String>, Node>()
    private val routines = mutableMapOf<Pair<String, String>, Node>()

    fun build(): List<SchemaObject> {
        val databaseFolder = folder(roots, "Databases")
        for (row in rows("SCHEMATA")) {
            val name = text(row, 0, "SCHEMATA")
            val database = Node(name, "database")
            databases[key(name)] = database
            databaseFolder.children.add(database)
        }
        for (row in rows("TABLES")) {
            val db = text(row, 0, "TABLES")
            val name = text(row, 1, "TABLES")
            val type = text(row, 2, "TABLES")
            val category = when (type.uppercase(Locale.ROOT)) {
                "BASE TABLE" -> "Tables"
                "VIEW" -> "Views"
                "SYSTEM VIEW" -> "System Views"
                "TEMPORARY TABLE" -> "Temporary Tables"
                "GLOBAL TEMPORARY TABLE" -> "Global Temporary Tables"
                else -> "Other Tables"
            }
            val table = Node(name, if (type.contains("VIEW", ignoreCase = true)) "view" else "table", type)
            if (addToDatabase(db, category, table)) tables[key(db) to key(name)] = table
        }
        for (row in rows("COLUMNS")) {
            val table = table(row, "COLUMNS") ?: continue
            folder(table.children, "Columns").children.add(
                Node(text(row, 2, "COLUMNS"), "column", text(row, 3, "COLUMNS")),
            )
        }
        for (row in rows("STATISTICS")) {
            val table = table(row, "STATISTICS") ?: continue
            val indexes = folder(table.children, "Indexes").children
            val name = text(row, 2, "STATISTICS")
            val index = indexes.find { it.name.equals(name, ignoreCase = true) }
                ?: Node(name, "index").also(indexes::add)
            if (!row.get(3).isJsonNull) index.children.add(Node(text(row, 3, "STATISTICS"), "column"))
        }
        for ((source, category, kind) in listOf(
            Triple("PIPELINES", "Pipelines", "pipeline"), Triple("LINKS", "Links", "link"),
            Triple("AGGREGATE_FUNCTIONS", "Aggregates", "function"),
        )) {
            for (row in rows(source)) {
                addToDatabase(text(row, 0, source), category, Node(text(row, 1, source), kind))
            }
        }
        for ((source, _) in results.filterKeys { it.startsWith("EXTENSIONS:") }) {
            val db = source.substringAfter(':').removeSurrounding("`").replace("``", "`")
            for (row in rows(source)) addToDatabase(db, "Extensions", Node(text(row, 0, source), "extension"))
        }
        for (row in rows("ROUTINES")) {
            val db = text(row, 0, "ROUTINES")
            val name = text(row, 1, "ROUTINES")
            val type = text(row, 2, "ROUTINES")
            val routine = Node(name, "function", type)
            if (addToDatabase(db, if (type.equals("PROCEDURE", true)) "Procedures" else "Functions", routine)) {
                routines[key(db) to key(name)] = routine
            }
        }
        for (row in rows("PARAMETERS")) {
            val routine = routines[key(text(row, 0, "PARAMETERS")) to key(text(row, 1, "PARAMETERS"))]
            if (routine != null && !row.get(2).isJsonNull) {
                folder(routine.children, "Parameters").children.add(Node(text(row, 2, "PARAMETERS"), "parameter"))
            }
        }
        for (row in rows("PROJECTIONS")) {
            val db = text(row, 0, "PROJECTIONS")
            val name = text(row, 1, "PROJECTIONS")
            val tableName = text(row, 2, "PROJECTIONS")
            addToDatabase(db, "Projections", Node(name, "projection", tableName))
            tables[key(db) to key(tableName)]?.let {
                folder(it.children, "Projections").children.add(Node(name, "projection", tableName))
            }
        }
        for (row in rows("SHOW RESULT TABLES")) {
            addToDatabase(
                text(row, 0, "SHOW RESULT TABLES"), "Result Tables",
                Node(text(row, 2, "SHOW RESULT TABLES"), "table", text(row, 1, "SHOW RESULT TABLES")),
            )
        }
        for ((sources, category, kind) in listOf(
            Triple(listOf("GROUPS", "SHOW GROUPS"), "Groups", "group"),
            Triple(listOf("USERS"), "Users", "user"), Triple(listOf("ROLES", "SHOW ROLES"), "Roles", "role"),
            Triple(listOf("RESOURCE_POOLS"), "Resource Pools", "pool"),
            Triple(listOf("CHARACTER_SETS"), "Character Sets", "text"),
            Triple(listOf("COLLATIONS"), "Collations", "text"),
            Triple(listOf("USER_VARIABLES"), "User Variables", "variable"),
            Triple(listOf("SHOW SESSION VARIABLES EXTENDED", "SHOW GLOBAL VARIABLES EXTENDED"), "System Variables", "variable"),
        )) {
            val present = sources.filter(results::containsKey)
            if (present.isEmpty()) continue
            val entries = linkedMapOf<String, Node>()
            for (source in present) for (row in rows(source)) {
                val name = text(row, 0, source)
                entries[key(name)] = Node(name, kind)
            }
            folder(roots, category).children.addAll(entries.values)
        }
        for ((source, category) in listOf("LEAVES" to "Leaves", "AGGREGATORS" to "Aggregators")) {
            if (!results.containsKey(source)) continue
            val hosts = folder(folder(roots, "Hosts").children, category)
            for (row in rows(source)) {
                val port = row.get(1)
                check(port.isJsonPrimitive && (port.asJsonPrimitive.isNumber || port.asJsonPrimitive.isString)) {
                    "Invalid port in $source"
                }
                hosts.children.add(Node("${text(row, 0, source)}:${port.asString}", "host"))
            }
        }
        return roots.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }).map { it.freeze() }
    }

    private fun addToDatabase(database: String, category: String, item: Node): Boolean {
        val parent = databases[key(database)] ?: return false
        folder(parent.children, category).children.add(item)
        return true
    }

    private fun table(row: JsonArray, source: String): Node? =
        tables[key(text(row, 0, source)) to key(text(row, 1, source))]

    private fun rows(source: String): List<JsonArray> {
        val result = results[source] ?: return emptyList()
        val rows = result.get("rows")
        check(rows != null && rows.isJsonArray) { "Missing rows in $source metadata" }
        return rows.asJsonArray.map { it.asJsonArray }
    }

    private fun text(row: JsonArray, index: Int, source: String): String {
        val value: JsonElement = row.get(index)
        check(value.isJsonPrimitive && value.asJsonPrimitive.isString) { "Invalid value in $source column ${index + 1}" }
        return value.asString
    }

    private fun folder(parent: MutableList<Node>, name: String): Node =
        parent.find { it.kind == "category" && it.name == name }
            ?: Node(name, "category").also(parent::add)

    private fun key(value: String) = value.lowercase(Locale.ROOT)
}
