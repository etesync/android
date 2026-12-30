package com.etesync.syncadapter.syncadapter

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.Context
import android.content.SyncResult
import android.os.Build
import android.os.Bundle
import android.provider.CalendarContract
import android.provider.ContactsContract
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.etebase.client.Client
import com.etebase.client.Collection
import com.etebase.client.FetchOptions
import com.etebase.client.Item
import com.etebase.client.ItemMetadata
import com.etebase.client.User
import com.etesync.syncadapter.App
import com.etesync.syncadapter.EtebaseLocalCache
import com.etesync.syncadapter.HttpClient
import com.etesync.syncadapter.ui.setup.BaseConfigurationFinder
import com.etesync.syncadapter.ui.setup.CreateAccountFragment
import com.etesync.syncadapter.utils.defaultSharedPreferences
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import java.net.URI
import java.util.UUID
import com.etebase.client.Account as EtebaseAccount

/**
 * Base for tests that sync the app against a real Etebase server, given as the instrumentation argument
 * `etebaseServer` (for example `-Pandroid.testInstrumentationRunnerArguments.etebaseServer=http://10.0.2.2:3735`).
 * Without it, the tests are skipped.
 *
 * Every test signs up a new user. [otherDevice] is a separate Etebase session of that user, standing in for
 * another device that makes changes the app has to pick up, and checks what the app uploaded.
 */
abstract class SyncTestBase {

    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(*listOfNotNull(
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.WRITE_CALENDAR,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS,
            if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null
    ).toTypedArray())

    protected val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    protected lateinit var serverUrl: String
    protected lateinit var username: String
    protected val password = "SomePassword"

    protected lateinit var account: Account
    protected lateinit var otherDevice: OtherDevice

    @Before
    fun setUpServerAccount() {
        val url = InstrumentationRegistry.getArguments().getString("etebaseServer")
        assumeTrue("No etebaseServer instrumentation argument given, skipping sync tests", url != null)
        serverUrl = url!!

        // only error notifications are of interest
        context.defaultSharedPreferences.edit().putBoolean(App.CHANGE_NOTIFICATION, false).commit()

        username = "test_" + UUID.randomUUID().toString().replace("-", "").take(16)
        val client = Client.create(HttpClient.Builder(context).build().okHttpClient, serverUrl)
        otherDevice = OtherDevice(EtebaseAccount.signup(client, User(username, "$username@localhost"), password))

        account = login()
    }

    @After
    fun removeAccount() {
        if (::account.isInitialized && AccountManager.get(context).getAccountsByType(App.accountType).contains(account))
            wipe()
    }

    /** Logs in like the setup wizard does, and keeps the system from syncing the account on its own. */
    protected fun login(): Account {
        val client = Client.create(HttpClient.Builder(context).build().okHttpClient, serverUrl)
        val session = EtebaseAccount.login(client, username, password).save(null)
        val config = BaseConfigurationFinder.Configuration(URI(serverUrl), username, session, null, null, null)
        val account = CreateAccountFragment.createAccount(context, username, config)
        assertNotNull("Couldn't create the account", account)

        for (authority in arrayOf(CalendarContract.AUTHORITY, App.addressBooksAuthority, TASKS_AUTHORITY)) {
            ContentResolver.setIsSyncable(account, authority, 0)
            ContentResolver.cancelSync(account, authority)
        }
        return account!!
    }

    /** Removes the account like the account screen does, and waits until the providers dropped its data. */
    protected fun wipe() {
        EtebaseLocalCache.clearUserCache(context, account.name)
        AccountManager.get(context).removeAccountExplicitly(account)
        AccountAuthenticatorService.cleanupAccounts(context)
        waitForProviderCleanup()
    }

    protected open fun waitForProviderCleanup() {}

    protected fun runSync(adapter: SyncAdapterService.SyncAdapter, account: Account, authority: String) {
        waitForSystemSyncs()
        notificationManager.cancelAll()
        // the app skips refreshing the collection list within 5 seconds of the last refresh
        SyncAdapterService.collectionLastFetchMap.clear()

        val provider = context.contentResolver.acquireContentProviderClient(authority)
        assertNotNull("No provider for $authority", provider)
        val result = SyncResult()
        try {
            val extras = Bundle()
            extras.putBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, true)
            adapter.onPerformSync(account, extras, authority, provider!!, result)
        } finally {
            @Suppress("DEPRECATION")
            provider?.release()
        }

