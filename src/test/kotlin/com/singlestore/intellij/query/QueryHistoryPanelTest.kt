package com.singlestore.intellij.query

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBList
import com.intellij.util.ui.UIUtil
import java.awt.Component
import java.awt.Container
import java.awt.event.ActionEvent
import javax.swing.JButton
import javax.swing.JTextArea

class QueryHistoryPanelTest : BasePlatformTestCase() {
    fun testHistoryUpdatesAndRerunsTheSelectedStatement() {
        val history = QueryHistory()
        val reruns = mutableListOf<String>()
        val panel = QueryHistoryPanel(project, history, reruns::add)
        try {
            val components = descendants(panel)
            val list = components.filterIsInstance<JBList<*>>().single()
            val text = components.filterIsInstance<JTextArea>().single()
            val run = components.filterIsInstance<JButton>().single { it.toolTipText == "Run selected query" }
            assertFalse(run.isEnabled)
            history.record("SELECT 1")
            history.record("CREATE PROCEDURE p() BEGIN\n SELECT 2; END")
            assertEquals(2, list.model.size)
            list.selectedIndex = 0
            assertEquals("CREATE PROCEDURE p() BEGIN\n SELECT 2; END", text.text)
            run.doClick()
            assertEquals(listOf(text.text), reruns)
            history.record("SELECT 3")
            assertEquals("CREATE PROCEDURE p() BEGIN\n SELECT 2; END", text.text)
            list.actionMap.get("runQuery").actionPerformed(ActionEvent(list, ActionEvent.ACTION_PERFORMED, "runQuery"))
            assertEquals(listOf(text.text, text.text), reruns)
        } finally {
            Disposer.dispose(panel)
        }
    }

    fun testBackgroundUpdatesReachOpenPanels() {
        val history = QueryHistory()
        val first = QueryHistoryPanel(project, history) {}
        val second = QueryHistoryPanel(project, history) {}
        try {
            val thread = Thread { history.record("SELECT 42") }
            thread.start()
            thread.join(5000)
            assertFalse(thread.isAlive)
            UIUtil.dispatchAllInvocationEvents()
            for (panel in listOf(first, second)) {
                val list = descendants(panel).filterIsInstance<JBList<*>>().single()
                assertEquals(1, list.model.size)
                assertEquals("SELECT 42", descendants(panel).filterIsInstance<JTextArea>().single().text)
            }
        } finally {
            Disposer.dispose(first)
            Disposer.dispose(second)
        }
    }

    private fun descendants(component: Component): List<Component> =
        listOf(component) + if (component is Container) component.components.flatMap(::descendants) else emptyList()
}
