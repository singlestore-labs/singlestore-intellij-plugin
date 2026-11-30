package com.singlestore.intellij.settings

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.xmlb.XmlSerializer
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.application.ApplicationManager
import com.intellij.ui.treeStructure.Tree
import com.singlestore.intellij.wasm.SchemaObject
import org.jdom.output.XMLOutputter
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

class SingleStoreConnectionsTest : BasePlatformTestCase() {
    fun testSchemaRefreshIntervalPersistenceAndSettings() {
        val store = SingleStoreLspSettings.getInstance()
        val originalInterval = store.state.schemaRefreshIntervalMinutes
        val originalSqlSetting = store.state.enableForAllSqlFiles
        try {
            val legacy = XmlSerializer.deserialize(org.jdom.Element("State"), SingleStoreLspSettings.State::class.java)
            assertEquals(5, legacy.schemaRefreshIntervalMinutes)
            for (interval in SchemaRefreshInterval.entries) {
                val state = SingleStoreLspSettings.State(schemaRefreshIntervalMinutes = interval.minutes)
                val restored = XmlSerializer.deserialize(XmlSerializer.serialize(state)!!, SingleStoreLspSettings.State::class.java)
                assertEquals(interval.minutes, restored.schemaRefreshIntervalMinutes)
                val localStore = SingleStoreLspSettings()
                localStore.loadState(restored.copy(profilesMigrated = true))
                assertEquals(interval.minutes, localStore.activeSettings().schemaRefreshIntervalMinutes)
            }
            assertThrows(IllegalArgumentException::class.java) { store.setSchemaRefreshInterval(2) }

            val configurable = SingleStoreLspConfigurable()
            val content = (configurable.createComponent() as JPanel).components.filterIsInstance<JPanel>().single()
            val checkbox = content.components.filterIsInstance<JCheckBox>().single()
            val row = content.components.filterIsInstance<JPanel>().single()
            val selector = row.components.filterIsInstance<JComboBox<*>>().single()
            val label = row.components.filterIsInstance<JLabel>().single()
            assertSame(selector, label.labelFor)
            configurable.reset()
            assertFalse(configurable.isModified)
            selector.selectedItem = SchemaRefreshInterval.NEVER
            if (originalInterval == 0) selector.selectedItem = SchemaRefreshInterval.ONE_MINUTE
            assertTrue(configurable.isModified)
            val selected = selector.selectedItem as SchemaRefreshInterval
            configurable.apply()
            assertEquals(selected.minutes, store.state.schemaRefreshIntervalMinutes)
            assertEquals(originalSqlSetting, checkbox.isSelected)
            assertEquals(originalSqlSetting, store.state.enableForAllSqlFiles)
            assertFalse(configurable.isModified)
            selector.selectedItem = SchemaRefreshInterval.THIRTY_MINUTES
            configurable.reset()
            assertEquals(selected, selector.selectedItem)
            assertFalse(configurable.isModified)
        } finally {
            store.state.enableForAllSqlFiles = originalSqlSetting
            store.setSchemaRefreshInterval(originalInterval)
        }
    }

