package com.singlestore.intellij.wasm

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.singlestore.intellij.settings.SingleStoreLspSettings
import com.singlestore.jdbc.Driver
import java.math.BigDecimal
import java.net.URI
import java.net.URLEncoder
import java.sql.Connection
import java.sql.SQLException
import java.util.Properties

internal interface SqlExecutor : AutoCloseable {
    fun execute(request: JsonObject): JsonObject
}

internal class SingleStoreSqlExecutor(
    private val settings: SingleStoreLspSettings.State,
    private val onConnectionChanged: (Boolean) -> Unit = {},
    private val connect: (String, Properties) -> Connection? = { url, properties -> Driver().connect(url, properties) },
) : SqlExecutor {
    private val connections = mutableMapOf<String, Connection>()

    override fun execute(request: JsonObject): JsonObject {
        val database = request.get("database")?.takeUnless { it.isJsonNull }?.asString ?: settings.dbName
        try {
            return execute(request, database)
        } catch (error: SQLException) {
            try {
                connections.remove(database)?.close()
            } catch (closeError: SQLException) {
                error.addSuppressed(closeError)
            }
            onConnectionChanged(connections.isNotEmpty())
            throw error
        }
    }

    private fun execute(request: JsonObject, database: String): JsonObject {
        val sql = request.get("sql")?.asString ?: error("SQL request has no query")
        val connection = connection(database)
        connection.prepareStatement(sql).use { statement ->
            statement.queryTimeout = 30
            request.getAsJsonArray("parameters")?.forEachIndexed { index, value ->
                when {
                    value.isJsonNull -> statement.setObject(index + 1, null)
                    value.isJsonPrimitive && value.asJsonPrimitive.isBoolean -> statement.setBoolean(index + 1, value.asBoolean)
                    value.isJsonPrimitive && value.asJsonPrimitive.isNumber -> statement.setBigDecimal(index + 1, value.asBigDecimal)
                    value.isJsonPrimitive && value.asJsonPrimitive.isString -> statement.setString(index + 1, value.asString)
                    else -> error("Unsupported SQL parameter")
                }
            }
            val maximum = request.get("maxRows")?.takeUnless { it.isJsonNull }?.let {
                val maxRows = it.asBigDecimal.intValueExact()
                require(maxRows >= 0) { "maxRows must be non-negative" }
                if (maxRows > 0) statement.maxRows = maxRows
                maxRows
            }
            statement.executeQuery().use { rows ->
                val columns = JsonArray()
                val metadata = rows.metaData
                for (column in 1..metadata.columnCount) {
                    columns.add(JsonObject().apply { addProperty("name", metadata.getColumnLabel(column)) })
                }
                val values = JsonArray()
                while ((maximum == null || values.size() < maximum) && rows.next()) {
                    val row = JsonArray()
                    for (column in 1..metadata.columnCount) {
                        val value = rows.getObject(column)
                        row.add(
                            when (value) {
                                null -> JsonNull.INSTANCE
                                is Boolean -> JsonPrimitive(value)
                                is BigDecimal -> JsonPrimitive(value.toPlainString())
                                is Number -> JsonPrimitive(value)
                                is ByteArray -> JsonPrimitive(value.toString(Charsets.UTF_8))
                                else -> JsonPrimitive(value.toString())
                            },
                        )
                    }
                    values.add(row)
                }
                return JsonObject().apply {
                    add("columns", columns)
                    add("rows", values)
                    addProperty("rowCount", values.size())
                }
            }
        }
    }

    private fun connection(database: String): Connection {
        connections[database]?.takeIf { !it.isClosed }?.let { return it }
        val host = settings.dbHost
        require(host.isNotBlank()) { "Database host is empty" }
        require(settings.dbPort in 1..65535) { "Invalid database port" }
        val authority = URI("singlestore", null, host.removePrefix("[").removeSuffix("]"), settings.dbPort, "/", null, null)
            .rawAuthority ?: error("Invalid database host")
        val properties = Properties().apply {
            setProperty("user", settings.dbUsername)
            setProperty("password", settings.dbPassword)
            setProperty("sslMode", if (settings.dbSsl) "verify-full" else "disable")
            setProperty("connectTimeout", "10000")
            setProperty("socketTimeout", "30000")
        }
        val encodedDatabase = URLEncoder.encode(database, Charsets.UTF_8).replace("+", "%20")
        return requireNotNull(connect("jdbc:singlestore://$authority/$encodedDatabase", properties)) {
            "SingleStore JDBC driver rejected the connection URL"
        }.also {
            connections[database] = it
            onConnectionChanged(true)
        }
    }

    override fun close() {
        var failure: SQLException? = null
        for (connection in connections.values) {
            try {
                connection.close()
            } catch (error: SQLException) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        connections.clear()
        onConnectionChanged(false)
        failure?.let { throw it }
    }
}
