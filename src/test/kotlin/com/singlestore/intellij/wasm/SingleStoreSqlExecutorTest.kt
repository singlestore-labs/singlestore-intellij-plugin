package com.singlestore.intellij.wasm

import com.google.gson.JsonObject
import com.singlestore.intellij.settings.SingleStoreLspSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLException

class SingleStoreSqlExecutorTest {
    @Test
    fun ignoresStatusFromOldConnections() {
        var active = "first"
        var notifications = 0
        val status = ConnectionStatusTracker({ active }) { notifications++ }
        val first = status.begin("first")
        first(true)
        assertTrue(status.isConnected("first"))
        active = "second"
        assertFalse(status.isConnected("first"))
        status.reset()
        val second = status.begin("second")
        first(true)
        assertFalse(status.isConnected("first"))
        assertFalse(status.isConnected("second"))
        second(true)
        first(false)
        assertTrue(status.isConnected("second"))
        second(false)
        assertFalse(status.isConnected("second"))
        assertEquals(4, notifications)
    }

    @Test
    fun failedConnectionDoesNotReportConnected() {
        val changes = mutableListOf<Boolean>()
        val executor = SingleStoreSqlExecutor(
            SingleStoreLspSettings.State(dbHost = "example", dbUsername = "user"),
            onConnectionChanged = changes::add,
            connect = { _, _ -> throw SQLException("Connection refused") },
        )
        val request = JsonObject().apply { addProperty("sql", "SELECT 1") }
        assertThrows(SQLException::class.java) { executor.execute(request) }
        assertEquals(listOf(false), changes)
        executor.close()
    }

    @Test
    fun reportsActualConnectionLifecycle() {
        val changes = mutableListOf<Boolean>()
        var failQuery = false
        var connectionCount = 0
        val metadata = proxy<ResultSetMetaData> { method ->
            when (method) {
                "getColumnCount" -> 0
                else -> error("Unexpected metadata call: $method")
            }
        }
        val rows = proxy<ResultSet> { method ->
            when (method) {
                "getMetaData" -> metadata
                "next" -> false
                "close" -> null
                else -> error("Unexpected result set call: $method")
            }
        }
        val statement = proxy<PreparedStatement> { method ->
            when (method) {
                "setQueryTimeout", "close" -> null
                "executeQuery" -> if (failQuery) throw SQLException("Disconnected") else rows
                else -> error("Unexpected statement call: $method")
            }
        }
        val executor = SingleStoreSqlExecutor(
            SingleStoreLspSettings.State(dbHost = "example", dbUsername = "user"),
            onConnectionChanged = changes::add,
            connect = { _, _ ->
                connectionCount++
                var closed = false
                proxy<Connection> { method ->
                    when (method) {
                        "prepareStatement" -> statement
                        "isClosed" -> closed
                        "close" -> { closed = true; null }
                        else -> error("Unexpected connection call: $method")
                    }
                }
            },
        )
        val request = JsonObject().apply { addProperty("sql", "SELECT 1") }
        executor.execute(request)
        assertEquals(listOf(true), changes)
        failQuery = true
        assertThrows(SQLException::class.java) { executor.execute(request) }
        assertEquals(listOf(true, false), changes)
        failQuery = false
        executor.execute(request)
        executor.close()
        assertEquals(2, connectionCount)
        assertEquals(listOf(true, false, true, false), changes)
    }

    private inline fun <reified T> proxy(crossinline call: (String) -> Any?): T =
        T::class.java.cast(Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            call(method.name)
        })
}
