package com.singlestore.intellij.settings

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.xmlb.XmlSerializer
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.ConfigurationException
import com.intellij.psi.PsiManager
import com.intellij.ui.treeStructure.Tree
import com.singlestore.intellij.lsp.SingleStoreSqlFileType
import com.singlestore.intellij.wasm.SchemaObject
import org.jdom.output.XMLOutputter
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTextField
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

class SingleStoreConnectionsTest : BasePlatformTestCase() {
    fun testQueryRowLimitSettingsAndPersistence() {
        val store = SingleStoreLspSettings.getInstance()
        val oldLimit = store.state.queryRowLimit
        val configurable = SingleStoreLspConfigurable()
        val content = (configurable.createComponent() as JPanel).components.filterIsInstance<JPanel>().single()
        val row = content.components.filterIsInstance<JPanel>()[2]
        val field = row.components.filterIsInstance<JTextField>().single()
        assertSame(field, row.components.filterIsInstance<JLabel>().single().labelFor)
        try {
            assertEquals(200, SingleStoreLspSettings.State().queryRowLimit)
            configurable.reset()
            field.text = "0"
            assertTrue(configurable.isModified)
            assertThrows(ConfigurationException::class.java) { configurable.apply() }
            assertEquals(oldLimit, store.state.queryRowLimit)
            field.text = "250"
            configurable.apply()
            assertEquals(250, store.state.queryRowLimit)
            val saved = XmlSerializer.serialize(store.state)!!
            assertEquals(250, XmlSerializer.deserialize(saved, SingleStoreLspSettings.State::class.java).queryRowLimit)
            field.text = "99"
            configurable.reset()
            assertEquals("250", field.text)
        } finally {
            store.state.queryRowLimit = oldLimit
        }
    }

    fun testSchemaRefreshIntervalPersistenceAndSettings() {
        val store = SingleStoreLspSettings.getInstance()
        val originalInterval = store.state.schemaRefreshIntervalMinutes
        val originalPattern = store.state.fileNamePattern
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
            val logo = content.components.filterIsInstance<JLabel>().single()
            assertTrue(logo.icon.iconWidth > 0)
            assertEquals("SingleStore", logo.accessibleContext.accessibleName)
            val row = content.components.filterIsInstance<JPanel>()[1]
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
            assertEquals(originalPattern, store.state.fileNamePattern)
            assertFalse(configurable.isModified)
            selector.selectedItem = SchemaRefreshInterval.THIRTY_MINUTES
            configurable.reset()
            assertEquals(selected, selector.selectedItem)
            assertFalse(configurable.isModified)
        } finally {
            store.setSchemaRefreshInterval(originalInterval)
        }
    }

    fun testFileNamePatternMigrationAndRoundTrip() {
        val legacy = SingleStoreLspSettings.State(profilesMigrated = true, enableForAllSqlFiles = true)
        val store = SingleStoreLspSettings()
        store.loadState(legacy)
        assertEquals("*.sql", store.state.fileNamePattern)
        assertFalse(store.state.enableForAllSqlFiles)

        val custom = SingleStoreLspSettings.State(profilesMigrated = true, fileNamePattern = "query-?.ss")
        val restored = XmlSerializer.deserialize(XmlSerializer.serialize(custom)!!, SingleStoreLspSettings.State::class.java)
        store.loadState(restored)
        assertEquals("query-?.ss", store.state.fileNamePattern)

        val oldDefault = XmlSerializer.deserialize(org.jdom.Element("State"), SingleStoreLspSettings.State::class.java)
        assertEquals(DEFAULT_FILE_NAME_PATTERN, oldDefault.fileNamePattern)
    }

    fun testFileNamePatternSettingsAndRecognition() {
        val store = SingleStoreLspSettings.getInstance()
        val originalPattern = store.state.fileNamePattern
        val originalInterval = store.state.schemaRefreshIntervalMinutes
        val configurable = SingleStoreLspConfigurable()
        val content = (configurable.createComponent() as JPanel).components.filterIsInstance<JPanel>().single()
        val row = content.components.filterIsInstance<JPanel>()[0]
        val selector = row.components.filterIsInstance<JComboBox<*>>().single()
        assertTrue(selector.isEditable)
        assertSame(selector, row.components.filterIsInstance<JLabel>().single().labelFor)
        assertEquals(listOf(DEFAULT_FILE_NAME_PATTERN, "*.sql"), (0 until selector.itemCount).map(selector::getItemAt))
        fun applyPattern(pattern: String) {
            selector.editor.item = pattern
            configurable.apply()
        }
        try {
            configurable.reset()
            val defaultFile = myFixture.addFileToProject("default.s2db.sql", "SELECT 1").virtualFile
            val sqlFile = myFixture.addFileToProject("ordinary.SQL", "SELECT 1").virtualFile
            val customFile = myFixture.addFileToProject("query-A.ss", "SELECT 1").virtualFile
            val otherFile = myFixture.addFileToProject("query-AB.ss", "SELECT 1").virtualFile

            applyPattern(DEFAULT_FILE_NAME_PATTERN)
            assertEquals(SingleStoreSqlFileType.INSTANCE, defaultFile.fileType)
            assertNotSame(SingleStoreSqlFileType.INSTANCE, sqlFile.fileType)
            applyPattern("*.sql")
            assertEquals(SingleStoreSqlFileType.INSTANCE, defaultFile.fileType)
            assertEquals(SingleStoreSqlFileType.INSTANCE, sqlFile.fileType)
            applyPattern("query-?.ss")
            assertEquals(SingleStoreSqlFileType.INSTANCE, customFile.fileType)
            assertNotSame(SingleStoreSqlFileType.INSTANCE, defaultFile.fileType)
            assertNotSame(SingleStoreSqlFileType.INSTANCE, sqlFile.fileType)
            assertNotSame(SingleStoreSqlFileType.INSTANCE, otherFile.fileType)
            myFixture.configureFromExistingVirtualFile(customFile)
            assertEquals(SingleStoreSqlFileType.INSTANCE, myFixture.file.fileType)
            assertFalse(configurable.isModified)
            applyPattern("*.sql")
            assertNotSame(SingleStoreSqlFileType.INSTANCE, PsiManager.getInstance(project).findFile(customFile)?.fileType)
            applyPattern("query-?.ss")
            assertEquals(SingleStoreSqlFileType.INSTANCE, PsiManager.getInstance(project).findFile(customFile)?.fileType)
            selector.editor.item = "*.sql"
            assertTrue(configurable.isModified)
            configurable.reset()
            assertEquals("query-?.ss", selector.editor.item)
            selector.editor.item = "  "
            assertThrows(ConfigurationException::class.java) { configurable.apply() }
            selector.editor.item = "dir/*.sql"
            assertThrows(ConfigurationException::class.java) { configurable.apply() }
            assertEquals("query-?.ss", store.state.fileNamePattern)
            assertEquals(originalInterval, store.state.schemaRefreshIntervalMinutes)
        } finally {
            selector.editor.item = originalPattern
            configurable.apply()
        }
    }

    fun testConnectionPanelTogglesSelection() {
        val store = SingleStoreLspSettings()
        var connected = false
        var catalog: List<SchemaObject>? = null
        val panel = ConnectionsPanel(project, store, { catalog }) { connected }
        try {
            store.save(ConnectionProfile(name = "First", host = "one", username = "user"), "")
            val tree = (panel.components.filterIsInstance<JSplitPane>().single().topComponent as JScrollPane).viewport.view as Tree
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
