package com.singlestore.intellij.settings

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.xmlb.XmlSerializer
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBList
import org.jdom.output.XMLOutputter
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane

class SingleStoreConnectionsTest : BasePlatformTestCase() {
    fun testConnectionPanelTogglesSelection() {
        val store = SingleStoreLspSettings()
        var connected = false
        val panel = ConnectionsPanel(project, store) { connected }
        try {
            store.save(ConnectionProfile(name = "First", host = "one", username = "user"), "")
            @Suppress("UNCHECKED_CAST")
            val list = panel.components.filterIsInstance<JScrollPane>().single().viewport.view as JBList<ConnectionProfile>
            list.selectedIndex = 0
            val buttons = panel.components.filterIsInstance<JPanel>().single().components.filterIsInstance<JButton>()
            assertEquals(setOf("Add", "Edit", "Delete", "Activate"), buttons.map { it.toolTipText }.toSet())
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
            fun rendered() = list.cellRenderer.getListCellRendererComponent(list, list.model.getElementAt(0), 0, false, false) as JLabel
            val disconnected = rendered()
            val disconnectedIcon = disconnected.icon
            assertTrue(disconnected.text.contains("Active, Disconnected"))
            assertTrue(disconnected.accessibleContext.accessibleName.contains("Disconnected"))
            connected = true
            val connectedLabel = rendered()
            assertTrue(connectedLabel.text.contains("Active, Connected"))
            assertTrue(connectedLabel.accessibleContext.accessibleName.contains("Connected"))
            assertNotSame(disconnectedIcon, connectedLabel.icon)
            toggle.doClick()
            assertEquals("", store.activeId())
            assertEquals("Activate", toggle.toolTipText)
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
