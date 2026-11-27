package com.singlestore.intellij.wasm

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.EditorFactory
import com.intellij.testFramework.EdtTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.singlestore.intellij.lsp.SingleStoreSqlFileType
import com.singlestore.intellij.settings.SingleStoreLspSettings
import java.awt.GraphicsEnvironment
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SingleStoreWasmIntegrationTest : BasePlatformTestCase() {
    override fun shouldRunTest(): Boolean = !GraphicsEnvironment.isHeadless()
    override fun runInDispatchThread(): Boolean = false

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

            EdtTestUtil.runInEdtAndWait<RuntimeException> {
                val file = myFixture.configureByText("query.s2db.sql", "SEL<caret>")
                assertEquals(SingleStoreSqlFileType.INSTANCE, file.fileType)
                val items = myFixture.completeBasic()
                val textAfterCompletion = myFixture.editor.document.text
                assertTrue(
                    "Expected SELECT completion; items=${items?.map { it.lookupString }}, text=$textAfterCompletion",
                    items?.any { it.lookupString == "SELECT" } == true || textAfterCompletion == "SELECT",
                )
                myFixture.configureByText("highlight.s2db.sql", "SELECT 'тест';")
                val highlights = myFixture.doHighlighting()
                assertTrue(
                    "Expected WASM keyword highlighting: $highlights",
                    highlights.any { it.forcedTextAttributesKey == DefaultLanguageHighlighterColors.KEYWORD && it.startOffset == 0 },
                )
                assertTrue(
                    "Expected WASM string highlighting: $highlights",
                    highlights.any { it.forcedTextAttributesKey == DefaultLanguageHighlighterColors.STRING },
                )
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
        val sql = object : SqlExecutor {
            override fun execute(request: JsonObject): JsonObject {
                val query = request.get("sql").asString
                if (query == "SELECT DATABASE()") {
                    refreshStarted.countDown()
                    check(releaseRefresh.await(20, TimeUnit.SECONDS)) { "Schema refresh was not released" }
                }
                return metadata.getAsJsonObject(query) ?: error("Unexpected schema query: $query")
            }
            override fun close() = Unit
        }
        val engine = WasmEngine(SingleStoreLspSettings.State(dbHost = "mock"), sql)
        try {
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
