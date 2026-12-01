package com.singlestore.intellij.wasm

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Disposer
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import com.singlestore.intellij.settings.SingleStoreLspSettings
import com.singlestore.intellij.settings.ConnectionListener
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefLoadHandler
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@Service(Service.Level.APP)
class SingleStoreWasmService : Disposable {
    private val lock = Any()
    private var engine: WasmEngine? = null
    private var schemaGeneration = 0L
    private var schema: Pair<String, List<SchemaObject>>? = null
    private val disposed = AtomicBoolean()
    private val status = ConnectionStatusTracker(
        activeId = { SingleStoreLspSettings.getInstance().activeId() },
        onChange = ::publishConnectionChange,
    )

    internal fun request(request: JsonObject): JsonObject {
        val current = synchronized(lock) {
            check(!disposed.get()) { "WASM service stopped" }
            currentEngine()
        }
        return current.request(request)
    }

    private fun currentEngine(): WasmEngine {
        engine?.let { return it }
        val store = SingleStoreLspSettings.getInstance()
        val (id, settings) = synchronized(store) { store.activeId() to store.activeSettings() }
        val sql = SingleStoreSqlExecutor(settings, onConnectionChanged = status.begin(id))
        val generation = ++schemaGeneration
        return WasmEngine(settings, sql) { objects ->
            val changed = synchronized(lock) {
                if (disposed.get() || schemaGeneration != generation || id.isEmpty() || store.activeId() != id) {
                    false
                } else {
                    schema = id to objects
                    true
                }
            }
            if (changed) publishConnectionChange()
        }.also { engine = it }
    }

    fun startActiveConnection() {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                synchronized(lock) {
                    if (!disposed.get() && SingleStoreLspSettings.getInstance().activeId().isNotEmpty()) currentEngine()
                }
            } catch (error: Exception) {
                LOG.warn("Could not start SingleStore connection", error)
                NotificationGroupManager.getInstance().getNotificationGroup("SingleStore WASM")
                    .createNotification("Could not start SingleStore connection: ${error.message}", NotificationType.WARNING)
                    .notify(null)
            }
        }
    }

    fun isConnected(id: String): Boolean = status.isConnected(id)

    fun updateSchemaRefreshInterval() {
        synchronized(lock) {
            if (!disposed.get()) {
                engine?.setSchemaRefreshInterval(SingleStoreLspSettings.getInstance().schemaRefreshIntervalMinutes())
            }
        }
    }

    internal fun schema(id: String): List<SchemaObject>? = synchronized(lock) {
        schema?.takeIf { it.first == id && SingleStoreLspSettings.getInstance().activeId() == id }?.second
    }

    fun refreshSchema() {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                request(JsonObject().apply { addProperty("method", "refreshSchema") })
            } catch (error: Exception) {
                LOG.warn("Could not refresh SingleStore schema", error)
            }
        }
    }

    fun restart() {
        val schemaChanged: Boolean
        synchronized(lock) {
            schemaGeneration++
            schemaChanged = schema != null
            schema = null
            status.reset()
            engine?.dispose()
            engine = null
        }
        if (schemaChanged) publishConnectionChange()
    }

    private fun publishConnectionChange() {
        ApplicationManager.getApplication().messageBus.syncPublisher(ConnectionListener.TOPIC).connectionsChanged()
    }

    fun closeDocument(uri: String) {
        synchronized(lock) { engine?.closeDocument(uri) }
    }

    override fun dispose() {
        disposed.set(true)
        restart()
    }

    companion object {
        private val LOG = Logger.getInstance(SingleStoreWasmService::class.java)
    }
}

