package com.singlestore.intellij.wasm

import com.intellij.application.options.colors.highlighting.HighlightData
import com.intellij.application.options.colors.highlighting.HighlightsExtractor
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.colors.impl.EditorColorsSchemeImpl
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.options.colors.ColorSettingsPages
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Color
import org.jdom.Element

class SingleStoreSemanticColorsTest : BasePlatformTestCase() {
    fun testColorSettingsPageAndSchemeOverrides() {
        val page = ColorSettingsPages.getInstance().registeredPages.filterIsInstance<SingleStoreColorSettingsPage>().single()
        val types = setOf("unknown", "identifier", "string", "number", "operator", "keyword", "end_of_query", "comment")
        val tags = page.additionalHighlightingTagToDescriptorMap
        assertEquals(types, tags.keys)
        assertEquals(types.size, page.attributeDescriptors.size)
        assertEquals(tags.values.toSet(), page.attributeDescriptors.map { it.key }.toSet())
        val previewHighlights = mutableListOf<HighlightData>()
        val preview = HighlightsExtractor(tags).extractHighlights(page.demoText, previewHighlights)
        assertEquals(tags.values.toSet(), previewHighlights.map { it.highlightKey }.toSet())
        assertFalse(preview.contains("<end_of_query>"))

        val scheme = EditorColorsManager.getInstance().globalScheme.clone() as EditorColorsScheme
        val keyword = tags.getValue("keyword")
        val string = tags.getValue("string")
        for (key in tags.values) {
            assertEquals(scheme.getAttributes(key.fallbackAttributeKey), scheme.getAttributes(key))
        }
        assertEquals(scheme.getAttributes(DefaultLanguageHighlighterColors.KEYWORD), scheme.getAttributes(keyword))
        assertEquals(scheme.getAttributes(DefaultLanguageHighlighterColors.STRING), scheme.getAttributes(string))
        val custom = TextAttributes().apply { foregroundColor = Color(12, 34, 56) }
        scheme.setAttributes(keyword, custom)
        assertEquals(custom.foregroundColor, scheme.getAttributes(keyword).foregroundColor)
        assertEquals(scheme.getAttributes(DefaultLanguageHighlighterColors.STRING), scheme.getAttributes(string))
        assertEquals(scheme.getAttributes(DefaultLanguageHighlighterColors.KEYWORD), EditorColorsManager.getInstance().globalScheme.getAttributes(keyword))
        val saved = Element("scheme")
        (scheme as EditorColorsSchemeImpl).writeExternal(saved)
        val restored = EditorColorsSchemeImpl(EditorColorsManager.getInstance().globalScheme)
        restored.readExternal(saved)
        assertEquals(custom.foregroundColor, restored.getAttributes(keyword).foregroundColor)
    }
}
