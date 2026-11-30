package com.singlestore.intellij.wasm

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SchemaCatalogTest {
    private val metadata = javaClass.getResourceAsStream("/sample-metadata.json")!!.reader().use {
        JsonParser.parseReader(it).asJsonObject
    }

    @Test
    fun buildsObjectsFromCapturedMetadata() {
        val capture = SchemaCapture()
        for ((sql, result) in metadata.entrySet()) {
            capture.capture(1, request(sql), result.asJsonObject)
        }
        val catalog = capture.commit(1)
        fun List<SchemaObject>.named(name: String) = single { it.name == name }
        val demo = catalog.named("Databases").children.named("demo")
        val users = demo.children.named("Tables").children.named("users")
        assertEquals("bigint", users.children.named("Columns").children.named("id").detail)
        assertEquals("id", users.children.named("Indexes").children.named("PRIMARY").children.single().name)
        assertEquals("VIEW", demo.children.named("Views").children.named("active_users").detail)
        assertEquals("customer_id", demo.children.named("Functions").children.named("customer_total")
            .children.named("Parameters").children.single().name)
        assertEquals("orders_pipeline", demo.children.named("Pipelines").children.single().name)
        assertEquals("vector_tools", demo.children.named("Extensions").children.single().name)
        assertEquals("recent_orders", demo.children.named("Result Tables").children.single().name)
        assertEquals("leaf-a.demo.local:3306", catalog.named("Hosts").children.named("Leaves").children.first().name)
        assertTrue(catalog.named("Users").children.any { it.name == "demo_admin" })
    }

    @Test
    fun refreshDiscardsPartialResultsAndDoesNotReuseStaleRows() {
        val capture = SchemaCapture()
        capture.capture(1, request("SELECT SCHEMA_NAME FROM INFORMATION_SCHEMA.SCHEMATA"),
            metadata.getAsJsonObject("SELECT SCHEMA_NAME FROM INFORMATION_SCHEMA.SCHEMATA"))
        val initial = capture.commit(1)
        capture.capture(2, request("SELECT TABLE_SCHEMA, TABLE_NAME, TABLE_TYPE FROM INFORMATION_SCHEMA.TABLES"),
            metadata.getAsJsonObject("SELECT TABLE_SCHEMA, TABLE_NAME, TABLE_TYPE FROM INFORMATION_SCHEMA.TABLES"))
        capture.discard(2)
        assertEquals(3, initial.single().children.size)
        capture.capture(3, request("select schema_name from information_schema.schemata"),
            JsonParser.parseString("""{"rows":[["new_db"]]}""").asJsonObject)
        val next = capture.commit(3)
        assertEquals("new_db", next.single().children.single().name)
        assertFalse(next.single().children.single().children.any { it.name == "Tables" })
        capture.capture(4, request("SELECT TABLE_SCHEMA, TABLE_NAME, TABLE_TYPE FROM INFORMATION_SCHEMA.TABLES"),
            metadata.getAsJsonObject("SELECT TABLE_SCHEMA, TABLE_NAME, TABLE_TYPE FROM INFORMATION_SCHEMA.TABLES"))
        assertThrows(IllegalStateException::class.java) { capture.commit(4) }
        capture.capture(5, request("SELECT SCHEMA_NAME FROM INFORMATION_SCHEMA.SCHEMATA"), JsonObject())
        assertThrows(IllegalStateException::class.java) { capture.commit(5) }
    }

    private fun request(sql: String) = JsonObject().apply { addProperty("sql", sql) }
}
