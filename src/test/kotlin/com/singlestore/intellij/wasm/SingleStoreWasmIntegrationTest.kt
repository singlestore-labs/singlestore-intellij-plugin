package com.singlestore.intellij.wasm

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.codeInsight.CodeInsightSettings
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import com.singlestore.intellij.lsp.SingleStoreSqlFileType
import com.singlestore.intellij.settings.SingleStoreLspSettings
import com.singlestore.intellij.settings.SingleStoreLspConfigurable
import java.awt.Color
import java.awt.GraphicsEnvironment
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JComboBox
import javax.swing.JPanel
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter

class SingleStoreWasmIntegrationTest : BasePlatformTestCase() {
    override fun shouldRunTest(): Boolean = !GraphicsEnvironment.isHeadless()
    override fun runInDispatchThread(): Boolean = false

    fun testBootstrapAfterInitialBlankPage() {
        checkBootstrapAfterBlankPage(failInstantiation = false)
        checkBootstrapAfterBlankPage(failInstantiation = true)
    }

    private fun checkBootstrapAfterBlankPage(failInstantiation: Boolean) {
        val blankLoaded = CountDownLatch(1)
        val received = CountDownLatch(1)
        val result = AtomicReference<String>()
        val browserRef = AtomicReference<JBCefBrowser>()
        val queryRef = AtomicReference<JBCefJSQuery>()
        try {
            EdtTestUtil.runInEdtAndWait<RuntimeException> {
                val browser = JBCefBrowser.createBuilder().setOffScreenRendering(true).build()
                browserRef.set(browser)
                val query = JBCefJSQuery.create(browser as JBCefBrowserBase)
                queryRef.set(query)
                query.addHandler {
                    result.set(it)
                    received.countDown()
                    null
                }
                browser.jbCefClient.addLoadHandler(object : CefLoadHandlerAdapter() {
                    override fun onLoadEnd(cefBrowser: CefBrowser, frame: CefFrame, httpStatusCode: Int) {
                        if (frame.isMain && frame.url == "about:blank") blankLoaded.countDown()
                    }
                }, browser.cefBrowser)
                browser.createImmediately()
                browser.loadURL("about:blank")
            }
            assertTrue("Initial blank page did not load", blankLoaded.await(30, TimeUnit.SECONDS))
            assertNull("Blank page must not start the host", result.get())

            val runtime = """
                window.runCount = 0;
                window.instantiateCount = 0;
                class Go {
                  constructor() { this.importObject = {}; }
                  async run() { window.runCount++; }
                }
                WebAssembly.instantiate = async bytes => {
                  window.instantiateCount++;
                  if (bytes.length !== 3 || bytes[0] !== 1 || !window.bridgeLoaded) throw new Error("invalid host page");
                  if ($failInstantiation) throw new Error("test bootstrap failure");
                  return { instance: {} };
                };
            """.trimIndent()
            val callback = queryRef.get().inject(
                "JSON.stringify({event: JSON.parse(message), runs: window.runCount, instantiations: window.instantiateCount})",
            )
            EdtTestUtil.runInEdtAndWait<RuntimeException> {
                browserRef.get().loadHTML(
                    wasmHostHtml(wasmHostPageContents(runtime, "window.bridgeLoaded = true;", "AQID"), callback, ""),
                )
            }
            assertTrue("Timed out waiting for bootstrap", received.await(30, TimeUnit.SECONDS))
            val response = JsonParser.parseString(result.get()).asJsonObject
            assertEquals(1, response.get("instantiations").asInt)
            assertEquals(if (failInstantiation) 0 else 1, response.get("runs").asInt)
            val event = response.getAsJsonObject("event")
            if (failInstantiation) assertTrue(event.get("fatal").asString.contains("test bootstrap failure"))
            else assertTrue(event.get("boot").asBoolean)
        } finally {
            EdtTestUtil.runInEdtAndWait<RuntimeException> {
                queryRef.get()?.let(Disposer::dispose)
                browserRef.get()?.let(Disposer::dispose)
            }
        }
    }

