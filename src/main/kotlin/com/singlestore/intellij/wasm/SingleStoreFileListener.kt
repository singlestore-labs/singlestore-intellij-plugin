package com.singlestore.intellij.wasm

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.vfs.VirtualFile
import com.singlestore.intellij.lsp.SingleStoreSqlFileType

class SingleStoreFileListener : FileEditorManagerListener {
    override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
        if (file.fileType == SingleStoreSqlFileType.INSTANCE) {
            ApplicationManager.getApplication().getService(SingleStoreWasmService::class.java).closeDocument(file.url)
        }
    }
}