internal class ConnectionStatusTracker(
    private val activeId: () -> String,
    private val onChange: () -> Unit,
) {
    private val lock = Any()
    private var generation = 0L
    private var connectedId: String? = null

    fun begin(id: String): (Boolean) -> Unit {
        val currentGeneration = synchronized(lock) { ++generation }
        return { connected ->
            val changed = synchronized(lock) {
                if (generation != currentGeneration || id.isEmpty() || activeId() != id) {
                    false
                } else {
                    val next = if (connected) id else null
                    if (connectedId == next) false else {
                        connectedId = next
                        true
                    }
                }
            }
            if (changed) onChange()
        }
    }

    fun isConnected(id: String): Boolean = synchronized(lock) {
        id.isNotEmpty() && connectedId == id && activeId() == id
    }

    fun reset() {
        val changed = synchronized(lock) {
            generation++
            val wasConnected = connectedId != null
            connectedId = null
            wasConnected
        }
        if (changed) onChange()
    }
}

internal class WasmEngine(
    private val settings: SingleStoreLspSettings.State,
    private val sql: SqlExecutor = SingleStoreSqlExecutor(settings),
    private val onSchemaUpdated: (List<SchemaObject>) -> Unit = {},
) : Disposable {
    private val ready = CompletableFuture<Unit>()
    internal val schemaReady = CompletableFuture<Unit>()
    private val pending = ConcurrentHashMap<Long, CompletableFuture<JsonObject>>()
    private val nextId = AtomicLong()
    private val disposed = AtomicBoolean()
    private val reported = AtomicBoolean()
    private val schemaCapture = SchemaCapture()
    private val intervalLock = Any()
    private var refreshIntervalMinutes = settings.schemaRefreshIntervalMinutes
    private val sqlThread = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SingleStore WASM SQL").apply { isDaemon = true }
    }
    @Volatile private var browser: JBCefBrowser? = null
    private var events: JBCefJSQuery? = null
    private var sqlQuery: JBCefJSQuery? = null

    init {
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val runtime = resource("wasm_exec.js").toString(Charsets.UTF_8)
                val bridge = resource("bridge.js").toString(Charsets.UTF_8)
                val binary = Base64.getEncoder().encodeToString(resource("server.wasm"))
                val html = wasmHostPageContents(runtime, bridge, binary)
                ApplicationManager.getApplication().invokeLater {
                    if (!disposed.get()) createBrowser(html)
                }
            } catch (error: Exception) {
                fail(error)
            } catch (error: LinkageError) {
                fail(error)
            }
        }
    }

    private fun resource(name: String): ByteArray =
        javaClass.getResourceAsStream("/wasm/$name")?.use { it.readBytes() }
            ?: error("Missing bundled WASM resource: $name")

    private fun createBrowser(html: String) {
        try {
            check(JBCefApp.isSupported()) { "JCEF is unavailable in this IDE runtime" }
            val current = JBCefBrowser.createBuilder().setOffScreenRendering(true).build()
            browser = current
            val eventQuery = JBCefJSQuery.create(current as JBCefBrowserBase)
            events = eventQuery
            eventQuery.addHandler { message ->
                handleEvent(message)
                null
            }
            val databaseQuery = JBCefJSQuery.create(current as JBCefBrowserBase)
            sqlQuery = databaseQuery
            databaseQuery.addHandler { message ->
                handleSql(message)
                null
            }
            current.jbCefClient.addLoadHandler(object : CefLoadHandlerAdapter() {
                override fun onLoadError(
                    cefBrowser: CefBrowser, frame: CefFrame, errorCode: CefLoadHandler.ErrorCode,
                    errorText: String, failedUrl: String,
                ) {
                    if (frame.isMain && !disposed.get() &&
                        !(errorCode == CefLoadHandler.ErrorCode.ERR_ABORTED && failedUrl == "about:blank")
                    ) {
                        fail(IllegalStateException("WASM host failed to load: $errorText"))
                    }
                }
            }, current.cefBrowser)
            current.createImmediately()
            current.loadHTML(wasmHostHtml(html, eventQuery.inject("message"), databaseQuery.inject("message")))
        } catch (error: Exception) {
            fail(error)
        } catch (error: LinkageError) {
            fail(error)
        }
    }

    private fun handleEvent(message: String) {
        try {
            val event = JsonParser.parseString(message).asJsonObject
            if (event.has("boot")) {
                val request = JsonObject().apply {
                    addProperty("method", "initialize")
                    addProperty("databaseEnabled", settings.dbHost.isNotBlank())
                    addProperty("schemaRefreshIntervalMinutes", synchronized(intervalLock) { refreshIntervalMinutes })
                }
                dispatch(request).whenComplete { _, error ->
                    if (error == null) ready.complete(Unit) else fail(error)
                }
            } else if (event.has("fatal")) {
                fail(IllegalStateException(event.get("fatal").asString))
            } else if (event.has("schemaRefreshed")) {
                try {
                    val objects = schemaCapture.commit(event.get("schemaRefreshed").asLong)
                    onSchemaUpdated(objects)
                } catch (error: Exception) {
                    LOG.warn("Could not display SingleStore schema", error)
                    notifyUser("Could not display SingleStore schema: ${error.message}")
                }
                schemaReady.complete(Unit)
                ApplicationManager.getApplication().invokeLater {
                    if (!disposed.get()) {
                        ProjectManager.getInstance().openProjects.forEach {
                            if (!it.isDisposed) DaemonCodeAnalyzer.getInstance(it).restart()
                        }
                    }
                }
            } else if (event.has("schemaRefreshFailed")) {
                schemaCapture.discard(event.get("schemaRefreshFailed").asLong)
                notifyUser(event.get("warning").asString)
            } else if (event.has("warning")) {
                notifyUser(event.get("warning").asString)
            } else {
                val future = pending.remove(event.get("id").asLong) ?: return
                if (event.has("error")) future.completeExceptionally(IllegalStateException(event.get("error").asString))
                else future.complete(event.getAsJsonObject("result"))
            }
        } catch (error: Exception) {
            fail(error)
        }
    }

    private fun handleSql(message: String) {
        try {
            val payload = JsonParser.parseString(message).asJsonObject
            val id = payload.get("id").asLong
            if (disposed.get()) return
            sqlThread.execute {
                try {
                    val request = payload.getAsJsonObject("request")
                    val result = sql.execute(request)
                    payload.get("schemaRefreshId")?.let { schemaCapture.capture(it.asLong, request, result) }
                    executeScript("window.singleStoreSqlResult($id, $result, null)")
                } catch (error: Exception) {
                    LOG.warn("SingleStore schema query failed", error)
                    val text = com.google.gson.JsonPrimitive(error.message ?: error.javaClass.simpleName)
                    executeScript("window.singleStoreSqlResult($id, null, $text)")
                }
            }
        } catch (error: RejectedExecutionException) {
            if (!disposed.get()) fail(error)
        } catch (error: Exception) {
            fail(error)
        }
    }

    private fun dispatch(request: JsonObject): CompletableFuture<JsonObject> {
        val id = nextId.incrementAndGet()
        val result = CompletableFuture<JsonObject>()
        if (disposed.get()) return result.apply { completeExceptionally(IllegalStateException("WASM host stopped")) }
        request.addProperty("id", id)
        pending[id] = result
        result.whenComplete { _, _ -> pending.remove(id, result) }
        if (disposed.get()) {
            result.completeExceptionally(IllegalStateException("WASM host stopped"))
            return result
        }
        executeScript("window.singleStoreRequest($request)")
        return result
    }

    fun setSchemaRefreshInterval(minutes: Int) {
        synchronized(intervalLock) {
            refreshIntervalMinutes = minutes
            ready.thenRun {
                synchronized(intervalLock) {
                    if (!disposed.get()) {
                        dispatch(JsonObject().apply {
                            addProperty("method", "setSchemaRefreshInterval")
                            addProperty("minutes", refreshIntervalMinutes)
                        }).whenComplete { _, error ->
                            if (error != null && !disposed.get()) {
                                notifyUser("Could not update schema refresh interval: ${error.message}")
                            }
                        }
                    }
                }
            }.exceptionally { error ->
                if (!disposed.get() && !ready.isCompletedExceptionally) {
                    notifyUser("Could not update schema refresh interval: ${error.message}")
                }
                null
            }
        }
    }

    private fun executeScript(script: String) {
        val current = browser
        if (disposed.get()) return
        if (current == null) {
            fail(IllegalStateException("WASM host is not running"))
            return
        }
        current.cefBrowser.executeJavaScript(script, current.cefBrowser.url, 0)
    }

    fun request(request: JsonObject): JsonObject {
        var sent: CompletableFuture<JsonObject>? = null
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            waitFor(ready, deadline)
            sent = dispatch(request)
            return waitFor(sent, deadline)
        } catch (error: java.util.concurrent.ExecutionException) {
            val cause = error.cause ?: error
            notifyUser("SingleStore WASM failed: ${cause.message}")
            throw IllegalStateException("SingleStore WASM request failed", cause)
        } catch (error: IllegalStateException) {
            notifyUser(error.message ?: "SingleStore WASM request failed")
            throw error
        } finally {
            sent?.cancel(false)
        }
    }

    fun closeDocument(uri: String) {
        ready.thenRun {
            val request = JsonObject().apply {
                addProperty("method", "close")
                addProperty("uri", uri)
            }
            dispatch(request).exceptionally {
                if (!disposed.get()) LOG.warn("Could not release SingleStore document", it)
                null
            }
        }
    }

    private fun <T> waitFor(future: CompletableFuture<T>, deadline: Long): T {
        while (true) {
            ProgressManager.checkCanceled()
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw IllegalStateException("SingleStore WASM request timed out")
            try {
                return future.get(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)
            } catch (_: TimeoutException) {
                // Check IDE cancellation between waits.
            }
        }
    }

    private fun fail(error: Throwable) {
        LOG.warn("SingleStore WASM host failed", error)
        ready.completeExceptionally(error)
        schemaReady.completeExceptionally(error)
        pending.values.forEach { it.completeExceptionally(error) }
        pending.clear()
        if (!disposed.get()) notifyUser("SingleStore WASM failed: ${error.message}")
    }

    private fun notifyUser(message: String) {
        LOG.warn(message)
        if (reported.compareAndSet(false, true)) {
            NotificationGroupManager.getInstance().getNotificationGroup("SingleStore WASM")
                .createNotification(message, NotificationType.WARNING).notify(null)
        }
    }

    override fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        val error = IllegalStateException("WASM host stopped")
        ready.completeExceptionally(error)
        schemaReady.completeExceptionally(error)
        pending.values.forEach { it.completeExceptionally(error) }
        pending.clear()
        sqlThread.execute {
            try {
                sql.close()
            } catch (error: Exception) {
                LOG.warn("Could not close SingleStore schema connection", error)
            }
        }
        sqlThread.shutdown()
        ApplicationManager.getApplication().invokeLater {
            events?.let(Disposer::dispose)
            sqlQuery?.let(Disposer::dispose)
            browser?.let(Disposer::dispose)
            browser = null
        }
    }

    companion object {
        private val LOG = Logger.getInstance(WasmEngine::class.java)
    }
}

internal fun wasmHostPageContents(runtime: String, bridge: String, binary: String): String =
    "<!doctype html><meta charset='utf-8'><script>$runtime</script>" +
        "<script>$bridge</script><script>const wasmData='$binary';</script>"

internal fun wasmHostHtml(contents: String, eventCallback: String, sqlCallback: String): String {
    val bootstrap = """
        window.singleStoreHostEvent = message => { $eventCallback };
        window.singleStoreHostSql = message => { $sqlCallback };
        (async () => {
          try {
            const bytes = Uint8Array.from(atob(wasmData), c => c.charCodeAt(0));
            const go = new Go();
            const { instance } = await WebAssembly.instantiate(bytes, go.importObject);
            void go.run(instance).catch(error => singleStoreHostEvent(JSON.stringify({fatal: String(error)})));
            singleStoreHostEvent(JSON.stringify({boot: true}));
          } catch (error) {
            singleStoreHostEvent(JSON.stringify({fatal: String(error)}));
          }
        })();
    """.trimIndent()
    return "$contents<script>$bootstrap</script>"
}
