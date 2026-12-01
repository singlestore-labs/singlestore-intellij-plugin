package com.singlestore.intellij.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.ProjectManager
import com.intellij.util.xmlb.XmlSerializerUtil
import com.intellij.util.messages.Topic
import com.singlestore.intellij.wasm.SingleStoreWasmService
import com.singlestore.intellij.query.SingleStoreQueryService
import java.util.UUID

internal const val DEFAULT_FILE_NAME_PATTERN = "*.s2db.sql"

data class ConnectionProfile(
    var id: String = "",
    var name: String = "",
    var host: String = "",
    var port: Int = 3306,
    var username: String = "",
    var database: String = "",
    var ssl: Boolean = false,
)

internal enum class SchemaRefreshInterval(val minutes: Int, private val label: String) {
    NEVER(0, "Never (0)"),
    ONE_MINUTE(1, "1 minute"),
    FIVE_MINUTES(5, "5 minutes"),
    TEN_MINUTES(10, "10 minutes"),
    THIRTY_MINUTES(30, "30 minutes");

    override fun toString(): String = label

    companion object {
        fun fromMinutes(minutes: Int): SchemaRefreshInterval =
            requireNotNull(entries.find { it.minutes == minutes }) { "Unsupported schema refresh interval: $minutes minutes" }
    }
}

fun interface ConnectionListener {
    fun connectionsChanged()

    companion object {
        @JvmField
        val TOPIC = Topic.create("SingleStore connections", ConnectionListener::class.java)
    }
}

@Service(Service.Level.APP)
@State(name = "SingleStoreLspSettings", storages = [Storage("singlestore-lsp.xml")])
class SingleStoreLspSettings : PersistentStateComponent<SingleStoreLspSettings.State> {
    data class State(
        var serverAddress: String = "127.0.0.1:8080",
        var dbHost: String = "127.0.0.1",
        var dbPort: Int = 3306,
        var dbUsername: String = "root",
        var dbPassword: String = "",
        var dbName: String = "",
        var dbSsl: Boolean = false,
        var enableForAllSqlFiles: Boolean = false,
        var fileNamePattern: String = DEFAULT_FILE_NAME_PATTERN,
        var schemaRefreshIntervalMinutes: Int = 5,
        var profilesMigrated: Boolean = false,
        var connections: MutableList<ConnectionProfile> = mutableListOf(),
        var activeConnectionId: String = "",
        var queryRowLimit: Int = 200,
    )

    private var state = State(profilesMigrated = true)

    override fun getState(): State = state

    @Synchronized
    override fun loadState(state: State) {
        XmlSerializerUtil.copyBean(state, this.state)
        if (this.state.enableForAllSqlFiles) {
            if (this.state.fileNamePattern == DEFAULT_FILE_NAME_PATTERN) this.state.fileNamePattern = "*.sql"
            this.state.enableForAllSqlFiles = false
        }
        if (!this.state.profilesMigrated) {
            if (state.dbHost.isNotBlank() && state.dbUsername.isNotBlank()) {
                val profile = ConnectionProfile(
                    UUID.randomUUID().toString(), "Migrated connection", state.dbHost, state.dbPort,
                    state.dbUsername, state.dbName, state.dbSsl,
                )
                setPassword(profile.id, state.dbPassword)
                this.state.connections.add(profile)
                this.state.activeConnectionId = profile.id
            }
            this.state.dbPassword = ""
            this.state.dbHost = ""
            this.state.profilesMigrated = true
        }
    }

    @Synchronized
    fun profiles(): List<ConnectionProfile> = state.connections.map { it.copy() }

    @Synchronized
    fun activeId(): String = state.activeConnectionId

    @Synchronized
    internal fun fileNamePattern(): String = state.fileNamePattern

    @Synchronized
    internal fun setFileNamePattern(pattern: String) {
        state.fileNamePattern = pattern
    }

    fun password(id: String): String =
        PasswordSafe.instance.getPassword(CredentialAttributes("SingleStore connection $id")) ?: ""

    private fun setPassword(id: String, password: String) {
        val attributes = CredentialAttributes("SingleStore connection $id")
        PasswordSafe.instance.set(attributes, if (password.isEmpty()) null else Credentials(null, password))
    }

    fun save(profile: ConnectionProfile, password: String?) {
        val restart = synchronized(this) {
            require(profile.name.isNotBlank() && profile.host.isNotBlank() && profile.username.isNotBlank()) {
                "Connection name, host, and username are required."
            }
            require(profile.port in 1..65535) { "Port must be between 1 and 65535." }
            require(state.connections.none { it.id != profile.id && it.name.equals(profile.name, ignoreCase = true) }) {
                "A connection named \"${profile.name}\" already exists."
            }
            val index = state.connections.indexOfFirst { it.id == profile.id }
            if (profile.id.isNotEmpty()) require(index >= 0) { "The connection no longer exists." }
            val updated = profile.copy(id = profile.id.ifEmpty { UUID.randomUUID().toString() })
            if (password != null) setPassword(updated.id, password)
            if (index < 0) state.connections.add(updated) else state.connections[index] = updated
            updated.id == state.activeConnectionId
        }
        changed(restart)
    }

    fun activate(id: String?) {
        synchronized(this) {
            require(id == null || state.connections.any { it.id == id }) { "The connection no longer exists." }
            val next = id ?: ""
            if (state.activeConnectionId == next) return
            state.activeConnectionId = next
        }
        changed(true)
    }

    fun setSchemaRefreshInterval(minutes: Int) {
        SchemaRefreshInterval.fromMinutes(minutes)
        synchronized(this) {
            if (state.schemaRefreshIntervalMinutes == minutes) return
            state.schemaRefreshIntervalMinutes = minutes
        }
        ApplicationManager.getApplication().getService(SingleStoreWasmService::class.java)
            .updateSchemaRefreshInterval()
    }

    @Synchronized
    internal fun schemaRefreshIntervalMinutes(): Int = state.schemaRefreshIntervalMinutes

    fun delete(id: String) {
        val active = synchronized(this) {
            require(state.connections.any { it.id == id }) { "The connection no longer exists." }
            setPassword(id, "")
            state.connections.removeIf { it.id == id }
            val wasActive = state.activeConnectionId == id
            if (wasActive) state.activeConnectionId = ""
            wasActive
        }
        changed(active)
    }

    @Synchronized
    internal fun activeSettings(): State {
        val profile = state.connections.find { it.id == state.activeConnectionId }
        return State(
            dbHost = profile?.host ?: "",
            dbPort = profile?.port ?: 3306,
            dbUsername = profile?.username ?: "",
            dbPassword = if (profile == null) "" else password(profile.id),
            dbName = profile?.database ?: "",
            dbSsl = profile?.ssl ?: false,
            schemaRefreshIntervalMinutes = state.schemaRefreshIntervalMinutes,
        )
    }

    private fun changed(restart: Boolean) {
        val app = ApplicationManager.getApplication()
        if (restart) {
            app.getService(SingleStoreQueryService::class.java).invalidateConnection()
            val service = app.getService(SingleStoreWasmService::class.java)
            service.restart()
            if (activeId().isNotEmpty()) service.startActiveConnection()
            ProjectManager.getInstance().openProjects.forEach {
                if (!it.isDisposed) DaemonCodeAnalyzer.getInstance(it).restart()
            }
        }
        app.messageBus.syncPublisher(ConnectionListener.TOPIC).connectionsChanged()
    }

    companion object {
        fun getInstance(): SingleStoreLspSettings = ApplicationManager.getApplication().getService(SingleStoreLspSettings::class.java)
    }
}
