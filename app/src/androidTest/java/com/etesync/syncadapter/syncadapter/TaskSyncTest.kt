package com.etesync.syncadapter.syncadapter

import android.content.ContentUris
import android.content.ContentValues
import androidx.test.platform.app.InstrumentationRegistry
import at.bitfire.ical4android.Task
import at.bitfire.ical4android.TaskProvider
import at.bitfire.ical4android.TaskProvider.ProviderName
import com.etebase.client.Collection
import com.etesync.syncadapter.Constants
import com.etesync.syncadapter.resource.LocalTaskList
import org.dmfs.tasks.contract.TaskContract.Tasks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.StringReader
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
            automation.executeShellCommand("pm grant ${context.packageName} $permission").close()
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

    private fun <T> withProvider(block: (TaskProvider) -> T): T =
            TaskProvider.acquire(context, providerName)!!.use(block)

    private fun localTaskLists(): List<LocalTaskList> = withProvider { LocalTaskList.find(account, it, null, null) }

    /** The task list's tasks by UID, failing on duplicates. */
    private fun localTasks(): Map<String, Task> = withProvider { provider ->
        val tasks = LocalTaskList.find(account, provider, null, null).single().findAll().map { requireNotNull(it.task) }
        val byUid = tasks.associateBy { it.uid!! }
        assertEquals("Duplicate tasks: ${tasks.map { it.uid }}", tasks.size, byUid.size)
        byUid
    }

    private fun localTaskListId(): Long = localTaskLists().single().id

    private fun remoteTasks(collection: Collection): Map<String, Task> =
            otherDevice.items(collection).mapValues { (_, item) ->
                Task.tasksFromReader(StringReader(item.contentString)).single()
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
        assertEquals("Europe/Vienna", task.due?.timeZone?.id)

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
            LocalTaskList.find(account, provider, null, null).single().findAll().single { it.task?.uid == remoteUid }.id!!
        }
        userUpdateTitle(remoteTaskId, "Edited on the phone")
        syncTasks()
        val remote = remoteTasks(list)
        assertEquals("Changed on the phone", remote.getValue(uploaded.uid!!).summary)
        val edited = remote.getValue(remoteUid)
        assertEquals("Edited on the phone", edited.summary)
        assertTrue(edited.unknownProperties.any { it.name == "X-ETESYNC-TEST" && it.value == "kept" })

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
}
