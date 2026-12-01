package com.singlestore.intellij.query

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.singlestore.intellij.settings.SingleStoreLspSettings
import com.singlestore.intellij.wasm.SingleStoreSqlExecutor
import java.sql.SQLException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

internal fun executeBatch(
    statements: List<String>,
    isCurrent: () -> Boolean,
    execute: (String) -> List<QueryResult>,
    publish: (List<QueryEntry>) -> Unit,
) {
    val entries = mutableListOf<QueryEntry>()
    for (sql in statements) {
        entries.add(QueryEntry(sql))
        publish(entries.toList())
        try {
            check(isCurrent()) { "The connection changed or the project closed; remaining statements were not executed." }
            val results = execute(sql)
            entries[entries.lastIndex] = QueryEntry(sql, results = results)
        } catch (error: Exception) {
            entries[entries.lastIndex] = QueryEntry(sql, error = error.message ?: error.javaClass.simpleName)
            publish(entries.toList())
            return
        }
        publish(entries.toList())
    }
}

@Service(Service.Level.APP)
class SingleStoreQueryService internal constructor(
    private val createSession: (SingleStoreLspSettings.State) -> SingleStoreSqlExecutor = {
        SingleStoreSqlExecutor(it, socketTimeoutMillis = 0)
    },
) : Disposable {
    private val lock = Any()
    private val generation = AtomicLong()
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SingleStore query").apply { isDaemon = true }
    }
    private var running = false
    private var disposed = false
    private var session: SingleStoreSqlExecutor? = null
    private var sessionId: String? = null

    internal fun run(
        connectionId: String,
        settings: SingleStoreLspSettings.State,
        statements: List<String>,
        maxRows: Int,
        isProjectOpen: () -> Boolean = { true },
        publish: (List<QueryEntry>) -> Unit,
    ): CompletableFuture<Unit> {
        require(connectionId.isNotEmpty()) { "Activate a SingleStore connection first." }
        require(statements.isNotEmpty()) { "No SQL statement found." }
        require(maxRows in 1 until Int.MAX_VALUE) { "Result row limit must be a positive integer below ${Int.MAX_VALUE}." }
        synchronized(lock) {
            check(!disposed) { "SingleStore query service stopped." }
            check(!running) { "A SingleStore query is already running." }
            val currentGeneration = generation.get()
            val completion = CompletableFuture<Unit>()
            running = true
            worker.execute {
                var failure: Exception? = null
                try {
                    if (sessionId != connectionId) closeSession()
                    val isCurrent = {
                        generation.get() == currentGeneration && isProjectOpen() &&
                            SingleStoreLspSettings.getInstance().activeId() == connectionId
                    }
                    executeBatch(
                        statements,
                        isCurrent = isCurrent,
                        execute = { sql ->
                            val current = session ?: createSession(settings).also {
                                session = it
                                sessionId = connectionId
                            }
                            try {
                                current.executeUserStatement(sql, maxRows, isCurrent) {
                                    ApplicationManager.getApplication().getService(QueryHistory::class.java).record(sql)
                                }
                            } catch (error: SQLException) {
                                val disconnected = try {
                                    error.sqlState?.startsWith("08") == true || current.isUserSessionClosed()
                                } catch (checkError: SQLException) {
                                    error.addSuppressed(checkError)
                                    true
                                }
                                if (disconnected) closeSession()
                                throw error
                            }
                        },
                        publish = publish,
                    )
                } catch (error: Exception) {
                    failure = error
                    LOG.warn("SingleStore query execution failed", error)
                    try {
                        publish(listOf(QueryEntry("", error = error.message ?: error.javaClass.simpleName)))
                    } catch (publishError: Exception) {
                        error.addSuppressed(publishError)
                    }
                } finally {
                    synchronized(lock) { running = false }
                    if (failure == null) completion.complete(Unit) else completion.completeExceptionally(failure)
                }
            }
            return completion
        }
    }

    fun invalidateConnection() {
        synchronized(lock) {
            generation.incrementAndGet()
            if (!disposed) worker.execute { closeSession() }
        }
    }

    private fun closeSession() {
        val previous = session
        session = null
        sessionId = null
        try {
            previous?.close()
        } catch (error: Exception) {
            LOG.warn("Could not close SingleStore query session", error)
        }
    }

    override fun dispose() {
        synchronized(lock) {
            if (disposed) return
            disposed = true
            generation.incrementAndGet()
            worker.execute { closeSession() }
            worker.shutdown()
        }
    }

    companion object {
        private val LOG = Logger.getInstance(SingleStoreQueryService::class.java)
    }
}
