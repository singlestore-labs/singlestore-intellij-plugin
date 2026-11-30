package com.singlestore.intellij.settings

import com.google.gson.JsonObject
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.singlestore.intellij.wasm.SingleStoreSqlExecutor
import com.singlestore.intellij.wasm.SingleStoreWasmService
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities

private fun iconButton(icon: Icon, label: String) = JButton(icon).apply {
    toolTipText = label
    getAccessibleContext().accessibleName = label
}

class SingleStoreConnectionsToolWindow : ToolWindowFactory {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = ConnectionsPanel(project)
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
    }
}

internal class ConnectionsPanel(
    private val project: Project,
    private val store: SingleStoreLspSettings = SingleStoreLspSettings.getInstance(),
    private val isConnected: (String) -> Boolean = {
        ApplicationManager.getApplication().getService(SingleStoreWasmService::class.java).isConnected(it)
    },
) : JPanel(BorderLayout()), Disposable {
    private val model = DefaultListModel<ConnectionProfile>()
    private val list = JBList(model)
    private val edit = iconButton(AllIcons.Actions.Edit, "Edit")
    private val delete = iconButton(AllIcons.General.Remove, "Delete")
    private val toggle = iconButton(AllIcons.Actions.Execute, "Activate")

    init {
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>, value: Any?, index: Int, selected: Boolean, focus: Boolean,
            ): java.awt.Component {
                val profile = value as ConnectionProfile
                val active = if (profile.id == store.activeId()) "Active" else "Inactive"
                val connected = isConnected(profile.id)
                val status = if (connected) "Connected" else "Disconnected"
                val label = "${profile.name}  —  $active, $status  (${profile.username}@${profile.host}:${profile.port})"
                super.getListCellRendererComponent(
                    list, label,
                    index, selected, focus,
                )
                icon = if (connected) CONNECTED_ICON else DISCONNECTED_ICON
                toolTipText = status
                getAccessibleContext().accessibleName = label
                return this
            }
        }
        list.addListSelectionListener { updateButtons() }
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                if (event.clickCount == 2 && list.locationToIndex(event.point).let {
                        it >= 0 && list.getCellBounds(it, it).contains(event.point)
                    }) toggle()
            }
        })
        val actions = JPanel(FlowLayout(FlowLayout.LEADING, 4, 4)).apply {
            add(iconButton(AllIcons.General.Add, "Add").apply { addActionListener { editProfile(null) } })
            add(edit.apply { addActionListener { list.selectedValue?.let(::editProfile) } })
            add(delete.apply { addActionListener { deleteSelected() } })
            add(toggle.apply { addActionListener { toggle() } })
        }
        add(actions, BorderLayout.NORTH)
        add(JBScrollPane(list), BorderLayout.CENTER)
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            ConnectionListener.TOPIC, ConnectionListener {
                if (SwingUtilities.isEventDispatchThread()) refresh()
                else ApplicationManager.getApplication().invokeLater {
                    if (!Disposer.isDisposed(this)) refresh()
                }
            },
        )
        refresh()
        ApplicationManager.getApplication().getService(SingleStoreWasmService::class.java).startActiveConnection()
    }

    private fun refresh() {
        val selected = list.selectedValue?.id
        model.clear()
        store.profiles().forEach(model::addElement)
        if (selected != null) {
            val index = (0 until model.size()).firstOrNull { model[it].id == selected }
            if (index != null) list.selectedIndex = index
        }
        updateButtons()
    }

    private fun updateButtons() {
        val selected = list.selectedValue
        edit.isEnabled = selected != null
        delete.isEnabled = selected != null
        toggle.isEnabled = selected != null
        val active = selected != null && selected.id == store.activeId()
        val label = if (active) "Deactivate" else "Activate"
        toggle.icon = if (active) AllIcons.Actions.Suspend else AllIcons.Actions.Execute
        toggle.toolTipText = label
        toggle.accessibleContext.accessibleName = label
    }

    private fun editProfile(profile: ConnectionProfile?) {
        val dialog = ConnectionDialog(project, profile, store)
        if (!dialog.showAndGet()) return
        try {
            store.save(dialog.profile(), dialog.password())
        } catch (error: IllegalArgumentException) {
            Messages.showErrorDialog(project, error.message ?: "Could not save connection.", "SingleStore")
        }
    }

    private fun deleteSelected() {
        val profile = list.selectedValue ?: return
        if (Messages.showYesNoDialog(project, "Delete connection \"${profile.name}\"?", "Delete Connection", null) == Messages.YES) {
            store.delete(profile.id)
        }
    }

    private fun toggle() {
        val profile = list.selectedValue ?: return
        store.activate(if (profile.id == store.activeId()) null else profile.id)
    }

    override fun dispose() = Unit

    companion object {
        private val CONNECTED_ICON = IconLoader.getIcon("/icons/connection-connected.svg", ConnectionsPanel::class.java)
        private val DISCONNECTED_ICON = IconLoader.getIcon("/icons/connection-disconnected.svg", ConnectionsPanel::class.java)
    }
}

