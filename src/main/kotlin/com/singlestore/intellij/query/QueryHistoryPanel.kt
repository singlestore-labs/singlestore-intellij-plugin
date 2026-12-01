package com.singlestore.intellij.query

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.event.ActionEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.AbstractAction
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JSplitPane
import javax.swing.JTextArea
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities

internal class QueryHistoryPanel(
    project: Project,
    private val history: QueryHistory = ApplicationManager.getApplication().getService(QueryHistory::class.java),
    private val rerun: (String) -> Unit = { executeQueries(project, listOf(it)) },
) : JPanel(BorderLayout()), Disposable {
    @Volatile
    private var disposed = false
    private val model = DefaultListModel<QueryHistoryEntry>()
    private val list = JBList(model)
    private val sql = JTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        accessibleContext.accessibleName = "Selected query"
    }
    private val runButton = JButton(AllIcons.Actions.Execute).apply {
        toolTipText = "Run selected query"
        accessibleContext.accessibleName = toolTipText
        isEnabled = false
        addActionListener { runSelected() }
    }

    init {
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.accessibleContext.accessibleName = "Query history"
        list.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>, value: Any?, index: Int, selected: Boolean, focus: Boolean,
            ): java.awt.Component {
                val label = super.getListCellRendererComponent(list, value, index, selected, focus) as JLabel
                val entry = value as QueryHistoryEntry
                val preview = entry.sql.replace(Regex("\\s+"), " ").take(160)
                label.text = "${TIME_FORMAT.format(entry.time)}  $preview"
                label.putClientProperty("html.disable", true)
                return label
            }
        }
        list.addListSelectionListener {
            val selected = list.selectedValue
            sql.text = selected?.sql.orEmpty()
            sql.caretPosition = 0
            runButton.isEnabled = selected != null
        }
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                val index = list.locationToIndex(event.point)
                if (event.clickCount == 2 && SwingUtilities.isLeftMouseButton(event) && index >= 0 &&
                    list.getCellBounds(index, index).contains(event.point)
                ) runSelected()
            }
        })
        list.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke("ENTER"), "runQuery")
        list.actionMap.put("runQuery", object : AbstractAction() {
            override fun actionPerformed(event: ActionEvent) = runSelected()
        })
        add(JPanel(FlowLayout(FlowLayout.LEADING, 4, 4)).apply {
            add(JLabel("Query History"))
            add(runButton)
        }, BorderLayout.NORTH)
        add(JSplitPane(JSplitPane.VERTICAL_SPLIT, JBScrollPane(list), JBScrollPane(sql)).apply {
            resizeWeight = 0.6
        }, BorderLayout.CENTER)
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            QueryHistoryListener.TOPIC, QueryHistoryListener {
                if (SwingUtilities.isEventDispatchThread()) refresh()
                else ApplicationManager.getApplication().invokeLater {
                    if (!disposed) refresh()
                }
            },
        )
        refresh()
    }

    private fun refresh() {
        val selected = list.selectedValue?.id
        val entries = history.entries()
        model.clear()
        entries.forEach(model::addElement)
        val index = entries.indexOfFirst { it.id == selected }
        if (index >= 0) list.selectedIndex = index
        else if (entries.isNotEmpty()) list.selectedIndex = 0
    }

    private fun runSelected() {
        list.selectedValue?.let { rerun(it.sql) }
    }

    override fun dispose() { disposed = true }

    companion object {
        private val TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())
    }
}
