package com.singlestore.intellij.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileTypes.FileTypeEvent
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.IconLoader
import com.intellij.platform.lsp.api.LspServerManager
import com.singlestore.intellij.lsp.SingleStoreInitializationOptions
import com.singlestore.intellij.lsp.SingleStoreLspServerSupportProvider
import org.eclipse.lsp4j.DidChangeConfigurationParams
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JTextField

class SingleStoreLspConfigurable : SearchableConfigurable {
    private val serverAddress = JTextField()
    private val dbHost = JTextField()
    private val dbPort = JTextField()
    private val dbUsername = JTextField()
    private val dbPassword = JPasswordField()
    private val dbName = JTextField()
    private val dbSsl = JCheckBox("Use SSL")
    private val enableForAllSqlFiles = JCheckBox("Enable for all .sql files (overrides other SQL suggestions)")

    private val panel = JPanel(GridBagLayout()).apply {
        var row = 0

        // Logo at the top of the panel
        add(
            JLabel(IconLoader.getIcon("/icons/singlestore_logo.png", SingleStoreLspConfigurable::class.java)),
            GridBagConstraints().apply {
                gridx = 0
                gridy = row++
                gridwidth = 2
                anchor = GridBagConstraints.WEST
                insets = Insets(0, 0, 16, 0)
            },
        )

        addRow(row++, "Server address", serverAddress)
        addRow(row++, "Database host", dbHost)
        addRow(row++, "Database port", dbPort)
        addRow(row++, "Database username", dbUsername)
        addRow(row++, "Database password", dbPassword)
        addRow(row++, "Database name", dbName)

        add(
            dbSsl,
            GridBagConstraints().apply {
                gridx = 1
                gridy = row++
                weightx = 1.0
                anchor = GridBagConstraints.WEST
                fill = GridBagConstraints.NONE
                insets = Insets(0, 0, 8, 0)
            },
        )

        add(
            enableForAllSqlFiles,
            GridBagConstraints().apply {
                gridx = 1
                gridy = row++
                weightx = 1.0
                anchor = GridBagConstraints.WEST
                fill = GridBagConstraints.NONE
                insets = Insets(0, 0, 8, 0)
            },
        )

        add(
            JLabel("TCP uses host:port. WebSocket uses ws://... or wss://..."),
            GridBagConstraints().apply {
                gridx = 0
                gridy = row
                gridwidth = 2
                weightx = 1.0
                fill = GridBagConstraints.HORIZONTAL
                insets = Insets(8, 0, 0, 0)
            },
        )
    }

    private fun JPanel.addRow(row: Int, label: String, component: JComponent) {
        add(
            JLabel(label),
            GridBagConstraints().apply {
                gridx = 0
                gridy = row
                insets = Insets(0, 0, 8, 8)
                anchor = GridBagConstraints.WEST
            },
        )
        add(
            component,
            GridBagConstraints().apply {
                gridx = 1
                gridy = row
                weightx = 1.0
                fill = GridBagConstraints.HORIZONTAL
                insets = Insets(0, 0, 8, 0)
            },
        )
    }

    override fun getId(): String = "com.singlestore.intellij.settings"

    override fun getDisplayName(): String = "SingleStore Language Server"

    override fun createComponent(): JComponent = panel

    override fun isModified(): Boolean {
        val state = SingleStoreLspSettings.getInstance().state
        return state.serverAddress != serverAddress.text ||
            state.dbHost != dbHost.text ||
            state.dbPort != dbPort.text.toIntOrNull() ||
            state.dbUsername != dbUsername.text ||
            state.dbPassword != String(dbPassword.password) ||
            state.dbName != dbName.text ||
            state.dbSsl != dbSsl.isSelected ||
            state.enableForAllSqlFiles != enableForAllSqlFiles.isSelected
    }

    override fun apply() {
        val state = SingleStoreLspSettings.getInstance().state

        // Snapshot before modifying to detect what changed
        val oldServerAddress = state.serverAddress
        val oldDbHost = state.dbHost
        val oldDbPort = state.dbPort
        val oldDbUsername = state.dbUsername
        val oldDbPassword = state.dbPassword
        val oldDbName = state.dbName
        val oldDbSsl = state.dbSsl
        val oldEnableForAllSqlFiles = state.enableForAllSqlFiles

        state.serverAddress = serverAddress.text.trim()
        state.dbHost = dbHost.text.trim()
        state.dbPort = dbPort.text.toIntOrNull() ?: 3306
        state.dbUsername = dbUsername.text.trim()
        state.dbPassword = String(dbPassword.password)
        state.dbName = dbName.text.trim()
        state.dbSsl = dbSsl.isSelected
        state.enableForAllSqlFiles = enableForAllSqlFiles.isSelected

        val serverAddressChanged = oldServerAddress != state.serverAddress
        val dbSettingsChanged = oldDbHost != state.dbHost ||
            oldDbPort != state.dbPort ||
            oldDbUsername != state.dbUsername ||
            oldDbPassword != state.dbPassword ||
            oldDbName != state.dbName ||
            oldDbSsl != state.dbSsl
        val allSqlFlagChanged = oldEnableForAllSqlFiles != state.enableForAllSqlFiles

        if (allSqlFlagChanged) {
            // Invalidate the file-type cache globally so FileTypeOverrider is re-consulted
            // for already-opened *.sql files. Editor icons and language associations refresh
            // immediately, without any close/reopen dance.
            val fileTypeManager = FileTypeManager.getInstance()
            ApplicationManager.getApplication().messageBus
                .syncPublisher(FileTypeManager.TOPIC)
                .fileTypesChanged(FileTypeEvent(fileTypeManager, null, null))
        }

        val needsServerRestart = serverAddressChanged || allSqlFlagChanged

        if (!needsServerRestart && !dbSettingsChanged) return

        for (project in ProjectManager.getInstance().openProjects) {
            val manager = LspServerManager.getInstance(project)
            if (needsServerRestart) {
                // Stops any running server and re-evaluates isSupportedFile for all opened
                // files; starts a fresh server if any files now qualify. This is what
                // actually (re)attaches the LSP to plain *.sql files when the flag flips.
                manager.stopAndRestartIfNeeded(SingleStoreLspServerSupportProvider::class.java)
            } else {
                // Send workspace/didChangeConfiguration so the server updates its DB connection
                // without restarting (no LSP session interruption)
                val params = DidChangeConfigurationParams(SingleStoreInitializationOptions.build(state))
                manager.getServersForProvider(SingleStoreLspServerSupportProvider::class.java).forEach { server ->
                    server.sendNotification { it.workspaceService.didChangeConfiguration(params) }
                }
            }
        }
    }

    override fun reset() {
        val state = SingleStoreLspSettings.getInstance().state
        serverAddress.text = state.serverAddress
        dbHost.text = state.dbHost
        dbPort.text = state.dbPort.toString()
        dbUsername.text = state.dbUsername
        dbPassword.text = state.dbPassword
        dbName.text = state.dbName
        dbSsl.isSelected = state.dbSsl
        enableForAllSqlFiles.isSelected = state.enableForAllSqlFiles
    }
}
