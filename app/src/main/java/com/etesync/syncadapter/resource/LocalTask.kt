/*
 * Copyright © 2013 – 2015 Ricki Hirner (bitfire web engineering).
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the GNU Public License v3.0
 * which accompanies this distribution, and is available at
 * http://www.gnu.org/licenses/gpl.html
 */

package com.etesync.syncadapter.resource

import android.content.ContentValues
import android.content.Entity
import android.text.TextUtils
import androidx.core.content.contentValuesOf
import at.bitfire.synctools.icalendar.AssociatedTasks
import at.bitfire.synctools.icalendar.ICalendarGenerator
import at.bitfire.synctools.icalendar.ical4jVersion
import at.bitfire.synctools.mapping.tasks.DmfsTaskHandler
import at.bitfire.synctools.mapping.tasks.SequenceUpdater
import at.bitfire.synctools.storage.tasks.DmfsTasksContract
import at.bitfire.synctools.storage.tasks.TaskAndExceptions
import com.etesync.syncadapter.Constants
import com.etesync.syncadapter.log.Logger
import net.fortuna.ical4j.model.property.ProdId
import org.dmfs.tasks.contract.TaskContract.Tasks
import java.io.StringWriter
import java.util.UUID
import java.util.logging.Level

class LocalTask(
    val taskList: LocalTaskList,
    val androidTask: TaskAndExceptions
) : LocalResource<AssociatedTasks> {

    companion object {
        const val COLUMN_ETAG = DmfsTasksContract.COLUMN_ETAG
        const val COLUMN_UID = Tasks._UID
        const val COLUMN_SEQUENCE = Tasks.SYNC_VERSION

        val prodId = Constants.PRODID_BASE + " ical4j/" + ical4jVersion
    }

    private val mainValues: ContentValues
        get() = androidTask.main.entityValues

    val id: Long
        get() = mainValues.getAsLong(Tasks._ID)

    override val fileName: String?
        get() = mainValues.getAsString(Tasks._SYNC_ID)

    val eTag: String?
        get() = mainValues.getAsString(COLUMN_ETAG)

    /**
     * OpenTasks gives an exception of a recurring task the UID of its main task. ical4android didn't use it for an
     * exception that was never uploaded, which then got a UID of its own, so that it's a separate item on the server.
     */
    override val uuid: String?
        get() = if (mainValues.getAsLong(Tasks.ORIGINAL_INSTANCE_ID) != null && fileName == null)
            null
        else
            mainValues.getAsString(COLUMN_UID)

    val title: String?
        get() = mainValues.getAsString(Tasks.TITLE)

    override val isLocalOnly: Boolean
        get() = TextUtils.isEmpty(eTag)

    /** SEQUENCE to store after a successful upload, as determined by [increaseSequence] */
    private var updatedSequence: Int? = null

    /** Increases the SEQUENCE for upload; the new value is stored by [clearDirty]. */
    fun increaseSequence() {
        updatedSequence = SequenceUpdater().increaseSequence(androidTask.main)
    }

    /** The task as iCalendar components; stores a generated UID so that later uploads use the same one. */
    fun toAssociatedTasks(): AssociatedTasks {
        val result = DmfsTaskHandler(ProdId(prodId), taskList.providerName).mapToVToDos(androidTask)
        if (result.generatedUid)
            updateMainRow(contentValuesOf(COLUMN_UID to result.uid))
        return result.associatedTasks
    }

    override val content: String
        get() {
            Logger.log.log(Level.FINE, "Preparing upload of task $fileName")
            val writer = StringWriter()
            ICalendarGenerator().write(toAssociatedTasks(), writer)
            return writer.toString()
        }

    fun update(data: Entity) {
        taskList.dmfsTaskList.updateTask(id, data)
    }

    override fun delete(): Int {
        taskList.dmfsTaskList.deleteTask(id)
        return 1
    }

    override fun legacyPrepareForUpload(fileName: String?) {
        val uid = uuid ?: UUID.randomUUID().toString()
        updateMainRow(contentValuesOf(
                Tasks._SYNC_ID to (fileName ?: uid),
                COLUMN_UID to uid
        ))
    }

    override fun prepareForUpload(fileName: String, uid: String) {
        updateMainRow(contentValuesOf(
                Tasks._SYNC_ID to fileName,
                COLUMN_UID to uid
        ))
    }

    override fun resetDeleted() {
        updateMainRow(contentValuesOf(Tasks._DELETED to 0))
    }

    override fun clearDirty(eTag: String?) {
        val values = contentValuesOf(Tasks._DIRTY to 0)
        if (eTag != null)
            values.put(COLUMN_ETAG, eTag)
        updatedSequence?.let { values.put(COLUMN_SEQUENCE, it) }
        updateMainRow(values)
    }

    /** Updates the main task row in the provider and in memory, so that later mapping sees the new values. */
    private fun updateMainRow(values: ContentValues) {
        taskList.dmfsTaskList.updateTaskRow(id, values)
        mainValues.putAll(values)
    }

    override fun toString() = "LocalTask(id=$id, fileName=$fileName, uid=$uuid)"
}
