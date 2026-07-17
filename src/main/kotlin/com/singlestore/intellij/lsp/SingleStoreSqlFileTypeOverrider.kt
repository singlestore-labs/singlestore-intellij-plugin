package com.singlestore.intellij.lsp

import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.impl.FileTypeOverrider
import com.intellij.openapi.vfs.VirtualFile
import com.singlestore.intellij.settings.SingleStoreLspSettings

/**
 * When "Enable for all .sql files" is on, force every *.sql file to be recognized as
 * SingleStore SQL. This suppresses suggestions and other language features contributed
 * by other SQL plugins, so completions come only from the SingleStore language server.
 *
 * *.s2db.sql files are already mapped to [SingleStoreSqlFileType] via the fileType
 * extension in plugin.xml, so this overrider only needs to handle other *.sql names.
 */
class SingleStoreSqlFileTypeOverrider : FileTypeOverrider {
    override fun getOverriddenFileType(file: VirtualFile): FileType? {
        if (!SingleStoreLspSettings.getInstance().state.enableForAllSqlFiles) return null
        val name = file.name
        if (!name.endsWith(".sql", ignoreCase = true)) return null
        if (name.endsWith(".s2db.sql", ignoreCase = true)) return null
        return SingleStoreSqlFileType.INSTANCE
    }
}
