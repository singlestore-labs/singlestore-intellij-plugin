package com.singlestore.intellij.query

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPromoter
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.table.JBTable
import java.awt.Component
import java.awt.Container
import javax.swing.JLabel
import javax.swing.KeyStroke

class QueryEditorTest : BasePlatformTestCase() {
    fun testRegisteredResultsProviderRendersRowsAndErrors() {
        val file = QueryResultsFile("test")
        val provider = FileEditorProvider.EP_FILE_EDITOR_PROVIDER.extensionList
            .filterIsInstance<QueryResultsEditorProvider>().single()
        assertTrue(provider.accept(project, file))
        assertEquals(FileEditorPolicy.HIDE_DEFAULT_EDITOR, provider.policy)
        val editor = provider.createEditor(project, file)
        try {
            file.update(listOf(
                QueryEntry("SELECT 1", results = listOf(
                    QueryResult.Rows(listOf("id", "value"), listOf(listOf("1", null)), true),
                    QueryResult.Update(2),
                )),
                QueryEntry("broken", error = "syntax error"),
            ))
            val components = descendants(editor.component)
            val table = components.filterIsInstance<JBTable>().single()
            assertEquals("id", table.getColumnName(0))
            assertEquals("1", table.getValueAt(0, 0))
            assertEquals("NULL", table.getValueAt(0, 1))
            assertFalse(table.isCellEditable(0, 0))
            val labels = components.filterIsInstance<JLabel>().mapNotNull { it.text }
            assertTrue(labels.any { it.contains("more rows available") })
            assertTrue(labels.any { it.contains("2 rows affected") })
            assertTrue(labels.any { it.contains("syntax error") })
        } finally {
            editor.dispose()
        }
    }

    fun testRegisteredActionIsAvailableForSingleStoreFiles() {
        val file = myFixture.configureByText("query.s2db.sql", "SELECT 1;")
        val action = ActionManager.getInstance().getAction("SingleStore.ExecuteQuery")
        assertNotNull(action)
        val context = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(CommonDataKeys.EDITOR, myFixture.editor)
            .add(CommonDataKeys.VIRTUAL_FILE, file.virtualFile)
            .build()
        val event = AnActionEvent.createFromDataContext("EditorPopup", action.templatePresentation.clone(), context)
        action.update(event)
        assertTrue(event.presentation.isEnabledAndVisible)
        val promoter = ActionPromoter.EP_NAME.extensionList.filterIsInstance<ExecuteQueryActionPromoter>().single()
        val split = ActionManager.getInstance().getAction("EditorSplitLine")
        assertEquals(listOf(action), promoter.promote(listOf(split, action), context))

        val otherFile = myFixture.configureByText("other.txt", "text")
        val otherContext = SimpleDataContext.builder()
            .add(CommonDataKeys.PROJECT, project)
            .add(CommonDataKeys.EDITOR, myFixture.editor)
            .add(CommonDataKeys.VIRTUAL_FILE, otherFile.virtualFile)
            .build()
        val otherEvent = AnActionEvent.createFromDataContext("EditorPopup", action.templatePresentation.clone(), otherContext)
        action.update(otherEvent)
        assertFalse(otherEvent.presentation.isEnabledAndVisible)
        assertTrue(promoter.promote(listOf(split, action), otherContext).isEmpty())
    }

    fun testExecutionShortcutIsRegistered() {
        val keymap = KeymapManager.getInstance().getKeymap("\$default")
        assertNotNull(keymap)
        assertTrue(keymap!!.getShortcuts("SingleStore.ExecuteQuery").contains(
            KeyboardShortcut(KeyStroke.getKeyStroke("ctrl ENTER"), null),
        ))
        for (name in listOf("Mac OS X", "Mac OS X 10.5+")) {
            val macKeymap = KeymapManager.getInstance().getKeymap(name)
            assertNotNull(macKeymap)
            assertTrue(macKeymap!!.getShortcuts("SingleStore.ExecuteQuery").contains(
                KeyboardShortcut(KeyStroke.getKeyStroke("meta ENTER"), null),
            ))
        }
    }

    private fun descendants(component: Component): List<Component> =
        listOf(component) + if (component is Container) component.components.flatMap(::descendants) else emptyList()
}
