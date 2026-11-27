package com.singlestore.intellij.wasm

import com.google.gson.JsonObject
import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionProvider
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.CompletionType
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.TextRange
import com.intellij.patterns.PlatformPatterns
import com.intellij.psi.PsiFile
import com.intellij.util.ProcessingContext

private fun service(): SingleStoreWasmService =
    ApplicationManager.getApplication().getService(SingleStoreWasmService::class.java)

private fun document(uri: String, text: String): JsonObject = JsonObject().apply {
    addProperty("uri", uri)
    addProperty("text", text)
}

private fun uri(file: PsiFile): String = file.virtualFile?.url ?: "untitled://${System.identityHashCode(file)}.sql"

private fun offset(text: String, position: JsonObject): Int? {
    val line = position.get("line")?.asInt ?: return null
    val column = position.get("character")?.asInt ?: return null
    if (line < 0 || column < 0) return null
    var start = 0
    repeat(line) {
        val next = text.indexOf('\n', start)
        if (next < 0) return null
        start = next + 1
    }
    val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
    return (start + column).takeIf { it <= end }
}

internal data class CompletionEdit(val start: Int, val end: Int, val text: String)

internal fun completionEdit(item: JsonObject, text: String, caret: Int): CompletionEdit? {
    val edit = item.get("range")?.takeUnless { it.isJsonNull }?.asJsonObject ?: return null
    val range = edit.getAsJsonObject("range")
    val start = offset(text, range.getAsJsonObject("start"))
    val end = offset(text, range.getAsJsonObject("end"))
    require(start != null && end != null && start <= caret && end >= caret) { "Invalid completion edit range" }
    return CompletionEdit(start, end, edit.get("newText").asString)
}

internal fun applyCompletionEdit(
    document: Document, original: String, caret: Int, insertionStart: Int, insertionEnd: Int, edit: CompletionEdit,
): Int {
    val start = minOf(edit.start, insertionStart)
    val prefix = if (edit.start > insertionStart) original.substring(insertionStart, edit.start) else ""
    val end = insertionEnd + edit.end - caret
    require(start <= end && end <= document.textLength) { "Invalid completion insertion range" }
    document.replaceString(start, end, prefix + edit.text)
    return start + prefix.length + edit.text.length
}

class SingleStoreCompletionContributor : CompletionContributor() {
    init {
        extend(CompletionType.BASIC, PlatformPatterns.psiElement(), object : CompletionProvider<CompletionParameters>() {
            override fun addCompletions(parameters: CompletionParameters, context: ProcessingContext, result: CompletionResultSet) {
                val editor = parameters.editor
                val doc = editor.document
                val stamp = doc.modificationStamp
                val text = doc.text
                val caret = parameters.offset.coerceIn(0, text.length)
                val line = doc.getLineNumber(caret)
                val position = JsonObject().apply {
                    addProperty("line", line)
                    addProperty("character", caret - doc.getLineStartOffset(line))
                }
                val request = JsonObject().apply {
                    addProperty("method", "complete")
                    add("document", document(uri(parameters.originalFile), text))
                    add("position", position)
                }
                val response = try {
                    service().request(request)
                } catch (error: ProcessCanceledException) {
                    throw error
                } catch (_: IllegalStateException) {
                    return
                }
                if (doc.modificationStamp != stamp) return
                val items = response.get("completions")?.takeIf { it.isJsonArray }?.asJsonArray ?: return
                for (value in items) {
                    val item = value.asJsonObject
                    val label = item.get("label").asString
                    val edit = completionEdit(item, text, caret)
                    val insert = edit?.text ?: item.get("insertText")?.takeUnless { it.isJsonNull }?.asString?.ifEmpty { label } ?: label
                    var lookup = LookupElementBuilder.create(insert).withPresentableText(label).withLookupString(label)
                    item.get("filterText")?.takeUnless { it.isJsonNull }?.asString?.takeIf { it.isNotEmpty() }?.let {
                        lookup = lookup.withLookupString(it)
                    }
                    item.get("detail")?.takeUnless { it.isJsonNull }?.asString?.takeIf { it.isNotEmpty() }?.let {
                        lookup = lookup.withTypeText(it, true)
                    }
                    if (item.get("deprecated")?.asBoolean == true) lookup = lookup.strikeout()
                    if (edit != null) {
                        lookup = lookup.withInsertHandler { insertion, _ ->
                            val newCaret = applyCompletionEdit(
                                insertion.document, text, caret, insertion.startOffset, insertion.tailOffset, edit,
                            )
                            insertion.editor.caretModel.moveToOffset(newCaret)
                        }
                    }
                    result.addElement(lookup)
                }
            }
        })
    }
}

data class Snapshot(val uri: String, val text: String, val stamp: Long)
data class Highlighting(val snapshot: Snapshot, val tokens: JsonObject)

class SingleStoreSemanticAnnotator : ExternalAnnotator<Snapshot, Highlighting>() {
    override fun collectInformation(file: PsiFile): Snapshot? {
        val doc = file.viewProvider.document ?: return null
        return Snapshot(uri(file), doc.text, doc.modificationStamp)
    }

    override fun doAnnotate(collectedInfo: Snapshot): Highlighting? {
        val request = JsonObject().apply {
            addProperty("method", "tokens")
            add("document", document(collectedInfo.uri, collectedInfo.text))
        }
        return try {
            Highlighting(collectedInfo, service().request(request))
        } catch (error: ProcessCanceledException) {
            throw error
        } catch (_: IllegalStateException) {
            null
        }
    }

    override fun apply(file: PsiFile, annotationResult: Highlighting, holder: AnnotationHolder) {
        val doc = file.viewProvider.document ?: return
        if (doc.modificationStamp != annotationResult.snapshot.stamp) return
        val tokens = annotationResult.tokens.get("data")?.takeIf { it.isJsonArray }?.asJsonArray ?: return
        val types = annotationResult.tokens.get("types")?.takeIf { it.isJsonArray }?.asJsonArray ?: return
        require(tokens.size() % 5 == 0) { "Invalid semantic token data" }
        var line = 0
        var character = 0
        for (i in 0 until tokens.size() step 5) {
            val lineDelta = tokens[i].asInt
            line += lineDelta
            character = if (lineDelta == 0) character + tokens[i + 1].asInt else tokens[i + 1].asInt
            val length = tokens[i + 2].asInt
            val typeIndex = tokens[i + 3].asInt
            if (line !in 0 until doc.lineCount || typeIndex !in 0 until types.size() || character < 0 || length <= 0) continue
            val start = doc.getLineStartOffset(line) + character
            val end = start + length
            if (end > doc.getLineEndOffset(line)) continue
            val attributes = attributes(types[typeIndex].asString) ?: continue
            holder.newSilentAnnotation(HighlightSeverity.INFORMATION).range(TextRange(start, end)).textAttributes(attributes).create()
        }
    }
}

private fun attributes(type: String): TextAttributesKey? = when (type) {
    "identifier" -> DefaultLanguageHighlighterColors.IDENTIFIER
    "string" -> DefaultLanguageHighlighterColors.STRING
    "number" -> DefaultLanguageHighlighterColors.NUMBER
    "operator" -> DefaultLanguageHighlighterColors.OPERATION_SIGN
    "keyword" -> DefaultLanguageHighlighterColors.KEYWORD
    "end_of_query" -> DefaultLanguageHighlighterColors.SEMICOLON
    "comment" -> DefaultLanguageHighlighterColors.LINE_COMMENT
    else -> null
}
