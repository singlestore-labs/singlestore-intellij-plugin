package com.singlestore.intellij.settings

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.fileTypes.ex.FileTypeManagerEx
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.ProjectManager
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.BoxLayout
import java.awt.BorderLayout
import java.awt.FlowLayout

class SingleStoreLspConfigurable : SearchableConfigurable {
    private val enableForAllSqlFiles = JCheckBox("Enable for all .sql files (overrides other SQL suggestions)")
    private val refreshInterval = JComboBox(SchemaRefreshInterval.entries.toTypedArray())
    private val panel = JPanel(BorderLayout()).apply {
        add(JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(enableForAllSqlFiles)
            add(JPanel(FlowLayout(FlowLayout.LEADING, 0, 0)).apply {
                add(JLabel("Schema refresh interval: ").apply { labelFor = refreshInterval })
                add(refreshInterval)
            })
        }, BorderLayout.NORTH)
    }

    override fun getId(): String = "com.singlestore.intellij.settings"
    override fun getDisplayName(): String = "SingleStore Language Server"
    override fun createComponent(): JComponent = panel
    override fun isModified(): Boolean {
        val state = SingleStoreLspSettings.getInstance().state
        return state.enableForAllSqlFiles != enableForAllSqlFiles.isSelected ||
            state.schemaRefreshIntervalMinutes != selectedInterval().minutes
    }

    override fun apply() {
        val store = SingleStoreLspSettings.getInstance()
        val state = store.state
        if (state.enableForAllSqlFiles != enableForAllSqlFiles.isSelected) {
            state.enableForAllSqlFiles = enableForAllSqlFiles.isSelected
            FileTypeManagerEx.getInstanceEx().makeFileTypesChange("SingleStore: enableForAllSqlFiles toggled", {})
            ProjectManager.getInstance().openProjects.forEach {
                if (!it.isDisposed) DaemonCodeAnalyzer.getInstance(it).restart()
            }
        }
        store.setSchemaRefreshInterval(selectedInterval().minutes)
    }

    override fun reset() {
        val state = SingleStoreLspSettings.getInstance().state
        enableForAllSqlFiles.isSelected = state.enableForAllSqlFiles
        refreshInterval.selectedItem = SchemaRefreshInterval.fromMinutes(state.schemaRefreshIntervalMinutes)
    }

    private fun selectedInterval(): SchemaRefreshInterval =
        checkNotNull(refreshInterval.selectedItem as? SchemaRefreshInterval) { "Select a schema refresh interval" }
}