    fun testBridgeRefreshTimerConfiguration() {
        val bridge = javaClass.getResourceAsStream("/wasm/bridge.js")!!.reader().use { it.readText() }
        val result = AtomicReference<String>()
        val done = CountDownLatch(1)
        val browserRef = AtomicReference<JBCefBrowser>()
        val queryRef = AtomicReference<JBCefJSQuery>()
        try {
            EdtTestUtil.runInEdtAndWait<RuntimeException> {
                val browser = JBCefBrowser.createBuilder().setOffScreenRendering(true).build()
                browserRef.set(browser)
                val query = JBCefJSQuery.create(browser as JBCefBrowserBase)
                queryRef.set(query)
                query.addHandler {
                    result.set(it)
                    done.countDown()
                    null
                }
                browser.jbCefClient.addLoadHandler(object : CefLoadHandlerAdapter() {
                    override fun onLoadEnd(cefBrowser: CefBrowser, frame: CefFrame, httpStatusCode: Int) {
                        if (!frame.isMain) return
                        val script = """
                            (async () => {
                              let outcome;
                              try {
                                const timers = new Map();
                                let nextTimer = 0, refreshes = 0;
                                const events = [];
                                window.setInterval = (fn, delay) => {
                                  const id = ++nextTimer;
                                  timers.set(id, {fn, delay});
                                  return id;
                                };
                                window.clearInterval = id => timers.delete(id);
                                window.initServer = async () => ({version: "test"});
                                window.getSemanticTokenLegend = () => ({});
                                window.refreshSchema = async () => { refreshes++; return {}; };
                                window.singleStoreHostEvent = message => events.push(JSON.parse(message));
                                function check(condition, message) { if (!condition) throw new Error(message); }
                                async function request(method, extra = {}) {
                                  const id = events.length + 1;
                                  await window.singleStoreRequest({method, id, ...extra});
                                  const response = events.find(event => event.id === id);
                                  check(response, "missing response for " + method);
                                  return response;
                                }
                                await request("initialize", {databaseEnabled: true, schemaRefreshIntervalMinutes: 0});
                                check(refreshes === 1 && timers.size === 0, "Never must still fetch initially");
                                await request("refreshSchema");
                                check(refreshes === 2, "manual refresh must work with Never");
                                for (const minutes of [1, 5, 10, 30]) {
                                  const before = refreshes;
                                  await request("setSchemaRefreshInterval", {minutes});
                                  check(refreshes === before, "changing interval triggered a fetch");
                                  check(timers.size === 1, "expected exactly one timer");
                                  const timer = [...timers.values()][0];
                                  check(timer.delay === minutes * 60000, "wrong timer delay for " + minutes);
                                  timer.fn();
                                  await Promise.resolve();
                                  check(refreshes === before + 1, "timer did not fetch");
                                }
                                const invalid = await request("setSchemaRefreshInterval", {minutes: 2});
                                check(invalid.error && timers.size === 1 && [...timers.values()][0].delay === 1800000,
                                  "invalid interval must fail without replacing the timer");
                                await request("setSchemaRefreshInterval", {minutes: 0});
                                check(timers.size === 0, "Never did not cancel the timer");
                                const before = refreshes;
                                await request("refreshSchema");
                                check(refreshes === before + 1, "manual refresh stopped after disabling periodic refresh");
                                await request("initialize", {databaseEnabled: false, schemaRefreshIntervalMinutes: 1});
                                check(timers.size === 0 && refreshes === before + 1, "offline initialization scheduled a fetch");
                                await request("setSchemaRefreshInterval", {minutes: 5});
                                check(timers.size === 0, "offline interval update scheduled a timer");
                                outcome = "ok";
                              } catch (error) {
                                outcome = String(error) + "\n" + error.stack;
                              }
                              ${query.inject("outcome")}
                            })();
                        """.trimIndent()
                        cefBrowser.executeJavaScript(script, cefBrowser.url, 0)
                    }
                }, browser.cefBrowser)
                browser.createImmediately()
                browser.loadHTML("<!doctype html><meta charset='utf-8'><script>$bridge</script>")
            }
            assertTrue("Timed out waiting for bridge timer test", done.await(30, TimeUnit.SECONDS))
            assertEquals("ok", result.get())
        } finally {
            EdtTestUtil.runInEdtAndWait<RuntimeException> {
                queryRef.get()?.let(Disposer::dispose)
                browserRef.get()?.let(Disposer::dispose)
            }
        }
    }