private class ConnectionDialog(
    private val project: Project,
    private val existing: ConnectionProfile?,
    private val store: SingleStoreLspSettings,
) : DialogWrapper(project) {
    private val name = JTextField(existing?.name ?: "", 24)
    private val host = JTextField(existing?.host ?: "", 24)
    private val port = JTextField((existing?.port ?: 3306).toString(), 24)
    private val username = JTextField(existing?.username ?: "", 24)
    private val password = JPasswordField(24)
    private val database = JTextField(existing?.database ?: "", 24)
    private val ssl = JCheckBox("Use SSL", existing?.ssl ?: false)
    private val removePassword = JCheckBox("Remove saved password")

    init {
        title = if (existing == null) "Add SingleStore Connection" else "Edit SingleStore Connection"
        init()
    }

    override fun createCenterPanel(): JComponent {
        val panel = JPanel(GridBagLayout())
        var row = 0
        fun addRow(label: String, component: JComponent) {
            panel.add(JLabel(label), GridBagConstraints().apply {
                gridx = 0; gridy = row; anchor = GridBagConstraints.WEST; insets = Insets(4, 4, 4, 8)
            })
            panel.add(component, GridBagConstraints().apply {
                gridx = 1; gridy = row++; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL
                insets = Insets(4, 4, 4, 4)
            })
        }
        addRow("Name", name)
        addRow("Host", host)
        addRow("Port", port)
        addRow("Username", username)
        addRow(if (existing == null) "Password" else "New password (optional)", password)
        if (existing != null) addRow("", removePassword)
        addRow("Database (optional)", database)
        addRow("", ssl)
        addRow("", iconButton(AllIcons.Actions.Execute, "Test connection").apply { addActionListener { testConnection() } })
        return panel
    }

    private fun testConnection() {
        doValidate()?.let {
            Messages.showErrorDialog(project, it.message, "Invalid Connection")
            return
        }
        val values = profile()
        val secret = password() ?: store.password(values.id)
        val settings = SingleStoreLspSettings.State(
            dbHost = values.host, dbPort = values.port, dbUsername = values.username,
            dbPassword = secret, dbName = values.database, dbSsl = values.ssl,
        )
        try {
            val completed = ProgressManager.getInstance().runProcessWithProgressSynchronously({
                SingleStoreSqlExecutor(settings).use { executor ->
                    executor.execute(JsonObject().apply { addProperty("sql", "SELECT 1") })
                }
            }, "Testing SingleStore Connection", true, project)
            if (completed) Messages.showInfoMessage(project, "Connection succeeded.", "SingleStore")
        } catch (error: ProcessCanceledException) {
            throw error
        } catch (error: Exception) {
            Messages.showErrorDialog(project, error.message ?: "Connection failed.", "SingleStore")
        }
    }

    override fun doValidate(): ValidationInfo? {
        if (name.text.isBlank()) return ValidationInfo("Name is required.", name)
        if (host.text.isBlank()) return ValidationInfo("Host is required.", host)
        if (username.text.isBlank()) return ValidationInfo("Username is required.", username)
        if (port.text.toIntOrNull()?.let { it in 1..65535 } != true) {
            return ValidationInfo("Port must be between 1 and 65535.", port)
        }
        if (removePassword.isSelected && password.password.isNotEmpty()) {
            return ValidationInfo("Clear the new password or deselect Remove saved password.", password)
        }
        if (store.profiles().any { it.id != existing?.id && it.name.equals(name.text.trim(), ignoreCase = true) }) {
            return ValidationInfo("A connection with this name already exists.", name)
        }
        return null
    }

    fun profile() = ConnectionProfile(
        existing?.id ?: "", name.text.trim(), host.text.trim(), port.text.toInt(),
        username.text.trim(), database.text.trim(), ssl.isSelected,
    )

    fun password(): String? {
        val value = String(password.password)
        return when {
            removePassword.isSelected -> ""
            value.isNotEmpty() -> value
            existing != null -> null
            else -> ""
        }
    }
}
