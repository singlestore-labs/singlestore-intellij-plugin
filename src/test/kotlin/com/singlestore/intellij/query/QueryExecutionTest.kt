package com.singlestore.intellij.query

import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.replaceService
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.singlestore.intellij.settings.SingleStoreLspSettings
import com.singlestore.intellij.wasm.SingleStoreSqlExecutor
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.Statement
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*

class QueryExecutionTest : BasePlatformTestCase() {
    fun testJdbcResultsLimitsUpdatesAndPersistentSession() {
        val connectionCount = AtomicInteger()
        val statementLimits = mutableListOf<Int>()
        val sqlCalls = mutableListOf<String>()
        val executor = SingleStoreSqlExecutor(
            SingleStoreLspSettings.State(dbHost = "example", dbUsername = "user"),
            connect = { _, _ ->
                connectionCount.incrementAndGet()
                var closed = false
                proxy<Connection> { method, _ ->
                    when (method) {
                        "isClosed" -> closed
                        "close" -> { closed = true; null }
                        "createStatement" -> {
                            var result = 0
                            var sql = ""
                            proxy<Statement> { call, args ->
                                when (call) {
                                    "setMaxRows" -> { statementLimits.add(args!![0] as Int); null }
                                    "execute" -> {
                                        sql = args!![0] as String
                                        sqlCalls.add(sql)
                                        if (sql == "bad") throw SQLException("syntax error", "42000")
                                        true
                                    }
                                    "getResultSet" -> {
                                        val metadata = proxy<ResultSetMetaData> { name, values ->
                                            when (name) {
                                                "getColumnCount" -> 2
                                                "getColumnLabel" -> if (values!![0] == 1) "id" else "value"
                                                else -> error("Unexpected metadata call: $name")
                                            }
                                        }
                                        var row = 0
                                        proxy<ResultSet> { name, values ->
                                            when (name) {
                                                "getMetaData" -> metadata
                                                "next" -> ++row <= if (sql == "one") 3 else 2
                                                "getObject" -> if (values!![0] == 1) row else if (row == 1) null else "text"
                                                "close" -> null
                                                else -> error("Unexpected result set call: $name")
                                            }
                                        }
                                    }
                                    "getMoreResults" -> { result++; false }
                                    "getUpdateCount" -> if (result == 1) 7 else -1
                                    "close" -> null
                                    else -> error("Unexpected statement call: $call")
                                }
                            }
                        }
                        else -> error("Unexpected connection call: $method")
                    }
                }
            },
        )
        try {
            val first = executor.executeUserStatement("one", 2)
            assertEquals(
                QueryResult.Rows(listOf("id", "value"), listOf(listOf("1", null), listOf("2", "text")), true),
                first[0],
            )
            assertEquals(QueryResult.Update(7), first[1])
            assertThrows(SQLException::class.java) { executor.executeUserStatement("bad", 2) }
            val second = executor.executeUserStatement("two", 2)[0] as QueryResult.Rows
            assertFalse(second.truncated)
            assertEquals(2, second.rows.size)
            assertEquals(1, connectionCount.get())
            assertEquals(listOf(3, 3, 3), statementLimits)
            assertEquals(listOf("one", "bad", "two"), sqlCalls)
        } finally {
            executor.close()
        }
    }

    fun testBatchStopsOnErrorOrConnectionChange() {
        val calls = mutableListOf<String>()
        val updates = mutableListOf<List<QueryEntry>>()
        executeBatch(listOf("first", "bad", "never"), { true }, {
            calls.add(it)
            if (it == "bad") throw SQLException("syntax error")
            listOf(QueryResult.Update(1))
        }, updates::add)
        assertEquals(listOf("first", "bad"), calls)
        assertEquals("syntax error", updates.last().last().error)
        assertEquals(QueryResult.Update(1), updates.last().first().results!!.single())

        calls.clear()
        executeBatch(listOf("first", "never"), { calls.isEmpty() }, {
            calls.add(it)
            emptyList()
        }, updates::add)
        assertEquals(listOf("first"), calls)
        assertTrue(updates.last().last().error!!.contains("connection changed"))
    }

