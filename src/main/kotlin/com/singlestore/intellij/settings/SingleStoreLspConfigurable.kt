package com.singlestore.intellij.settings

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileTypes.ex.FileTypeManagerEx
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.IconLoader
import com.intellij.util.ui.JBUI
import javax.swing.JComponent
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.BoxLayout
import java.awt.BorderLayout
import java.awt.Component
import java.awt.FlowLayout

class SingleStoreLspConfigurable : SearchableConfigurable {
    private val fileNamePattern = JComboBox(arrayOf(DEFAULT_FILE_NAME_PATTERN, "*.sql")).apply {
        isEditable = true
        toolTipText = "Matching files use SingleStore SQL instead of other language support."
    }
    private val refreshInterval = JComboBox(SchemaRefreshInterval.entries.toTypedArray())
    private val queryRowLimit = JTextField(8)
    private val panel = JPanel(BorderLayout()).apply {
        add(JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(JLabel(IconLoader.getIcon("/icons/singlestore_logo.png", SingleStoreLspConfigurable::class.java)).apply {
                alignmentX = Component.LEFT_ALIGNMENT
                border = JBUI.Borders.emptyBottom(12)
                accessibleContext.accessibleName = "SingleStore"
            })
            add(JPanel(FlowLayout(FlowLayout.LEADING, 0, 0)).apply {
                alignmentX = Component.LEFT_ALIGNMENT
                add(JLabel("File name pattern: ").apply { labelFor = fileNamePattern })
                add(fileNamePattern)
            })
            add(JPanel(FlowLayout(FlowLayout.LEADING, 0, 0)).apply {
                alignmentX = Component.LEFT_ALIGNMENT
                add(JLabel("Schema refresh interval: ").apply { labelFor = refreshInterval })
                add(refreshInterval)
            })
            add(JPanel(FlowLayout(FlowLayout.LEADING, 0, 0)).apply {
                alignmentX = Component.LEFT_ALIGNMENT
                add(JLabel("Maximum result rows: ").apply { labelFor = queryRowLimit })
                add(queryRowLimit)
            })
        }, BorderLayout.NORTH)
    }

    override fun getId(): String = "com.singlestore.intellij.settings"
    override fun getDisplayName(): String = "SingleStore Language Server"
    override fun createComponent(): JComponent = panel
    override fun isModified(): Boolean {
        val state = SingleStoreLspSettings.getInstance().state
        return state.fileNamePattern != patternInput() ||
            state.schemaRefreshIntervalMinutes != selectedInterval().minutes ||
            state.queryRowLimit.toString() != queryRowLimit.text.trim()
    }

    override fun apply() {
        val store = SingleStoreLspSettings.getInstance()
        val state = store.state
        val pattern = patternInput()
        if (pattern.isEmpty() || pattern.any { it == '/' || it == '\\' || it.isISOControl() }) {
            throw ConfigurationException("Enter a non-empty file name pattern without path separators or control characters.")
        }
        val limit = queryRowLimit.text.trim().toIntOrNull()
        if (limit == null || limit !in 1 until Int.MAX_VALUE) {
            throw ConfigurationException("Maximum result rows must be a positive integer below ${Int.MAX_VALUE}.")
        }
        if (state.fileNamePattern != pattern) {
            ApplicationManager.getApplication().runWriteAction {
                FileTypeManagerEx.getInstanceEx().makeFileTypesChange("SingleStore: file name pattern changed") {
                    store.setFileNamePattern(pattern)
                }
            }
            ProjectManager.getInstance().openProjects.forEach {
                if (!it.isDisposed) DaemonCodeAnalyzer.getInstance(it).restart()
            }
        }
        synchronized(store) { state.queryRowLimit = limit }
        store.setSchemaRefreshInterval(selectedInterval().minutes)
    }

    override fun reset() {
        val state = SingleStoreLspSettings.getInstance().state
        fileNamePattern.selectedItem = state.fileNamePattern
        refreshInterval.selectedItem = SchemaRefreshInterval.fromMinutes(state.schemaRefreshIntervalMinutes)
        queryRowLimit.text = state.queryRowLimit.toString()
    }

    private fun selectedInterval(): SchemaRefreshInterval =
        checkNotNull(refreshInterval.selectedItem as? SchemaRefreshInterval) { "Select a schema refresh interval" }

    private fun patternInput(): String = (fileNamePattern.editor.item as? String).orEmpty().trim()
}
