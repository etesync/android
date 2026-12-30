/*
 * Copyright © Ricki Hirner (bitfire web engineering).
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the GNU Public License v3.0
 * which accompanies this distribution, and is available at
 * http://www.gnu.org/licenses/gpl.html
 */

package com.etesync.syncadapter.syncadapter

import android.accounts.Account
import android.content.Context
import android.content.SyncResult
import android.os.Bundle
import at.bitfire.synctools.icalendar.AssociatedTasks
import com.etebase.client.Item
import com.etesync.syncadapter.AccountSettings
import com.etesync.syncadapter.Constants
import com.etesync.syncadapter.R
import com.etesync.journalmanager.JournalEntryManager
import com.etesync.syncadapter.log.Logger
import com.etesync.syncadapter.model.CollectionInfo
import com.etesync.journalmanager.model.SyncEntry
import com.etesync.syncadapter.resource.LocalTask
import com.etesync.syncadapter.resource.LocalTaskList
import okhttp3.HttpUrl
import com.etesync.syncadapter.resource.ItemParsing
import com.etesync.syncadapter.resource.uid

/**
 * Synchronization manager for CalDAV collections; handles tasks (VTODO)
 */
class TasksSyncManager(
        context: Context,
        account: Account,
        accountSettings: AccountSettings,
        extras: Bundle,
        authority: String,
        syncResult: SyncResult,
        taskList: LocalTaskList,
        private val remote: HttpUrl
): SyncManager<LocalTask>(context, account, accountSettings, extras, authority, syncResult, taskList.url!!, CollectionInfo.Type.TASKS, account.name) {

    override val syncErrorTitle: String
        get() = context.getString(R.string.sync_error_tasks, account.name)

    override val syncSuccessfullyTitle: String
        get() = context.getString(R.string.sync_successfully_tasks, localTaskList().name!!,
                account.name)

    init {
        localCollection = taskList
    }

    override fun notificationId(): Int {
        return Constants.NOTIFICATION_TASK_SYNC
    }

    override fun prepare(): Boolean {
        if (!super.prepare())
            return false

        localTaskList().migrateLegacyData()

        if (isLegacy) {
            journal = JournalEntryManager(httpClient.okHttpClient, remote, localTaskList().url!!)
        }
        return true
    }

    // helpers

    private fun localTaskList(): LocalTaskList {
        return localCollection as LocalTaskList
    }

    private fun parseFirstTask(ics: String): AssociatedTasks? {
        val tasks = ItemParsing.parseTasks(ics)
        if (tasks.isEmpty()) {
            Logger.log.warning("Received VCard without data, ignoring")
            return null
        } else if (tasks.size > 1) {
            Logger.log.warning("Received multiple VCALs, using first one")
        }
        return tasks[0]
    }

    override fun processItem(item: Item) {
        val local = localCollection!!.findByFilename(item.uid)

        if (!item.isDeleted) {
            val task = parseFirstTask(String(item.content)) ?: return
            processTask(task, local, item.uid, item.etag)
        } else {
            if (local != null) {
                Logger.log.info("Removing local record #" + local.id + " which has been deleted on the server")
                local.delete()
            } else {
                Logger.log.warning("Tried deleting a non-existent record: " + item.uid)
            }
        }
    }

    override fun processSyncEntryImpl(cEntry: SyncEntry) {
        val task = parseFirstTask(cEntry.content) ?: return
        val uid = task.uid
        val local = uid?.let { localCollection!!.findByUid(it) }

        if (cEntry.isAction(SyncEntry.Actions.ADD) || cEntry.isAction(SyncEntry.Actions.CHANGE)) {
            processTask(task, local, uid, uid)
        } else {
            if (local != null) {
                Logger.log.info("Removing local record #" + local.id + " which has been deleted on the server")
                local.delete()
            } else {
                Logger.log.warning("Tried deleting a non-existent record: $uid")
            }
        }
    }

    private fun processTask(newData: AssociatedTasks, localTask: LocalTask?, fileName: String?, eTag: String?) {
        if (localTask != null) {
            Logger.log.info("Updating $fileName in local task list")
            localTaskList().update(localTask, newData, fileName, eTag)
            syncResult.stats.numUpdates++
        } else {
            Logger.log.info("Adding $fileName to local task list")
            localTaskList().add(newData, fileName, eTag)
            syncResult.stats.numInserts++
        }
    }
}
