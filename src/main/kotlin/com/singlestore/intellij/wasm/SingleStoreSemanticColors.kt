package com.singlestore.intellij.wasm

import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.HighlighterColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.fileTypes.PlainSyntaxHighlighter
import com.intellij.openapi.fileTypes.SyntaxHighlighter
import com.intellij.openapi.options.colors.AttributesDescriptor
import com.intellij.openapi.options.colors.ColorDescriptor
import com.intellij.openapi.options.colors.ColorSettingsPage
import com.singlestore.intellij.lsp.SingleStoreSqlFileType
import javax.swing.Icon

internal enum class SemanticTokenColor(
    val tokenType: String,
    val label: String,
    fallback: TextAttributesKey,
) {
    UNKNOWN("unknown", "Unknown", HighlighterColors.TEXT),
    IDENTIFIER("identifier", "Identifier", DefaultLanguageHighlighterColors.IDENTIFIER),
    STRING("string", "String", DefaultLanguageHighlighterColors.STRING),
    NUMBER("number", "Number", DefaultLanguageHighlighterColors.NUMBER),
    OPERATOR("operator", "Operator", DefaultLanguageHighlighterColors.OPERATION_SIGN),
    KEYWORD("keyword", "Keyword", DefaultLanguageHighlighterColors.KEYWORD),
    END_OF_QUERY("end_of_query", "Statement delimiter", DefaultLanguageHighlighterColors.SEMICOLON),
    COMMENT("comment", "Comment", DefaultLanguageHighlighterColors.LINE_COMMENT);

    val key: TextAttributesKey = TextAttributesKey.createTextAttributesKey("SINGLESTORE_SEMANTIC_$name", fallback)

    companion object {
        private val byTokenType = entries.associateBy { it.tokenType }
        fun forTokenType(type: String): SemanticTokenColor? = byTokenType[type]
    }
}

class SingleStoreColorSettingsPage : ColorSettingsPage {
    override fun getDisplayName(): String = "SingleStore SQL"
    override fun getIcon(): Icon = SingleStoreSqlFileType.ICON
    override fun getHighlighter(): SyntaxHighlighter = PlainSyntaxHighlighter()
    override fun getAttributeDescriptors(): Array<AttributesDescriptor> =
        SemanticTokenColor.entries.map { AttributesDescriptor(it.label, it.key) }.toTypedArray()
    override fun getColorDescriptors(): Array<ColorDescriptor> = ColorDescriptor.EMPTY_ARRAY
    override fun getAdditionalHighlightingTagToDescriptorMap(): Map<String, TextAttributesKey> =
        SemanticTokenColor.entries.associate { it.tokenType to it.key }

    override fun getDemoText(): String = """
        <comment>-- SingleStore SQL semantic highlighting</comment>
        <keyword>SELECT</keyword> <identifier>name</identifier>, <string>'example'</string>, <number>42</number>
        <keyword>FROM</keyword> <identifier>users</identifier>
        <keyword>WHERE</keyword> <identifier>id</identifier> <operator>=</operator> <number>1</number><end_of_query>;</end_of_query>
        <unknown>?</unknown>
    """.trimIndent()
}