    fun testQueryServiceReusesSessionUntilConnectionChanges() {
        val settings = SingleStoreLspSettings.getInstance()
        val oldActive = settings.state.activeConnectionId
        val opened = AtomicInteger()
        val closed = AtomicInteger()
        val sessionsClosed = CountDownLatch(2)
        val executed = AtomicInteger()
        val service = SingleStoreQueryService { state ->
            SingleStoreSqlExecutor(state, connect = { _, _ ->
                opened.incrementAndGet()
                proxy<Connection> { name, _ ->
                    when (name) {
                        "isClosed" -> false
                        "close" -> { closed.incrementAndGet(); sessionsClosed.countDown(); null }
                        "createStatement" -> proxy<Statement> { method, _ ->
                            when (method) {
                                "setMaxRows", "close" -> null
                                "execute" -> { executed.incrementAndGet(); false }
                                "getUpdateCount" -> -1
                                else -> error("Unexpected statement call: $method")
                            }
                        }
                        else -> error("Unexpected connection call: $name")
                    }
                }
            })
        }
        fun runOnce() {
            val failure = AtomicReference<String?>()
            service.run("test", SingleStoreLspSettings.State(dbHost = "example"), listOf("select 1"), 200) {
                failure.set(it.lastOrNull()?.error)
            }.get(5, TimeUnit.SECONDS)
            assertNull(failure.get())
        }
        try {
            settings.state.activeConnectionId = "test"
            runOnce()
            runOnce()
            assertEquals(1, opened.get())
            service.invalidateConnection()
            runOnce()
            assertEquals(2, opened.get())
            assertEquals(3, executed.get())
        } finally {
            settings.state.activeConnectionId = oldActive
            service.dispose()
        }
        assertTrue(sessionsClosed.await(5, TimeUnit.SECONDS))
        assertEquals(opened.get(), closed.get())
    }

    fun testConnectionChangeWhileConnectingPreventsExecution() {
        val settings = SingleStoreLspSettings.getInstance()
        val oldActive = settings.state.activeConnectionId
        val connecting = CountDownLatch(1)
        val allowConnect = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val executed = AtomicInteger()
        val entries = AtomicReference<List<QueryEntry>>()
        val service = SingleStoreQueryService { state ->
            SingleStoreSqlExecutor(state, connect = { _, _ ->
                connecting.countDown()
                check(allowConnect.await(5, TimeUnit.SECONDS))
                proxy<Connection> { method, _ ->
                    when (method) {
                        "isClosed" -> false
                        "close" -> { closed.countDown(); null }
                        "createStatement" -> { executed.incrementAndGet(); error("Must not execute") }
                        else -> error("Unexpected connection call: $method")
                    }
                }
            })
        }
        try {
            settings.state.activeConnectionId = "test"
            val completion = service.run("test", SingleStoreLspSettings.State(dbHost = "example"), listOf("DELETE FROM t", "SELECT 1"), 200) {
                entries.set(it)
            }
            assertTrue(connecting.await(5, TimeUnit.SECONDS))
            service.invalidateConnection()
            allowConnect.countDown()
            completion.get(5, TimeUnit.SECONDS)
            assertEquals(0, executed.get())
            assertTrue(entries.get().last().error!!.contains("connection changed"))
            assertTrue(closed.await(5, TimeUnit.SECONDS))
        } finally {
            allowConnect.countDown()
            settings.state.activeConnectionId = oldActive
            service.dispose()
        }
    }

    fun testHistoryRecordsAttemptedStatementsIncludingFailures() {
        val settings = SingleStoreLspSettings.getInstance()
        val oldActive = settings.state.activeConnectionId
        val history = QueryHistory()
        ApplicationManager.getApplication().replaceService(QueryHistory::class.java, history, testRootDisposable)
        val service = SingleStoreQueryService { state ->
            SingleStoreSqlExecutor(state, connect = { _, _ ->
                proxy<Connection> { method, _ ->
                    when (method) {
                        "isClosed" -> false
                        "close" -> null
                        "createStatement" -> proxy<Statement> { call, args ->
                            when (call) {
                                "setMaxRows", "close" -> null
                                "execute" -> {
                                    if (args!![0] == "bad") throw SQLException("syntax error", "42000")
                                    false
                                }
                                "getUpdateCount" -> -1
                                else -> error("Unexpected statement call: $call")
                            }
                        }
                        else -> error("Unexpected connection call: $method")
                    }
                }
            })
        }
        try {
            settings.state.activeConnectionId = "test"
            fun run(sql: List<String>) = service.run("test", SingleStoreLspSettings.State(dbHost = "example"), sql, 200) {}.get(5, TimeUnit.SECONDS)
            run(listOf("first", "bad", "never"))
            assertEquals(listOf("bad", "first"), history.entries().map { it.sql })
            run(listOf("first"))
            assertEquals(listOf("first", "bad", "first"), history.entries().map { it.sql })
            assertTrue(QueryHistory().entries().isEmpty())
            val failingService = SingleStoreQueryService { state ->
                SingleStoreSqlExecutor(state, connect = { _, _ -> throw SQLException("connection failed", "08001") })
            }
            try {
                failingService.run("test", SingleStoreLspSettings.State(dbHost = "example"), listOf("not sent"), 200) {}.get(5, TimeUnit.SECONDS)
                assertEquals(listOf("first", "bad", "first"), history.entries().map { it.sql })
            } finally {
                failingService.dispose()
            }
        } finally {
            settings.state.activeConnectionId = oldActive
            service.dispose()
        }
    }

    private inline fun <reified T> proxy(crossinline call: (String, Array<out Any?>?) -> Any?): T =
        T::class.java.cast(Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            call(method.name, args)
        })
}