    fun testCaseInsensitiveKeywordCompletion() {
        val settings = SingleStoreLspSettings.getInstance().state
        val oldActive = settings.activeConnectionId
        val wasm = ApplicationManager.getApplication().getService(SingleStoreWasmService::class.java)
        settings.activeConnectionId = ""
        wasm.restart()
        try {
            for (prefix in listOf("CRE", "cre", "cRe")) {
                val response = wasm.request(JsonObject().apply {
                    addProperty("method", "complete")
                    add("document", JsonObject().apply {
                        addProperty("uri", "file:///case-$prefix.s2db.sql")
                        addProperty("text", prefix)
                    })
                    add("position", JsonObject().apply {
                        addProperty("line", 0)
                        addProperty("character", prefix.length)
                    })
                })
                val labels = response.getAsJsonArray("completions").map { it.asJsonObject.get("label").asString }
                assertTrue("Server omitted CREATE for $prefix: $labels", "CREATE" in labels)
            }
            val context = "SELECT 1 FROM cre"
            val contextResponse = wasm.request(JsonObject().apply {
                addProperty("method", "complete")
                add("document", JsonObject().apply {
                    addProperty("uri", "file:///case-context.s2db.sql")
                    addProperty("text", context)
                })
                add("position", JsonObject().apply {
                    addProperty("line", 0)
                    addProperty("character", context.length)
                })
            })
            assertFalse(contextResponse.getAsJsonArray("completions").any { it.asJsonObject.get("label").asString == "CREATE" })
            EdtTestUtil.runInEdtAndWait<RuntimeException> {
                val completionSettings = CodeInsightSettings.getInstance()
                val oldCaseSensitivity = completionSettings.COMPLETION_CASE_SENSITIVE
                completionSettings.COMPLETION_CASE_SENSITIVE = CodeInsightSettings.ALL
                try {
                    for (prefix in listOf("CRE", "cre", "cRe")) {
                        myFixture.configureByText("case.s2db.sql", "$prefix<caret>")
                        val items = myFixture.completeBasic()
                        assertTrue(
                            "Expected CREATE for $prefix; items=${items?.map { it.lookupString }}, text=${myFixture.editor.document.text}",
                            items?.any { it.allLookupStrings.contains("CREATE") } == true ||
                                myFixture.editor.document.text == "CREATE",
                        )
                    }
                    myFixture.configureByText("case.s2db.sql", "$context<caret>")
                    val contextItems = myFixture.completeBasic()
                    assertFalse(contextItems?.any { "CREATE" in it.allLookupStrings } == true)
                } finally {
                    completionSettings.COMPLETION_CASE_SENSITIVE = oldCaseSensitivity
                }
            }
        } finally {
            wasm.restart()
            settings.activeConnectionId = oldActive
        }
    }

