package com.singlestore.intellij.lsp

import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.WildcardFileNameMatcher
import com.intellij.openapi.fileTypes.impl.FileTypeOverrider
import com.intellij.openapi.vfs.VirtualFile
import com.singlestore.intellij.settings.SingleStoreLspSettings
import java.util.Locale

class SingleStoreSqlFileTypeOverrider : FileTypeOverrider {
    @Volatile
    private var cachedMatcher: Pair<String, WildcardFileNameMatcher>? = null

    override fun getOverriddenFileType(file: VirtualFile): FileType? {
        if (file.isDirectory) return null
        val pattern = SingleStoreLspSettings.getInstance().fileNamePattern()
        val matcher = cachedMatcher?.takeIf { it.first == pattern }?.second
            ?: WildcardFileNameMatcher(pattern.lowercase(Locale.ROOT)).also { cachedMatcher = pattern to it }
        return if (matcher.acceptsCharSequence(file.name.lowercase(Locale.ROOT))) SingleStoreSqlFileType.INSTANCE else null
    }
}
