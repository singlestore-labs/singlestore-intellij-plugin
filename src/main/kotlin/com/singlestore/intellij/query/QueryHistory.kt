package com.singlestore.intellij.query

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.util.messages.Topic
import java.time.Instant

internal data class QueryHistoryEntry(val id: Long, val sql: String, val time: Instant)

internal fun interface QueryHistoryListener {
    fun historyChanged()

    companion object {
        val TOPIC = Topic.create("SingleStore query history", QueryHistoryListener::class.java)
    }
}

@Service(Service.Level.APP)
class QueryHistory {
    private val entries = mutableListOf<QueryHistoryEntry>()
    private var nextId = 0L

    internal fun record(sql: String) {
        synchronized(this) {
            entries.add(QueryHistoryEntry(nextId++, sql, Instant.now()))
        }
        ApplicationManager.getApplication().messageBus.syncPublisher(QueryHistoryListener.TOPIC).historyChanged()
    }

    @Synchronized
    internal fun entries(): List<QueryHistoryEntry> = entries.asReversed().toList()
}
