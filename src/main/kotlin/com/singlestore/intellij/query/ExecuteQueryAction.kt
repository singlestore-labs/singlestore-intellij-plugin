package com.singlestore.intellij.query

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.ActionPromoter
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.singlestore.intellij.lsp.SingleStoreSqlFileType
import com.singlestore.intellij.settings.SingleStoreLspSettings

class ExecuteQueryActionPromoter : ActionPromoter {
    override fun promote(actions: List<AnAction>, context: DataContext): List<AnAction> {
        if (CommonDataKeys.PROJECT.getData(context) == null ||
            CommonDataKeys.EDITOR.getData(context) == null ||
            CommonDataKeys.VIRTUAL_FILE.getData(context)?.fileType != SingleStoreSqlFileType.INSTANCE
        ) return emptyList()
        return actions.filterIsInstance<ExecuteQueryAction>()
    }
}

class ExecuteQueryAction : AnAction(), DumbAware {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabledAndVisible = event.project != null &&
            event.getData(CommonDataKeys.EDITOR) != null &&
            event.getData(CommonDataKeys.VIRTUAL_FILE)?.fileType == SingleStoreSqlFileType.INSTANCE
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val editor = event.getData(CommonDataKeys.EDITOR) ?: return
        try {
            val text = editor.document.text
            val selection = editor.selectionModel
            val statements = if (selection.hasSelection()) {
                statementsInSelection(text, selection.selectionStart, selection.selectionEnd)
            } else {
                listOfNotNull(statementAtCursor(text, editor.caretModel.offset))
            }
            executeQueries(project, statements.map { it.sql })
        } catch (error: IllegalArgumentException) {
            notifyQueryError(project, error.message ?: "Invalid SQL query.")
        }
    }
}

internal fun executeQueries(project: Project, statements: List<String>) {
    try {
        require(statements.isNotEmpty()) { "No SQL statement found." }
        val store = SingleStoreLspSettings.getInstance()
        val (id, name, settings, limit) = synchronized(store) {
            val id = store.activeId()
            val profile = store.profiles().find { it.id == id }
            requireNotNull(profile) { "Activate a SingleStore connection first." }
            QueryPlan(id, profile.name, store.activeSettings(), store.state.queryRowLimit)
        }
        val file = QueryResultsFile(name)
        check(FileEditorManager.getInstance(project).openFile(file, true).any { it is QueryResultsEditor }) {
            "Could not open the SingleStore results tab."
        }
        try {
            ApplicationManager.getApplication().getService(SingleStoreQueryService::class.java)
                .run(id, settings, statements, limit, isProjectOpen = { !project.isDisposed }) { entries ->
                    ApplicationManager.getApplication().invokeLater {
                        if (!project.isDisposed) file.update(entries)
                    }
                }
        } catch (error: Exception) {
            file.update(listOf(QueryEntry("", error = error.message ?: error.javaClass.simpleName)))
            throw error
        }
    } catch (error: IllegalArgumentException) {
        notifyQueryError(project, error.message ?: "Invalid SQL query.")
    } catch (error: IllegalStateException) {
        notifyQueryError(project, error.message ?: "Could not execute SQL.")
    }
}

private fun notifyQueryError(project: Project, message: String) {
    NotificationGroupManager.getInstance().getNotificationGroup("SingleStore WASM")
        .createNotification(message, NotificationType.WARNING).notify(project)
}

private data class QueryPlan(
    val id: String,
    val name: String,
    val settings: SingleStoreLspSettings.State,
    val limit: Int,
)
