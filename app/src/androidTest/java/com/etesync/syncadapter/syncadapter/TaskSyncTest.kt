package com.etesync.syncadapter.syncadapter

import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.etesync.syncadapter.resource.TaskProviderClient
import at.bitfire.synctools.storage.TaskProvider
import at.bitfire.synctools.storage.TaskProvider.ProviderName
import com.etebase.client.Collection
import com.etesync.syncadapter.Constants
import com.etesync.syncadapter.resource.LocalTaskList
import net.fortuna.ical4j.model.Property
import org.dmfs.tasks.contract.TaskContract
import org.dmfs.tasks.contract.TaskContract.TaskLists
import org.dmfs.tasks.contract.TaskContract.Tasks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import android.os.ParcelFileDescriptor
import org.junit.Before
import org.junit.Test
import java.util.UUID

/** Needs OpenTasks installed; skipped otherwise. */
class TaskSyncTest : SyncTestBase() {

    private val providerName = ProviderName.OpenTasks
    private val tasksUri get() = Tasks.getContentUri(providerName.authority)

    @Before
    fun requireOpenTasks() {
        assumeTrue("OpenTasks isn't installed", LocalTaskList.tasksProviderAvailable(context, providerName))
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        for (permission in providerName.permissions)
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("pm grant ${context.packageName} $permission"))
                    .use { it.readBytes() }
    }

    private fun vtodo(uid: String, summary: String) = """
        BEGIN:VCALENDAR
        VERSION:2.0
        PRODID:-//EteSync//Sync tests//EN
        BEGIN:VTODO
        UID:$uid
        DTSTAMP:20261229T120000Z
        SUMMARY:$summary
        PRIORITY:1
        DUE;TZID=Europe/Vienna:20270110T170000
        X-ETESYNC-TEST:kept
        END:VTODO
        END:VCALENDAR
    """.trimIndent().replace("\n", "\r\n")

    private fun <T> withProvider(block: (TaskProviderClient) -> T): T =
            TaskProviderClient.acquire(context, providerName)!!.use(block)

    private fun localTaskLists(): List<LocalTaskList> = withProvider { LocalTaskList.find(account, it, null, null) }

    /** The task list's tasks by UID, failing on duplicates. */
    private fun localTasks(): Map<String, ParsedItem> = withProvider { provider ->
        val tasks = LocalTaskList.find(account, provider, null, null).single().findAll().map { ParsedItem(it.toAssociatedTasks()) }
        val byUid = tasks.associateBy { it.uid!! }
        assertEquals("Duplicate tasks: ${tasks.map { it.uid }}", tasks.size, byUid.size)
        byUid
    }

    private fun localTaskListId(): Long = localTaskLists().single().id

    private fun remoteTasks(collection: Collection): Map<String, ParsedItem> =
            otherDevice.items(collection).mapValues { (_, item) ->
                ParsedItem.tasks(item.contentString).single()
            }

    private fun syncTasks() =
            runSync(TasksSyncAdapterService.TasksSyncAdapter(context, providerName), account, providerName.authority)

    // the way a task app changes tasks: through the provider, not as a sync adapter
    private fun userInsertTask(title: String): Long {
        val values = ContentValues()
        values.put(Tasks.LIST_ID, localTaskListId())
        values.put(Tasks.TITLE, title)
        return ContentUris.parseId(context.contentResolver.insert(tasksUri, values)!!)
    }

    private fun userUpdateTitle(id: Long, title: String) {
        val values = ContentValues()
        values.put(Tasks.TITLE, title)
        assertEquals(1, context.contentResolver.update(ContentUris.withAppendedId(tasksUri, id), values, null, null))
    }

    private fun userDelete(id: Long) =
            assertEquals(1, context.contentResolver.delete(ContentUris.withAppendedId(tasksUri, id), null, null))

    override fun waitForProviderCleanup() {
        if (LocalTaskList.tasksProviderAvailable(context, providerName))
            waitUntil("OpenTasks to remove the account's task lists") { localTaskLists().isEmpty() }
    }

    @Test
    fun remoteChangesReachTheDevice() {
        val list = otherDevice.createCollection(Constants.ETEBASE_TYPE_TASKS, "Test tasks")
        val uid = UUID.randomUUID().toString()
        otherDevice.add(list, uid, vtodo(uid, "Created elsewhere"))

        syncTasks()
        val task = localTasks().getValue(uid)
        assertEquals("Created elsewhere", task.summary)
        assertEquals(1, task.priority)
        assertEquals("Europe/Vienna", task.dueZone)

        otherDevice.update(list, uid, vtodo(uid, "Changed elsewhere"))
        syncTasks()
        assertEquals("Changed elsewhere", localTasks().getValue(uid).summary)

        otherDevice.delete(list, uid)
        syncTasks()
        assertTrue(localTasks().isEmpty())
    }

    @Test
    fun localChangesReachTheServer() {
        val list = otherDevice.createCollection(Constants.ETEBASE_TYPE_TASKS, "Test tasks")
        val remoteUid = UUID.randomUUID().toString()
        otherDevice.add(list, remoteUid, vtodo(remoteUid, "Has unknown properties"))
        syncTasks()

        val id = userInsertTask("Created on the phone")
        syncTasks()
        val uploaded = remoteTasks(list).values.single { it.uid != remoteUid }
        assertEquals("Created on the phone", uploaded.summary)

        userUpdateTitle(id, "Changed on the phone")
        val remoteTaskId = withProvider { provider ->
            LocalTaskList.find(account, provider, null, null).single().findAll().single { it.uuid == remoteUid }.id!!
        }
        userUpdateTitle(remoteTaskId, "Edited on the phone")
        syncTasks()
        val remote = remoteTasks(list)
        assertEquals("Changed on the phone", remote.getValue(uploaded.uid!!).summary)
        val edited = remote.getValue(remoteUid)
        assertEquals("Edited on the phone", edited.summary)
        assertEquals("kept", edited.property("X-ETESYNC-TEST"))

        userDelete(id)
        syncTasks()
        assertEquals(setOf(remoteUid), otherDevice.items(list).keys)
    }

    @Test
    fun wipeAndLoginRestoresEverything() {
        val list = otherDevice.createCollection(Constants.ETEBASE_TYPE_TASKS, "Test tasks")
        val uid = UUID.randomUUID().toString()
        otherDevice.add(list, uid, vtodo(uid, "From elsewhere"))
        syncTasks()
        userInsertTask("From the phone")
        syncTasks()

        val before = localTasks().mapValues { it.value.summary }
        assertEquals(2, before.size)
        val etagsBefore = otherDevice.items(list).mapValues { it.value.etag }

        wipe()
        account = login()
        syncTasks()
        syncTasks()

        assertEquals(before, localTasks().mapValues { it.value.summary })
        assertEquals(etagsBefore, otherDevice.items(list).mapValues { it.value.etag })
    }

    /** Tasks stored by app versions before synctools have to keep working after an update, without uploading anything. */
    @Test
    fun dataOfOlderAppVersionsIsKept() {
        val list = otherDevice.createCollection(Constants.ETEBASE_TYPE_TASKS, "Test tasks")
        val uid = UUID.randomUUID().toString()
        otherDevice.add(list, uid, vtodo(uid, "Old task"))
        syncTasks()
        val etags = otherDevice.items(list).mapValues { it.value.etag }
        val taskList = localTaskLists().single()
        val taskId = withProvider { taskList.findAll().single().id!! }

        // Older versions kept the UID in SYNC2 and the SEQUENCE in SYNC3; task apps can have their own _UID.
        // Their task lists had no data version.
        assertEquals(1, context.contentResolver.update(ContentUris.withAppendedId(syncAdapterUri(tasksUri), taskId), ContentValues().apply {
            put(Tasks._UID, "made-up-by-the-task-app")
            put(Tasks.SYNC2, uid)
            put(Tasks.SYNC3, 7)
            putNull(Tasks.SYNC_VERSION)
        }, null, null))
        assertEquals(1, context.contentResolver.update(ContentUris.withAppendedId(syncAdapterUri(TaskLists.getContentUri(providerName.authority)), taskList.id),
                ContentValues().apply { putNull(TaskLists.SYNC8) }, null, null))

        syncTasks()

        context.contentResolver.query(ContentUris.withAppendedId(tasksUri, taskId),
                arrayOf(Tasks._UID, Tasks.SYNC_VERSION, Tasks.SYNC3, Tasks._DIRTY), null, null, null)!!.use { cursor ->
            assertTrue(cursor.moveToNext())
            assertEquals(uid, cursor.getString(0))
            assertEquals(7, cursor.getInt(1))
            assertTrue(cursor.isNull(2))
            assertEquals(0, cursor.getInt(3))
        }
        assertEquals(setOf(uid), localTasks().keys)
        assertEquals(etags, otherDevice.items(list).mapValues { it.value.etag })

        // a later local edit uploads the same task, with the next SEQUENCE
        userUpdateTitle(taskId, "Old task, edited")
        syncTasks()
        val remote = remoteTasks(list)
        assertEquals(setOf(uid), remote.keys)
        assertEquals("Old task, edited", remote.getValue(uid).summary)
        assertEquals("8", remote.getValue(uid).property(Property.SEQUENCE))
        assertEquals("kept", remote.getValue(uid).property("X-ETESYNC-TEST"))

        // and the data version keeps it from being done twice
        syncTasks()
        assertEquals(setOf(uid), localTasks().keys)
    }

    /** Exceptions of recurring tasks are synced as tasks of their own, as before synctools. */
    @Test
    fun exceptionsOfRecurringTasksStaySeparateItems() {
        val list = otherDevice.createCollection(Constants.ETEBASE_TYPE_TASKS, "Test tasks")
        syncTasks()
        val mainId = ContentUris.parseId(context.contentResolver.insert(tasksUri, ContentValues().apply {
            put(Tasks.LIST_ID, localTaskListId())
            put(Tasks.TITLE, "Weekly")
            put(Tasks.DTSTART, 1_799_143_200_000L)
            put(Tasks.TZ, "Europe/Vienna")
            put(Tasks.RRULE, "FREQ=WEEKLY;COUNT=5")
        })!!)
        val exceptionId = ContentUris.parseId(context.contentResolver.insert(tasksUri, ContentValues().apply {
            put(Tasks.LIST_ID, localTaskListId())
            put(Tasks.TITLE, "Second week, moved")
            put(Tasks.ORIGINAL_INSTANCE_ID, mainId)
            put(Tasks.ORIGINAL_INSTANCE_TIME, 1_799_748_000_000L)
            put(Tasks.DTSTART, 1_799_755_200_000L)
            put(Tasks.TZ, "Europe/Vienna")
        })!!)
        syncTasks()

        val remote = remoteTasks(list)
        assertEquals(setOf("Weekly", "Second week, moved"), remote.values.map { it.summary }.toSet())
        val mainUid = remote.values.single { it.summary == "Weekly" }.uid!!
        val exceptionUid = remote.values.single { it.summary != "Weekly" }.uid!!
        assertTrue(mainUid != exceptionUid)

        // changes from elsewhere reach each of them, without duplicates or losing the other one
        otherDevice.update(list, mainUid, vtodo(mainUid, "Weekly, changed elsewhere"))
        otherDevice.update(list, exceptionUid, vtodo(exceptionUid, "Moved, changed elsewhere"))
        syncTasks()
        assertEquals(mapOf(mainUid to "Weekly, changed elsewhere", exceptionUid to "Moved, changed elsewhere"),
                localTasks().mapValues { it.value.summary })
        context.contentResolver.query(ContentUris.withAppendedId(tasksUri, exceptionId), arrayOf(Tasks._ID), null, null, null)!!
                .use { assertTrue("Exception row was deleted", it.moveToNext()) }
    }

    private fun syncAdapterUri(uri: Uri) = uri.buildUpon()
            .appendQueryParameter(TaskContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(TaskContract.ACCOUNT_NAME, account.name)
            .appendQueryParameter(TaskContract.ACCOUNT_TYPE, account.type)
            .build()

    @Test
    fun richTaskSurvivesALocalEdit() {
        val list = otherDevice.createCollection(Constants.ETEBASE_TYPE_TASKS, "Test tasks")
        val uid = UUID.randomUUID().toString()
        val original = """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//EteSync//Sync tests//EN
            BEGIN:VTODO
            UID:$uid
            DTSTAMP:20261229T120000Z
            SUMMARY:Pack for the trip
            DESCRIPTION:Passport and chargers
            LOCATION:Home
            URL:https://example.com/trip
            PRIORITY:3
            CLASS:CONFIDENTIAL
            STATUS:IN-PROCESS
            PERCENT-COMPLETE:40
            DTSTART;TZID=Europe/Vienna:20270108T090000
            DUE;TZID=Europe/Vienna:20270110T170000
            CATEGORIES:Travel
            X-ETESYNC-TEST:kept
            BEGIN:VALARM
            ACTION:DISPLAY
            TRIGGER:-PT1H
            DESCRIPTION:Pack for the trip
            END:VALARM
            END:VTODO
            END:VCALENDAR
        """.trimIndent().replace("\n", "\r\n")
        otherDevice.add(list, uid, original)
        syncTasks()

        val id = withProvider { provider ->
            LocalTaskList.find(account, provider, null, null).single().findAll().single { it.uuid == uid }.id!!
        }
        userUpdateTitle(id, "Pack for the trip, soon")
        syncTasks()

        val expected = ParsedItem.tasks(original).single()
        val uploaded = remoteTasks(list).getValue(uid)
        assertEquals("Pack for the trip, soon", uploaded.summary)
        val ignored = setOf(Property.SUMMARY, Property.DTSTAMP, Property.LAST_MODIFIED, Property.SEQUENCE)
        val uploadedLines = uploaded.propertyLines(ignored)
        val lost = expected.propertyLines(ignored) - uploadedLines.toSet()
        assertTrue("Lost in the upload: $lost\nUploaded: $uploadedLines", lost.isEmpty())
        assertEquals(expected.alarmTriggers, uploaded.alarmTriggers)
    }

    @Test
    fun taskListChangesElsewhereReachTheDevice() {
        val list = otherDevice.createCollection(Constants.ETEBASE_TYPE_TASKS, "Test tasks")
        val uid = UUID.randomUUID().toString()
        otherDevice.add(list, uid, vtodo(uid, "In a list that changes"))
        syncTasks()

        otherDevice.updateCollection(list, "Renamed tasks", "#00FF00")
        syncTasks()
        val renamed = localTaskLists().single()
        assertEquals("Renamed tasks", renamed.name)
        assertEquals(0xFF00FF00.toInt(), taskListColor(renamed.id))
        assertEquals(setOf(uid), localTasks().keys)

        otherDevice.deleteCollection(list)
        syncTasks()
        assertTrue(localTaskLists().isEmpty())
    }

    private fun taskListColor(id: Long): Int =
            context.contentResolver.query(ContentUris.withAppendedId(TaskLists.getContentUri(providerName.authority), id),
                    arrayOf(TaskLists.LIST_COLOR), null, null, null)!!.use { cursor ->
                assertTrue(cursor.moveToNext())
                cursor.getInt(0)
            }
}
