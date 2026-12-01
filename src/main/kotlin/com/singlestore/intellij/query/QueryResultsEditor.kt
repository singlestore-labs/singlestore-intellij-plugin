package com.singlestore.intellij.query

import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.beans.PropertyChangeListener
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

internal class QueryResultsFile(val connectionName: String) :
    LightVirtualFile("SingleStore Results: $connectionName", PlainTextFileType.INSTANCE, "") {
    private val listeners = mutableSetOf<(List<QueryEntry>) -> Unit>()
    private var entries: List<QueryEntry> = emptyList()

    fun update(next: List<QueryEntry>) {
        entries = next
        listeners.toList().forEach { it(next) }
    }

    fun subscribe(listener: (List<QueryEntry>) -> Unit) {
        listeners.add(listener)
        listener(entries)
    }

    fun unsubscribe(listener: (List<QueryEntry>) -> Unit) {
        listeners.remove(listener)
    }
}

class QueryResultsEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile): Boolean = file is QueryResultsFile
    override fun createEditor(project: Project, file: VirtualFile): FileEditor = QueryResultsEditor(file as QueryResultsFile)
    override fun getEditorTypeId(): String = "singlestore-query-results"
    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

internal class QueryResultsEditor(private val file: QueryResultsFile) : UserDataHolderBase(), FileEditor {
    private val content = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = JBUI.Borders.empty(12)
    }
    private val panel = JPanel(BorderLayout()).apply { add(JBScrollPane(content), BorderLayout.CENTER) }
    private val listener: (List<QueryEntry>) -> Unit = ::render
    private var disposed = false

    init {
        file.subscribe(listener)
    }

    private fun render(entries: List<QueryEntry>) {
        content.removeAll()
        fun addComponent(component: JComponent) {
            component.alignmentX = Component.LEFT_ALIGNMENT
            content.add(component)
        }
        addComponent(JLabel("Connection: ${file.connectionName}"))
        if (entries.isEmpty()) addComponent(JLabel("Connecting..."))
        entries.forEachIndexed { index, entry ->
            addComponent(JLabel("Query ${index + 1}").apply { border = JBUI.Borders.emptyTop(12) })
            if (entry.sql.isNotEmpty()) addComponent(JTextArea(entry.sql).apply {
                isEditable = false
                lineWrap = true
                wrapStyleWord = true
                isOpaque = false
            })
            when {
                entry.error != null -> addComponent(JLabel("Error: ${entry.error}"))
                entry.results == null -> addComponent(JLabel("Running..."))
                entry.results.isEmpty() -> addComponent(JLabel("Completed."))
                else -> entry.results.forEachIndexed { resultIndex, result ->
                    when (result) {
                        is QueryResult.Update -> addComponent(JLabel("Result ${resultIndex + 1}: ${result.affectedRows} rows affected."))
                        is QueryResult.Rows -> {
                            val suffix = if (result.truncated) " (more rows available)" else ""
                            addComponent(JLabel("Result ${resultIndex + 1}: ${result.rows.size} rows shown$suffix."))
                            val table = JBTable(object : AbstractTableModel() {
                                override fun getRowCount(): Int = result.rows.size
                                override fun getColumnCount(): Int = result.columns.size
                                override fun getColumnName(column: Int): String = result.columns[column]
                                override fun getValueAt(row: Int, column: Int): Any = result.rows[row][column] ?: "NULL"
                                override fun isCellEditable(row: Int, column: Int): Boolean = false
                            }).apply {
                                autoResizeMode = javax.swing.JTable.AUTO_RESIZE_OFF
                                setCellSelectionEnabled(true)
                                setDefaultRenderer(Any::class.java, DefaultTableCellRenderer().apply {
                                    putClientProperty("html.disable", true)
                                })
                            }
                            addComponent(JBScrollPane(table).apply {
                                preferredSize = Dimension(JBUI.scale(600), JBUI.scale(200))
                                maximumSize = Dimension(Int.MAX_VALUE, JBUI.scale(200))
                            })
                        }
                    }
                }
            }
        }
        content.revalidate()
        content.repaint()
    }

    override fun getComponent(): JComponent = panel
    override fun getPreferredFocusedComponent(): JComponent = panel
    override fun getName(): String = "SingleStore Results"
    override fun getFile(): VirtualFile = file
    override fun setState(state: FileEditorState) = Unit
    override fun isModified(): Boolean = false
    override fun isValid(): Boolean = !disposed
    override fun addPropertyChangeListener(listener: PropertyChangeListener) = Unit
    override fun removePropertyChangeListener(listener: PropertyChangeListener) = Unit
    override fun dispose() {
        disposed = true
        file.unsubscribe(listener)
    }
}
