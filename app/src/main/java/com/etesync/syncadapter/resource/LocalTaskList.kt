/*
 * Copyright © 2013 – 2015 Ricki Hirner (bitfire web engineering).
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the GNU Public License v3.0
 * which accompanies this distribution, and is available at
 * http://www.gnu.org/licenses/gpl.html
 */

package com.etesync.syncadapter.resource

import android.accounts.Account
import android.content.ContentValues
import android.content.Context
import android.content.Entity
import androidx.core.content.contentValuesOf
import at.bitfire.synctools.icalendar.AssociatedTasks
import at.bitfire.synctools.mapping.tasks.DmfsTaskBuilder
import at.bitfire.synctools.storage.LocalStorageClient
import at.bitfire.synctools.storage.TaskProvider.ProviderName
import at.bitfire.synctools.storage.tasks.DmfsTaskList
import at.bitfire.synctools.storage.tasks.DmfsTaskListProvider
import at.bitfire.synctools.storage.tasks.TaskAndExceptions
import com.etesync.syncadapter.CachedCollection
import com.etesync.syncadapter.model.JournalEntity
import com.etesync.syncadapter.log.Logger
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.util.logging.Level
import org.dmfs.tasks.contract.TaskContract.TaskLists
import org.dmfs.tasks.contract.TaskContract.Tasks