    fun testCommunityWasmAndCompletion() {
        val settings = SingleStoreLspSettings.getInstance().state
        val oldActive = settings.activeConnectionId
        val wasm = ApplicationManager.getApplication().getService(SingleStoreWasmService::class.java)
        settings.activeConnectionId = ""
        wasm.restart()
        try {
            val text = "SELECT "
            val request = JsonObject().apply {
                addProperty("method", "complete")
                add("document", JsonObject().apply {
                    addProperty("uri", "file:///integration.s2db.sql")
                    addProperty("text", text)
                })
                add("position", JsonObject().apply {
                    addProperty("line", 0)
                    addProperty("character", text.length)
                })
            }

            val response = wasm.request(request)
            assertTrue("Expected WASM grammar completions", response.getAsJsonArray("completions").size() > 0)
            val semanticResponse = wasm.request(JsonObject().apply {
                addProperty("method", "tokens")
                add("document", JsonObject().apply {
                    addProperty("uri", "file:///tokens.s2db.sql")
                    addProperty("text", "SELECT 'тест';")
                })
            })
            assertEquals(
                SemanticTokenColor.entries.map { it.tokenType }.toSet(),
                semanticResponse.getAsJsonArray("types").map { it.asString }.toSet(),
            )

            EdtTestUtil.runInEdtAndWait<RuntimeException> {
                val file = myFixture.configureByText("query.s2db.sql", "SEL<caret>")
                assertEquals(SingleStoreSqlFileType.INSTANCE, file.fileType)
                val items = myFixture.completeBasic()
                val textAfterCompletion = myFixture.editor.document.text
                assertTrue(
                    "Expected SELECT completion; items=${items?.map { it.lookupString }}, text=$textAfterCompletion",
                    items?.any { it.lookupString == "SELECT" } == true || textAfterCompletion == "SELECT",
                )
                val highlightedFile = myFixture.configureByText("highlight.s2db.sql", "SELECT 'тест';")
                val highlights = myFixture.doHighlighting()
                assertTrue(
                    "Expected WASM keyword highlighting: $highlights",
                    highlights.any { it.forcedTextAttributesKey == SemanticTokenColor.KEYWORD.key && it.startOffset == 0 },
                )
                assertTrue(
                    "Expected WASM string highlighting: $highlights",
                    highlights.any { it.forcedTextAttributesKey == SemanticTokenColor.STRING.key },
                )
                val editor = myFixture.editor as EditorEx
                val originalScheme = editor.colorsScheme
                val customScheme = EditorColorsManager.getInstance().globalScheme.clone() as EditorColorsScheme
                val keywordColor = Color(12, 34, 56)
                customScheme.setAttributes(SemanticTokenColor.KEYWORD.key, TextAttributes().apply { foregroundColor = keywordColor })
                try {
                    editor.colorsScheme = customScheme
                    val keyword = highlights.first { it.forcedTextAttributesKey == SemanticTokenColor.KEYWORD.key }
                    assertEquals(keywordColor, keyword.getTextAttributes(highlightedFile, editor.colorsScheme)?.foregroundColor)
                } finally {
                    editor.colorsScheme = originalScheme
                }
                val allTokensFile = myFixture.configureByText(
                    "all-tokens.s2db.sql", "SELECT name, 'value', 42 FROM users WHERE id = 1; -- comment\n?",
                )
                val allHighlights = myFixture.doHighlighting()
                val allEditor = myFixture.editor as EditorEx
                val allOriginalScheme = allEditor.colorsScheme
                val allCustomScheme = EditorColorsManager.getInstance().globalScheme.clone() as EditorColorsScheme
                try {
                    SemanticTokenColor.entries.forEachIndexed { index, token ->
                        allCustomScheme.setAttributes(token.key, TextAttributes().apply { foregroundColor = Color(index + 1, 23, 45) })
                    }
                    allEditor.colorsScheme = allCustomScheme
                    SemanticTokenColor.entries.forEachIndexed { index, token ->
                        val highlight = allHighlights.firstOrNull { it.forcedTextAttributesKey == token.key }
                        assertNotNull("Missing ${token.tokenType} semantic highlight: $allHighlights", highlight)
                        assertEquals(Color(index + 1, 23, 45), highlight!!.getTextAttributes(allTokensFile, allEditor.colorsScheme)?.foregroundColor)
                    }
                } finally {
                    allEditor.colorsScheme = allOriginalScheme
                }
                val configurable = SingleStoreLspConfigurable()
                val content = (configurable.createComponent() as JPanel).components.filterIsInstance<JPanel>().single()
                val pattern = content.components.filterIsInstance<JPanel>().first().components.filterIsInstance<JComboBox<*>>().single()
                val oldPattern = settings.fileNamePattern
                try {
                    configurable.reset()
                    pattern.editor.item = "*.ssquery"
                    configurable.apply()
                    val custom = myFixture.configureByText("custom.ssquery", "SEL<caret>")
                    assertEquals(SingleStoreSqlFileType.INSTANCE, custom.fileType)
                    val customItems = myFixture.completeBasic()
                    assertTrue(
                        "Expected SELECT completion for custom pattern",
                        customItems?.any { it.lookupString == "SELECT" } == true || myFixture.editor.document.text == "SELECT",
                    )
                } finally {
                    pattern.editor.item = oldPattern
                    configurable.apply()
                }
            }
        } finally {
            settings.activeConnectionId = oldActive
            wasm.restart()
        }
    }