    fun testConnectionPanelTogglesSelection() {
        val store = SingleStoreLspSettings()
        var connected = false
        var catalog: List<SchemaObject>? = null
        val panel = ConnectionsPanel(project, store, { catalog }) { connected }
        try {
            store.save(ConnectionProfile(name = "First", host = "one", username = "user"), "")
            val tree = panel.components.filterIsInstance<JScrollPane>().single().viewport.view as Tree
            fun connectionNode(): DefaultMutableTreeNode =
                (tree.model.root as DefaultMutableTreeNode).getChildAt(0) as DefaultMutableTreeNode
            tree.selectionPath = TreePath(connectionNode().path)
            val buttons = panel.components.filterIsInstance<JPanel>().single().components.filterIsInstance<JButton>()
            assertEquals(setOf("Add", "Edit", "Delete", "Activate", "Refresh schema"), buttons.map { it.toolTipText }.toSet())
            buttons.forEach {
                assertTrue(it.text.isNullOrEmpty())
                assertNotNull(it.icon)
                assertEquals(it.toolTipText, it.accessibleContext.accessibleName)
            }
            val toggle = buttons.single { it.toolTipText == "Activate" }
            toggle.doClick()
            assertEquals(store.profiles().single().id, store.activeId())
            assertEquals("Deactivate", toggle.toolTipText)
            assertEquals("Deactivate", toggle.accessibleContext.accessibleName)
            fun rendered() = tree.cellRenderer.getTreeCellRendererComponent(tree, connectionNode(), false, false, false, 0, false) as JLabel
            val disconnected = rendered()
            val disconnectedIcon = disconnected.icon
            assertTrue(disconnected.text.contains("Active, Disconnected"))
            assertTrue(disconnected.accessibleContext.accessibleName.contains("Disconnected"))
            connected = true
            val connectedLabel = rendered()
            assertTrue(connectedLabel.text.contains("Active, Connected"))
            assertTrue(connectedLabel.accessibleContext.accessibleName.contains("Connected"))
            assertNotSame(disconnectedIcon, connectedLabel.icon)
            catalog = listOf(SchemaObject("Databases", "category", children = listOf(
                SchemaObject("demo", "database", children = listOf(SchemaObject("users", "table"))),
            )))
            ApplicationManager.getApplication().messageBus.syncPublisher(ConnectionListener.TOPIC).connectionsChanged()
            val connection = connectionNode()
            assertTrue(tree.isExpanded(TreePath(connection.path)))
            val databases = connection.getChildAt(0) as DefaultMutableTreeNode
            tree.expandPath(TreePath(databases.path))
            val database = databases.getChildAt(0) as DefaultMutableTreeNode
            tree.expandPath(TreePath(database.path))
            val table = database.getChildAt(0) as DefaultMutableTreeNode
            tree.selectionPath = TreePath(table.path)
            assertTrue(buttons.single { it.toolTipText == "Refresh schema" }.isEnabled)
            ApplicationManager.getApplication().messageBus.syncPublisher(ConnectionListener.TOPIC).connectionsChanged()
            val selected = (tree.lastSelectedPathComponent as DefaultMutableTreeNode).userObject as SchemaObject
            assertEquals("users", selected.name)
            assertTrue(tree.isExpanded(tree.selectionPath.parentPath))
            toggle.doClick()
            assertEquals("", store.activeId())
            assertEquals("Activate", toggle.toolTipText)
            assertEquals(0, connectionNode().childCount)
            assertFalse(buttons.single { it.toolTipText == "Refresh schema" }.isEnabled)
        } finally {
            Disposer.dispose(panel)
            store.profiles().forEach { store.delete(it.id) }
        }
    }

    fun testProfilesActivationEditingAndDeletion() {
        val store = SingleStoreLspSettings()
        store.save(ConnectionProfile(name = "First", host = "one", username = "user"), "secret")
        store.save(ConnectionProfile(name = "Second", host = "two", username = "user"), "other")
        val first = store.profiles()[0]
        val second = store.profiles()[1]
        try {
            assertEquals("", store.activeSettings().dbHost)
            store.activate(first.id)
            assertEquals("one", store.activeSettings().dbHost)
            assertEquals("secret", store.activeSettings().dbPassword)
            store.activate(second.id)
            assertEquals(second.id, store.activeId())
            assertEquals("two", store.activeSettings().dbHost)
            store.save(second.copy(host = "changed"), null)
            assertEquals("changed", store.activeSettings().dbHost)
            assertEquals("other", store.activeSettings().dbPassword)
            store.save(second.copy(host = "changed"), "")
            assertEquals("", store.activeSettings().dbPassword)
            assertThrows(IllegalArgumentException::class.java) {
                store.save(ConnectionProfile(name = "first", host = "x", username = "user"), "")
            }
            assertThrows(IllegalArgumentException::class.java) { store.activate("missing") }
            store.delete(second.id)
            assertEquals("", store.activeId())
            assertEquals("", store.activeSettings().dbHost)
            assertEquals("", store.password(second.id))
            store.activate(first.id)
            store.activate(null)
            assertEquals("", store.activeId())
        } finally {
            store.profiles().forEach { store.delete(it.id) }
        }
    }

    fun testLegacyMigrationAndStateRoundTrip() {
        val legacy = SingleStoreLspSettings.State(
            dbHost = "legacy.example", dbPort = 3307, dbUsername = "legacy",
            dbPassword = "legacy-secret", dbName = "db", dbSsl = true,
        )
        val store = SingleStoreLspSettings()
        store.loadState(legacy)
        val migrated = store.profiles().single()
        try {
            assertEquals(migrated.id, store.activeId())
            assertEquals("legacy-secret", store.activeSettings().dbPassword)
            assertEquals("legacy.example", store.activeSettings().dbHost)
            assertEquals("", store.state.dbPassword)
            val serialized = XmlSerializer.serialize(store.state)!!
            assertFalse(XMLOutputter().outputString(serialized).contains("legacy-secret"))
            val restored = SingleStoreLspSettings()
            restored.loadState(XmlSerializer.deserialize(serialized, SingleStoreLspSettings.State::class.java))
            assertEquals(migrated, restored.profiles().single())
            assertEquals(migrated.id, restored.activeId())
            assertEquals("legacy-secret", restored.activeSettings().dbPassword)
        } finally {
            store.delete(migrated.id)
        }
    }
}