class LocalTaskList(
        val dmfsTaskList: DmfsTaskList
): LocalCollection<LocalTask> {
    companion object {
        val defaultColor = -0x743cb6     // light green 500

        /** Version of how tasks are stored in the list; lists of older app versions have none */
        internal const val COLUMN_DATA_VERSION = TaskLists.SYNC8
        internal const val DATA_VERSION = 1

        /** Where app versions before synctools kept the UID and SEQUENCE of tasks; synctools keeps flags in SYNC2 */
        internal const val LEGACY_COLUMN_UID = Tasks.SYNC2
        internal const val LEGACY_COLUMN_SEQUENCE = Tasks.SYNC3

        fun tasksProviderAvailable(context: Context, provider: ProviderName): Boolean =
                context.packageManager.resolveContentProvider(provider.authority, 0) != null

        fun taskListProvider(account: Account, provider: TaskProviderClient) =
                DmfsTaskListProvider(account, LocalStorageClient(provider.client), provider.name)

        fun create(account: Account, provider: TaskProviderClient, journalEntity: JournalEntity): Long =
                taskListProvider(account, provider).createTaskList(newTaskListValues(account, valuesFromCollectionInfo(journalEntity, true)))

        fun create(account: Account, provider: TaskProviderClient, cachedCollection: CachedCollection): Long =
                taskListProvider(account, provider).createTaskList(newTaskListValues(account, valuesFromCachedCollection(cachedCollection, true)))

        private fun newTaskListValues(account: Account, values: ContentValues): ContentValues {
            values.put(TaskLists.OWNER, account.name)
            values.put(TaskLists.SYNC_ENABLED, 1)
            values.put(TaskLists.VISIBLE, 1)
            values.put(COLUMN_DATA_VERSION, DATA_VERSION)
            return values
        }

        fun find(account: Account, provider: TaskProviderClient, where: String?, whereArgs: Array<String>?): List<LocalTaskList> =
                taskListProvider(account, provider).findTaskLists(where, whereArgs).map { LocalTaskList(it).apply { tryMigrateLegacyData() } }

        fun findByName(account: Account, provider: TaskProviderClient, name: String): LocalTaskList? =
                find(account, provider, "${TaskLists._SYNC_ID}=?", arrayOf(name)).firstOrNull()

        private fun valuesFromCollectionInfo(journalEntity: JournalEntity, withColor: Boolean): ContentValues {
            val info = journalEntity.info
            val values = ContentValues(3)
            values.put(TaskLists._SYNC_ID, info.uid)
            values.put(TaskLists.LIST_NAME, if (info.displayName.isNullOrBlank()) info.uid else info.displayName)

            if (withColor)
                values.put(TaskLists.LIST_COLOR, info.color ?: defaultColor)

            return values
        }

        private fun valuesFromCachedCollection(cachedCollection: CachedCollection, withColor: Boolean): ContentValues {
            val col = cachedCollection.col
            val meta = cachedCollection.meta
            val values = ContentValues(3)
            values.put(TaskLists._SYNC_ID, col.uid)
            values.put(TaskLists.LIST_NAME, meta.name)

            if (withColor)
                values.put(TaskLists.LIST_COLOR, LocalCalendar.parseColor(meta.color))

            return values
        }
    }

    val providerName: ProviderName
        get() = dmfsTaskList.providerName

    val id: Long
        get() = dmfsTaskList.id

    val name: String?
        get() = dmfsTaskList.name

    val syncId: String?
        get() = dmfsTaskList.syncId

    override val url: String?
        get() = syncId

    fun update(journalEntity: JournalEntity, updateColor: Boolean) =
            dmfsTaskList.update(valuesFromCollectionInfo(journalEntity, updateColor))

    fun update(cachedCollection: CachedCollection, updateColor: Boolean) =
            dmfsTaskList.update(valuesFromCachedCollection(cachedCollection, updateColor))

    fun delete() = dmfsTaskList.delete()

    private fun tryMigrateLegacyData() {
        try {
            migrateLegacyData()
        } catch (e: Exception) {
            Logger.log.log(Level.WARNING, "Couldn't migrate task list $id, will retry", e)
        }
    }

    /**
     * Moves the UID and SEQUENCE of tasks stored by app versions before synctools into the columns synctools uses,
     * without marking anything dirty. Runs once per task list.
     */
    fun migrateLegacyData() {
        if ((dmfsTaskList.values.getAsInteger(COLUMN_DATA_VERSION) ?: 0) >= DATA_VERSION)
            return

        var migrated = 0
        dmfsTaskList.iterateTaskRows(arrayOf(Tasks._ID, LEGACY_COLUMN_UID, LEGACY_COLUMN_SEQUENCE),
                "$LEGACY_COLUMN_UID IS NOT NULL OR $LEGACY_COLUMN_SEQUENCE IS NOT NULL", null) { row ->
            val values = ContentValues()
            row.getAsString(LEGACY_COLUMN_UID)?.let { values.put(Tasks._UID, it) }
            row.getAsInteger(LEGACY_COLUMN_SEQUENCE)?.let { values.put(Tasks.SYNC_VERSION, it) }
            values.putNull(LEGACY_COLUMN_UID)
            values.putNull(LEGACY_COLUMN_SEQUENCE)
            dmfsTaskList.updateTaskRow(row.getAsLong(Tasks._ID), values)
            migrated++
        }
        Logger.log.info("Migrated $migrated tasks of task list $id to the current data version")

        dmfsTaskList.update(contentValuesOf(COLUMN_DATA_VERSION to DATA_VERSION))
        dmfsTaskList.values.put(COLUMN_DATA_VERSION, DATA_VERSION)
    }


    /**
     * Every row is a task of its own, including the exceptions of recurring tasks (rows with ORIGINAL_INSTANCE_ID),
     * as with ical4android: they were synced as separate items, and synctools can't map exceptions of tasks yet.
     */
    private fun queryTasks(where: String?, whereArgs: Array<String>?): List<LocalTask> = runBlocking {
        dmfsTaskList.queryTasks(where, whereArgs).toList()
    }.map { LocalTask(this, TaskAndExceptions(it, emptyList())) }

    override fun findDeleted() = queryTasks("${Tasks._DELETED}!=0", null)

    override fun findDirty(limit: Int?): List<LocalTask> {
        val ids = mutableListOf<Long>()
        dmfsTaskList.iterateTaskRows(arrayOf(Tasks._ID),
                "${Tasks._DIRTY}!=0 AND ${Tasks._DELETED}==0", null) { row ->
            ids += row.getAsLong(Tasks._ID)
        }
        return ids.sorted().let { if (limit != null) it.take(limit) else it }.mapNotNull { id ->
            dmfsTaskList.getTask(id)?.let { LocalTask(this, TaskAndExceptions(it, emptyList())) }
        }.onEach { it.increaseSequence() }
    }

    override fun findAll(): List<LocalTask> =
            queryTasks(null, null)

    override fun findWithoutFileName(): List<LocalTask> =
            queryTasks("${Tasks._SYNC_ID} IS NULL", null)

    override fun findByUid(uid: String): LocalTask? =
            queryTasks("${LocalTask.COLUMN_UID}=?", arrayOf(uid)).firstOrNull()

    override fun findByFilename(filename: String): LocalTask? =
            queryTasks("${Tasks._SYNC_ID}=?", arrayOf(filename)).firstOrNull()

    override fun count(): Long =
            dmfsTaskList.countTasks().toLong()


    /** Adds a task that was downloaded or imported; imported tasks are added as dirty, so that they're uploaded. */
    fun add(tasks: AssociatedTasks, fileName: String?, eTag: String?, asDirty: Boolean = false): Long =
            dmfsTaskList.addTask(build(tasks, fileName, eTag, asDirty))

    fun update(local: LocalTask, tasks: AssociatedTasks, fileName: String?, eTag: String?, asDirty: Boolean = false) =
            local.update(build(tasks, fileName, eTag, asDirty))

    /** The main task only; synctools drops the exceptions of tasks anyway */

    private fun build(tasks: AssociatedTasks, fileName: String?, eTag: String?, asDirty: Boolean): Entity {
        // tasks written by synctools have flags in SYNC2, which the migration would take for a UID
        migrateLegacyData()
        val built = DmfsTaskBuilder(dmfsTaskList, fileName, eTag, 0).build(tasks).main
        if (asDirty)
            built.entityValues.put(Tasks._DIRTY, 1)
        return built
    }
}
