package com.singlestore.intellij.settings

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.fileTypes.ex.FileTypeManagerEx
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.ProjectManager
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JPanel
import java.awt.BorderLayout

class SingleStoreLspConfigurable : SearchableConfigurable {
    private val enableForAllSqlFiles = JCheckBox("Enable for all .sql files (overrides other SQL suggestions)")
    private val panel = JPanel(BorderLayout()).apply { add(enableForAllSqlFiles, BorderLayout.NORTH) }

    override fun getId(): String = "com.singlestore.intellij.settings"
    override fun getDisplayName(): String = "SingleStore Language Server"
    override fun createComponent(): JComponent = panel
    override fun isModified(): Boolean =
        SingleStoreLspSettings.getInstance().state.enableForAllSqlFiles != enableForAllSqlFiles.isSelected

    override fun apply() {
        val state = SingleStoreLspSettings.getInstance().state
        if (state.enableForAllSqlFiles == enableForAllSqlFiles.isSelected) return
        state.enableForAllSqlFiles = enableForAllSqlFiles.isSelected
        FileTypeManagerEx.getInstanceEx().makeFileTypesChange("SingleStore: enableForAllSqlFiles toggled", {})
        ProjectManager.getInstance().openProjects.forEach {
            if (!it.isDisposed) DaemonCodeAnalyzer.getInstance(it).restart()
        }
    }

    override fun reset() {
        enableForAllSqlFiles.isSelected = SingleStoreLspSettings.getInstance().state.enableForAllSqlFiles
    }
}
