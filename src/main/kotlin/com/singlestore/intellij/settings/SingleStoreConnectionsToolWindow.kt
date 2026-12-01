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
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.singlestore.intellij.query.QueryHistoryPanel
import com.singlestore.intellij.wasm.SchemaObject
import com.singlestore.intellij.wasm.SingleStoreSqlExecutor
import com.singlestore.intellij.wasm.SingleStoreWasmService
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JTextField
import javax.swing.JSplitPane
import javax.swing.SwingUtilities
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeWillExpandListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeCellRenderer
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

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
    private val schema: (String) -> List<SchemaObject>? = {
        ApplicationManager.getApplication().getService(SingleStoreWasmService::class.java).schema(it)
    },
    private val isConnected: (String) -> Boolean = {
        ApplicationManager.getApplication().getService(SingleStoreWasmService::class.java).isConnected(it)
    },
) : JPanel(BorderLayout()), Disposable {
    @Volatile
    private var disposed = false
    private val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    private val tree = Tree(model)
    private val edit = iconButton(AllIcons.Actions.Edit, "Edit")
    private val delete = iconButton(AllIcons.General.Remove, "Delete")
    private val toggle = iconButton(AllIcons.Actions.Execute, "Activate")
    private val refreshSchema = iconButton(AllIcons.Actions.Refresh, "Refresh schema")
    private var previousActive = ""

    private class SchemaNode(val item: SchemaObject) : DefaultMutableTreeNode(item) {
        var loaded = false
        init {
            if (item.children.isNotEmpty()) add(DefaultMutableTreeNode())
        }
    }

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
        tree.addTreeWillExpandListener(object : TreeWillExpandListener {
            override fun treeWillExpand(event: TreeExpansionEvent) {
                (event.path.lastPathComponent as? SchemaNode)?.let(::loadChildren)
            }
            override fun treeWillCollapse(event: TreeExpansionEvent) = Unit
        })
        tree.cellRenderer = object : DefaultTreeCellRenderer() {
            override fun getTreeCellRendererComponent(
                tree: javax.swing.JTree, value: Any?, selected: Boolean, expanded: Boolean,
                leaf: Boolean, row: Int, focus: Boolean,
            ): java.awt.Component {
                super.getTreeCellRendererComponent(tree, value, selected, expanded, leaf, row, focus)
                when (val item = (value as DefaultMutableTreeNode).userObject) {
                    is ConnectionProfile -> {
                        val active = if (item.id == store.activeId()) "Active" else "Inactive"
                        val connected = isConnected(item.id)
                        val status = if (connected) "Connected" else "Disconnected"
                        text = "${item.name}  —  $active, $status  (${item.username}@${item.host}:${item.port})"
                        icon = if (connected) CONNECTED_ICON else DISCONNECTED_ICON
                        toolTipText = status
                    }
                    is SchemaObject -> {
                        text = item.name + (item.detail?.let { "  —  $it" } ?: "")
                        icon = schemaIcon(item.kind)
                        toolTipText = text
                    }
                }
                getAccessibleContext().accessibleName = text
                return this
            }
        }
        tree.addTreeSelectionListener { updateButtons() }
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                val path = tree.getPathForLocation(event.x, event.y)
                val bounds = path?.let(tree::getPathBounds)
                if (event.clickCount == 2 && bounds != null && bounds.contains(event.point) &&
                    (path.lastPathComponent as DefaultMutableTreeNode).userObject is ConnectionProfile
                ) toggle()
            }
        })
        val actions = JPanel(FlowLayout(FlowLayout.LEADING, 4, 4)).apply {
            add(iconButton(AllIcons.General.Add, "Add").apply { addActionListener { editProfile(null) } })
            add(edit.apply { addActionListener { selectedProfile()?.let(::editProfile) } })
            add(delete.apply { addActionListener { deleteSelected() } })
            add(toggle.apply { addActionListener { toggle() } })
            add(refreshSchema.apply {
                addActionListener {
                    ApplicationManager.getApplication().getService(SingleStoreWasmService::class.java).refreshSchema()
                }
            })
        }
        add(actions, BorderLayout.NORTH)
        val historyPanel = QueryHistoryPanel(project)
        Disposer.register(this, historyPanel)
        add(JSplitPane(JSplitPane.VERTICAL_SPLIT, JBScrollPane(tree), historyPanel).apply {
            resizeWeight = 0.65
        }, BorderLayout.CENTER)
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            ConnectionListener.TOPIC, ConnectionListener {
                if (SwingUtilities.isEventDispatchThread()) refresh()
                else ApplicationManager.getApplication().invokeLater {
                    if (!disposed) refresh()
                }
            },
        )
        refresh()
        ApplicationManager.getApplication().getService(SingleStoreWasmService::class.java).startActiveConnection()
    }

    private fun refresh() {
        val selected = tree.selectionPath?.let(::pathKey)
        val selectedProfileId = selectedProfile()?.id
        val expanded = mutableSetOf<List<String>>()
        tree.getExpandedDescendants(TreePath(root.path))?.let { paths ->
            while (paths.hasMoreElements()) expanded.add(pathKey(paths.nextElement()))
        }
        val active = store.activeId()
        root.removeAllChildren()
        for (profile in store.profiles()) {
            val node = DefaultMutableTreeNode(profile)
            root.add(node)
            if (profile.id == active) {
                val objects = schema(profile.id)
                val objectsToShow = when {
                    objects == null -> listOf(SchemaObject("Schema not loaded", "status"))
                    objects.isEmpty() -> listOf(SchemaObject("No schema objects returned", "status"))
                    else -> objects
                }
                objectsToShow.forEach { node.add(SchemaNode(it)) }
            }
        }
        model.reload()
        expanded.sortedBy { it.size }.forEach { findPath(it)?.let(tree::expandPath) }
        if (active.isNotEmpty() && active != previousActive) findPath(listOf("connection:$active"))?.let(tree::expandPath)
        previousActive = active
        val selection = selected?.let(::findPath) ?: selectedProfileId?.let { findPath(listOf("connection:$it")) }
        if (selection != null) tree.selectionPath = selection
        updateButtons()
    }

    private fun loadChildren(node: SchemaNode) {
        if (node.loaded) return
        node.loaded = true
        node.removeAllChildren()
        node.item.children.forEach { node.add(SchemaNode(it)) }
        model.nodeStructureChanged(node)
    }

    private fun findPath(keys: List<String>): TreePath? {
        var node = root
        for (key in keys) {
            if (node is SchemaNode) loadChildren(node)
            val children = node.children()
            var next: DefaultMutableTreeNode? = null
            while (children.hasMoreElements()) {
                val child = children.nextElement() as DefaultMutableTreeNode
                if (nodeKey(child) == key) {
                    next = child
                    break
                }
            }
            node = next ?: return null
        }
        return TreePath(node.path)
    }

    private fun pathKey(path: TreePath): List<String> =
        path.path.drop(1).map { nodeKey(it as DefaultMutableTreeNode) }

    private fun nodeKey(node: DefaultMutableTreeNode): String =
        when (val item = node.userObject) {
            is ConnectionProfile -> "connection:${item.id}"
            is SchemaObject -> "${item.kind}:${item.name}"
            else -> error("Unknown connection tree item")
        }

    private fun selectedProfile(): ConnectionProfile? {
        var node = tree.lastSelectedPathComponent as? DefaultMutableTreeNode
        while (node != null) {
            (node.userObject as? ConnectionProfile)?.let { return it }
            node = node.parent as? DefaultMutableTreeNode
        }
        return null
    }

    private fun updateButtons() {
        val selected = selectedProfile()
        edit.isEnabled = selected != null
        delete.isEnabled = selected != null
        toggle.isEnabled = selected != null
        val active = selected != null && selected.id == store.activeId()
        refreshSchema.isEnabled = active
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
        val profile = selectedProfile() ?: return
        if (Messages.showYesNoDialog(project, "Delete connection \"${profile.name}\"?", "Delete Connection", null) == Messages.YES) {
            store.delete(profile.id)
        }
    }

    private fun toggle() {
        val profile = selectedProfile() ?: return
        store.activate(if (profile.id == store.activeId()) null else profile.id)
    }

    override fun dispose() { disposed = true }

    companion object {
        private val CONNECTED_ICON = IconLoader.getIcon("/icons/connection-connected.svg", ConnectionsPanel::class.java)
        private val DISCONNECTED_ICON = IconLoader.getIcon("/icons/connection-disconnected.svg", ConnectionsPanel::class.java)

        private fun schemaIcon(kind: String): Icon = when (kind) {
            "category" -> AllIcons.Nodes.Folder
            "database" -> AllIcons.Nodes.DataTables
            "table", "view", "projection" -> AllIcons.Nodes.DataTables
            "column", "parameter" -> AllIcons.Nodes.DataColumn
            "index" -> AllIcons.Nodes.FieldPK
            "function" -> AllIcons.Nodes.Function
            "group", "role" -> AllIcons.General.Groups
            "user" -> AllIcons.General.User
            "variable" -> AllIcons.Nodes.Variable
            "status" -> AllIcons.General.Information
            else -> AllIcons.Nodes.Field
        }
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