        assertFalse("Sync of $authority for $account failed: $result", result.hasError())
        assertNoErrorNotifications()
    }

    protected fun syncCalendars() =
            runSync(CalendarsSyncAdapterService.SyncAdapter(context), account, CalendarContract.AUTHORITY)

    /** Syncs the list of address books, and then the contacts of each one. */
    protected fun syncContacts() {
        runSync(AddressBooksSyncAdapterService.AddressBooksSyncAdapter(context), account, App.addressBooksAuthority)
        for (addressBookAccount in AccountManager.get(context).getAccountsByType(App.addressBookAccountType)) {
            // otherwise contact edits made by the tests start system syncs that race ours
            ContentResolver.setIsSyncable(addressBookAccount, ContactsContract.AUTHORITY, 0)
            ContentResolver.cancelSync(addressBookAccount, ContactsContract.AUTHORITY)
            runSync(ContactsSyncAdapterService.ContactsSyncAdapter(context), addressBookAccount, ContactsContract.AUTHORITY)
        }
    }

    private val notificationManager: NotificationManager
        get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    // Most sync errors only end up in a notification
    private fun assertNoErrorNotifications() {
        val errors = notificationManager.activeNotifications
                .filter { it.notification.flags and Notification.FLAG_ONGOING_EVENT == 0 }
                .map {
                    val extras = it.notification.extras
                    "${extras.getCharSequence(Notification.EXTRA_TITLE)}: ${extras.getCharSequence(Notification.EXTRA_TEXT)}"
                }
        if (errors.isNotEmpty())
            fail("Sync posted notifications: $errors")
    }

    /** Address book syncs request contact syncs from the system, which may already be running. */
    private fun waitForSystemSyncs() =
            waitUntil("running syncs to finish") {
                ContentResolver.getCurrentSyncs().none {
                    it.account.type == App.accountType || it.account.type == App.addressBookAccountType
                }
            }

    protected fun waitUntil(what: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > end)
                fail("Timed out waiting for $what")
            Thread.sleep(250)
        }
    }

    protected inline fun <T> ContentProviderClient.useClient(block: (ContentProviderClient) -> T): T =
            try {
                block(this)
            } finally {
                @Suppress("DEPRECATION")
                release()
            }

    companion object {
        const val TASKS_AUTHORITY = "org.dmfs.tasks"
    }

    /** Another device of the same user, talking to the server directly through the Etebase client. */
    class OtherDevice(val etebase: EtebaseAccount) {

        fun createCollection(type: String, name: String): Collection {
            val meta = ItemMetadata()
            meta.name = name
            meta.mtime = System.currentTimeMillis()
            val colMgr = etebase.collectionManager
            val collection = colMgr.create(type, meta, "")
            colMgr.upload(collection)
            return collection
        }

        fun updateCollection(collection: Collection, name: String, color: String?) {
            val colMgr = etebase.collectionManager
            val current = colMgr.fetch(collection.uid)
            val meta = current.meta
            meta.name = name
            meta.color = color
            meta.mtime = System.currentTimeMillis()
            current.meta = meta
            colMgr.upload(current)
        }

        fun deleteCollection(collection: Collection) {
            val colMgr = etebase.collectionManager
            val current = colMgr.fetch(collection.uid)
            current.delete()
            colMgr.upload(current)
        }

        fun collections(type: String): List<Collection> =
                etebase.collectionManager.list(type).data.filter { !it.isDeleted }

        /** The collection's current items, by their name (the UID of the event, task or contact). */
        fun items(collection: Collection): Map<String, Item> {
            val itemMgr = etebase.collectionManager.getItemManager(collection)
            val ret = HashMap<String, Item>()
            var stoken: String? = null
            do {
                val response = itemMgr.list(FetchOptions().stoken(stoken))
                for (item in response.data) {
                    val name = item.meta.name!!
                    if (item.isDeleted)
                        ret.remove(name)
                    else
                        ret[name] = item
                }
                stoken = response.stoken
            } while (!response.isDone)
            return ret
        }

        fun add(collection: Collection, uid: String, content: String) {
            val meta = ItemMetadata()
            meta.name = uid
            meta.mtime = System.currentTimeMillis()
            val itemMgr = etebase.collectionManager.getItemManager(collection)
            itemMgr.batch(arrayOf(itemMgr.create(meta, content)))
        }

        fun update(collection: Collection, uid: String, content: String) {
            val item = items(collection).getValue(uid)
            item.setContent(content)
            val meta = item.meta
            meta.mtime = System.currentTimeMillis()
            item.meta = meta
            etebase.collectionManager.getItemManager(collection).batch(arrayOf(item))
        }

        fun delete(collection: Collection, uid: String) {
            val item = items(collection).getValue(uid)
            item.delete()
            etebase.collectionManager.getItemManager(collection).batch(arrayOf(item))
        }
    }
}