    fun testSchemaCompletionsThroughHostCallback() {
        val metadata = javaClass.getResourceAsStream("/sample-metadata.json")!!.reader().use {
            JsonParser.parseReader(it).asJsonObject
        }
        val refreshStarted = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val catalogUpdated = CountDownLatch(2)
        val catalog = AtomicReference<List<SchemaObject>>()
        val catalogCount = AtomicInteger()
        val failRefresh = AtomicBoolean()
        val sql = object : SqlExecutor {
            override fun execute(request: JsonObject): JsonObject {
                val query = request.get("sql").asString
                if (failRefresh.get() && query.contains("INFORMATION_SCHEMA.TABLES")) {
                    throw SQLException("Test schema refresh failure")
                }
                if (query == "SELECT DATABASE()") {
                    refreshStarted.countDown()
                    check(releaseRefresh.await(20, TimeUnit.SECONDS)) { "Schema refresh was not released" }
                }
                return metadata.getAsJsonObject(query) ?: error("Unexpected schema query: $query")
            }
            override fun close() = Unit
        }
        val engine = WasmEngine(SingleStoreLspSettings.State(dbHost = "mock", schemaRefreshIntervalMinutes = 0), sql) {
            catalog.set(it)
            catalogCount.incrementAndGet()
            catalogUpdated.countDown()
        }
        try {
            engine.setSchemaRefreshInterval(1)
            engine.setSchemaRefreshInterval(30)
            engine.setSchemaRefreshInterval(0)
            val text = "SELECT * FROM "
            val request = JsonObject().apply {
                addProperty("method", "complete")
                add("document", JsonObject().apply {
                    addProperty("uri", "file:///schema.s2db.sql")
                    addProperty("text", text)
                })
                add("position", JsonObject().apply {
                    addProperty("line", 0)
                    addProperty("character", text.length)
                })
            }
            assertNotNull("Grammar completions should be available during schema refresh", engine.request(request))
            assertTrue("Expected schema refresh to start", refreshStarted.await(10, TimeUnit.SECONDS))
            releaseRefresh.countDown()
            engine.schemaReady.get(30, TimeUnit.SECONDS)
            val items = engine.request(request).getAsJsonArray("completions")
            assertTrue("Expected table from schema refresh", items.any { it.asJsonObject.get("label").asString == "users" })
            val demo = catalog.get().single { it.name == "Databases" }.children.single { it.name == "demo" }
            assertTrue(demo.children.single { it.name == "Tables" }.children.any { it.name == "users" })
            engine.request(JsonObject().apply { addProperty("method", "refreshSchema") })
            assertTrue("Expected manual refresh to publish the catalog", catalogUpdated.await(10, TimeUnit.SECONDS))
            val lastCatalog = catalog.get()
            failRefresh.set(true)
            assertThrows(IllegalStateException::class.java) {
                engine.request(JsonObject().apply { addProperty("method", "refreshSchema") })
            }
            assertSame(lastCatalog, catalog.get())
            assertEquals(2, catalogCount.get())
        } finally {
            releaseRefresh.countDown()
            engine.dispose()
        }
    }

    fun testCompletionTextEditUsesUtf16RangeAndNewText() {
        val original = "😀\nabcdef!"
        val item = JsonParser.parseString(
            """{"range":{"range":{"start":{"line":1,"character":2},"end":{"line":1,"character":5}},"newText":"XYZ"}}""",
        ).asJsonObject
        val edit = completionEdit(item, original, 7)!!
        assertEquals(CompletionEdit(5, 8, "XYZ"), edit)
        EdtTestUtil.runInEdtAndWait<RuntimeException> {
            WriteCommandAction.runWriteCommandAction(project) {
                val document = EditorFactory.getInstance().createDocument("😀\nXYZef!")
                val caret = applyCompletionEdit(document, original, 7, 3, 6, edit)
                assertEquals("😀\nabXYZf!", document.text)
                assertEquals(8, caret)
            }
        }
    }
}
