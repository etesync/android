package com.etesync.syncadapter.resource

import android.content.ContentProviderClient
import android.content.Context
import at.bitfire.synctools.storage.TaskProvider
import at.bitfire.synctools.storage.TaskProvider.ProviderName

val TASK_PROVIDERS = listOf(ProviderName.OpenTasks, ProviderName.TasksOrg, ProviderName.JtxBoard)

class TaskProviderClient(val name: ProviderName, val client: ContentProviderClient) : AutoCloseable {

    override fun close() = client.close()

    companion object {
        fun acquire(context: Context, name: ProviderName): TaskProviderClient? =
                TaskProvider.acquireRecentClient(context, name)?.let { TaskProviderClient(name, it) }

        fun fromProviderClient(context: Context, name: ProviderName, client: ContentProviderClient): TaskProviderClient {
            TaskProvider.checkVersion(context, name)
            return TaskProviderClient(name, client)
        }
    }
}
