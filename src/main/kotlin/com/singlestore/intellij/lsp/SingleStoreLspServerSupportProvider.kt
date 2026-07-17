package com.singlestore.intellij.lsp

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspServerSupportProvider
import com.singlestore.intellij.settings.SingleStoreLspSettings

class SingleStoreLspServerSupportProvider : LspServerSupportProvider {
    override fun fileOpened(project: Project, file: VirtualFile, serverStarter: LspServerSupportProvider.LspServerStarter) {
        if (!isSingleStoreSqlFile(file)) {
            return
        }

        serverStarter.ensureServerStarted(SingleStoreLspServerDescriptor(project))
    }

    companion object {
        fun isSingleStoreSqlFile(file: VirtualFile): Boolean {
            val name = file.name
            if (name.endsWith(".s2db.sql", ignoreCase = true)) return true
            if (!SingleStoreLspSettings.getInstance().state.enableForAllSqlFiles) return false
            return name.endsWith(".sql", ignoreCase = true)
        }
    }
}
