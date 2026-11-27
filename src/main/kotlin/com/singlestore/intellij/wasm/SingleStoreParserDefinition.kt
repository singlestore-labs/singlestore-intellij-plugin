package com.singlestore.intellij.wasm

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.extapi.psi.PsiFileBase
import com.intellij.lang.ASTNode
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiParser
import com.intellij.lexer.Lexer
import com.intellij.lexer.LexerBase
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.project.Project
import com.intellij.psi.FileViewProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.TokenType
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet
import com.singlestore.intellij.lsp.SingleStoreSqlFileType
import com.singlestore.intellij.lsp.SingleStoreSqlLanguage

private val FILE = IFileElementType(SingleStoreSqlLanguage)
private val TOKEN = IElementType("SQL_TOKEN", SingleStoreSqlLanguage)

class SingleStoreParserDefinition : ParserDefinition {
    override fun createLexer(project: Project?): Lexer = SingleStoreLexer()
    override fun createParser(project: Project?): PsiParser = PsiParser { root, builder ->
        val marker = builder.mark()
        while (!builder.eof()) builder.advanceLexer()
        marker.done(root)
        builder.treeBuilt
    }
    override fun getFileNodeType(): IFileElementType = FILE
    override fun getCommentTokens(): TokenSet = TokenSet.EMPTY
    override fun getStringLiteralElements(): TokenSet = TokenSet.EMPTY
    override fun createElement(node: ASTNode): PsiElement = ASTWrapperPsiElement(node)
    override fun createFile(viewProvider: FileViewProvider): PsiFile = object : PsiFileBase(viewProvider, SingleStoreSqlLanguage) {
        override fun getFileType(): FileType = SingleStoreSqlFileType.INSTANCE
    }
}

private class SingleStoreLexer : LexerBase() {
    private var buffer: CharSequence = ""
    private var end = 0
    private var start = 0
    private var tokenEnd = 0
    private var type: IElementType? = null

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        this.buffer = buffer
        end = endOffset
        start = startOffset
        locate()
    }

    private fun locate() {
        if (start >= end) {
            type = null
            tokenEnd = start
            return
        }
        val first = buffer[start]
        type = if (first.isWhitespace()) TokenType.WHITE_SPACE else TOKEN
        tokenEnd = start + 1
        if (first.isWhitespace()) {
            while (tokenEnd < end && buffer[tokenEnd].isWhitespace()) tokenEnd++
        } else if (first.isLetterOrDigit() || first == '_') {
            while (tokenEnd < end && (buffer[tokenEnd].isLetterOrDigit() || buffer[tokenEnd] == '_')) tokenEnd++
        }
    }

    override fun getState(): Int = 0
    override fun getTokenType(): IElementType? = type
    override fun getTokenStart(): Int = start
    override fun getTokenEnd(): Int = tokenEnd
    override fun advance() { start = tokenEnd; locate() }
    override fun getBufferSequence(): CharSequence = buffer
    override fun getBufferEnd(): Int = end
}
