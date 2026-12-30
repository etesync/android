/*
 * Copyright © 2013 – 2015 Ricki Hirner (bitfire web engineering).
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the GNU Public License v3.0
 * which accompanies this distribution, and is available at
 * http://www.gnu.org/licenses/gpl.html
 */
package com.etesync.syncadapter.resource

import android.accounts.Account
import android.accounts.AccountManager
import android.annotation.TargetApi
import android.content.ContentProviderClient
import android.content.ContentUris
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcel
import android.os.RemoteException
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.GroupMembership
import android.provider.ContactsContract.Groups
import android.provider.ContactsContract.RawContacts
import androidx.core.content.contentValuesOf
import at.bitfire.synctools.mapping.contacts.PendingMemberships
import at.bitfire.synctools.storage.BatchOperation
import at.bitfire.synctools.storage.LocalStorageClient
import at.bitfire.synctools.storage.contacts.AddressContract
import at.bitfire.synctools.storage.contacts.AddressContract.CachedGroupMembership
import at.bitfire.synctools.storage.contacts.AddressContract.GroupColumns
import at.bitfire.synctools.storage.contacts.AddressContract.RawContactColumns
import at.bitfire.synctools.storage.contacts.AddressContract.UnknownProperty
import at.bitfire.synctools.storage.contacts.AndroidAddressBook
import at.bitfire.synctools.storage.contacts.AndroidContact
import at.bitfire.synctools.storage.contacts.AndroidGroup
import at.bitfire.synctools.storage.contacts.ContactsBatchOperation
import at.bitfire.synctools.vcard.GroupMethod
import com.etebase.client.CollectionAccessLevel
import com.etesync.syncadapter.App
import com.etesync.syncadapter.CachedCollection
import com.etesync.syncadapter.log.Logger
import com.etesync.syncadapter.model.CollectionInfo
import com.etesync.syncadapter.model.JournalEntity
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.util.logging.Level

class LocalAddressBook(
        private val context: Context,
        account: Account,
        val provider: ContentProviderClient?
): LocalCollection<LocalAddress> {

    var account: Account = account
        set(value) {
            field = value
            _androidAddressBook?.addressBookAccount = value
        }

    private var _androidAddressBook: AndroidAddressBook? = null

    /** The synctools address book; requires a content provider client */
    val androidAddressBook: AndroidAddressBook
        get() = _androidAddressBook ?: AndroidAddressBook(context, account, LocalStorageClient(requireNotNull(provider)), GroupMethod.GROUP_VCARDS)
                .also { _androidAddressBook = it }

    val client: LocalStorageClient
        get() = androidAddressBook.client

    private fun Uri.asSyncAdapter(): Uri = with(AddressContract) { asSyncAdapter(account) }

    companion object {
        val USER_DATA_MAIN_ACCOUNT_TYPE = "real_account_type"
        val USER_DATA_MAIN_ACCOUNT_NAME = "real_account_name"
        val USER_DATA_URL = "url"
        const val USER_DATA_READ_ONLY = "read_only"

        /** MIME type of the data rows in which app versions before synctools kept unknown vCard properties */
        internal const val LEGACY_UNKNOWN_PROPERTIES_MIME_TYPE = "x.syncadapter/unknown-properties"

        fun create(context: Context, provider: ContentProviderClient, mainAccount: Account, journalEntity: JournalEntity): LocalAddressBook {
            val info = journalEntity.info
            val accountManager = AccountManager.get(context)

            val account = Account(accountName(mainAccount, info), App.addressBookAccountType)
            val userData = initialUserData(mainAccount, info.uid!!)
            Logger.log.log(Level.INFO, "Creating local address book $account", userData)
            if (!accountManager.addAccountExplicitly(account, null, userData))
                throw IllegalStateException("Couldn't create address book account")

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                // Android < 7 seems to lose the initial user data sometimes, so set it a second time
                // https://forums.bitfire.at/post/11644
                userData.keySet().forEach { key ->
                    accountManager.setUserData(account, key, userData.getString(key))
                }
            }


            val addressBook = LocalAddressBook(context, account, provider)
            ContentResolver.setSyncAutomatically(account, ContactsContract.AUTHORITY, true)

            val values = ContentValues(2)
            values.put(ContactsContract.Settings.SHOULD_SYNC, 1)
            values.put(ContactsContract.Settings.UNGROUPED_VISIBLE, 1)
            addressBook.settings = values

            return addressBook
        }

        fun create(context: Context, provider: ContentProviderClient, mainAccount: Account, cachedCollection: CachedCollection): LocalAddressBook {
            val col = cachedCollection.col
            val accountManager = AccountManager.get(context)

            val account = Account(accountName(mainAccount, cachedCollection), App.addressBookAccountType)
            val userData = initialUserData(mainAccount, col.uid)
            Logger.log.log(Level.INFO, "Creating local address book $account", userData)
            if (!accountManager.addAccountExplicitly(account, null, userData))
                throw IllegalStateException("Couldn't create address book account")

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                // Android < 7 seems to lose the initial user data sometimes, so set it a second time
                // https://forums.bitfire.at/post/11644
                userData.keySet().forEach { key ->
                    accountManager.setUserData(account, key, userData.getString(key))
                }
            }


            val addressBook = LocalAddressBook(context, account, provider)
            ContentResolver.setIsSyncable(account, ContactsContract.AUTHORITY, 1)
            ContentResolver.setSyncAutomatically(account, ContactsContract.AUTHORITY, true)

            val values = ContentValues(2)
            values.put(ContactsContract.Settings.SHOULD_SYNC, 1)
            values.put(ContactsContract.Settings.UNGROUPED_VISIBLE, 1)
            addressBook.settings = values
            addressBook.readOnly = col.accessLevel == CollectionAccessLevel.ReadOnly

            return addressBook
        }

        fun find(context: Context, provider: ContentProviderClient?, mainAccount: Account?) = AccountManager.get(context)
                .getAccountsByType(App.addressBookAccountType)
                .map { LocalAddressBook(context, it, provider) }
                .filter { mainAccount == null || it.mainAccount == mainAccount }
                .onEach { if (provider != null) it.tryMigrateLegacyData() }
                .toList()


        fun findByUid(context: Context, provider: ContentProviderClient, mainAccount: Account?, uid: String): LocalAddressBook? {
            val accountManager = AccountManager.get(context)

            for (account in accountManager.getAccountsByType(App.addressBookAccountType)) {
                val addressBook = LocalAddressBook(context, account, provider)
                if (addressBook.url == uid && (mainAccount == null || addressBook.mainAccount == mainAccount))
                    return addressBook.apply { tryMigrateLegacyData() }
            }

            return null
        }

        // HELPERS

        fun accountName(mainAccount: Account, info: CollectionInfo): String {
            val displayName = info.displayName ?: info.uid!!
            val sb = StringBuilder(displayName)
            sb.append(" (")
                    .append(mainAccount.name)
                    .append(" ")
                    .append(info.uid!!.substring(0, 4))
                    .append(")")
            return sb.toString()
        }

        fun accountName(mainAccount: Account, cachedCollection: CachedCollection): String {
            val col = cachedCollection.col
            val meta = cachedCollection.meta
            val displayName = meta.name
            return "${displayName} (${mainAccount.name} ${col.uid.substring(0, 2)})"
        }

        fun initialUserData(mainAccount: Account, url: String): Bundle {
            val bundle = Bundle(3)
            bundle.putString(USER_DATA_MAIN_ACCOUNT_NAME, mainAccount.name)
            bundle.putString(USER_DATA_MAIN_ACCOUNT_TYPE, mainAccount.type)
            bundle.putString(USER_DATA_URL, url)
            return bundle
        }
    }

    /**
     * Whether contact groups (LocalGroup resources) are included in query results for
     * [.getDeleted], [.getDirty] and
     * [.getWithoutFileName].
     */
    var includeGroups = true

    private var _mainAccount: Account? = null
    var mainAccount: Account
        get() {
            _mainAccount?.let { return it }

            AccountManager.get(context).let { accountManager ->
                val name = accountManager.getUserData(account, USER_DATA_MAIN_ACCOUNT_NAME)
                val type = accountManager.getUserData(account, USER_DATA_MAIN_ACCOUNT_TYPE)
                if (name != null && type != null)
                    return Account(name, type)
                else
                    throw IllegalStateException("No main account assigned to address book account")
            }
        }
        set(newMainAccount) {
            AccountManager.get(context).let { accountManager ->
                accountManager.setUserData(account, USER_DATA_MAIN_ACCOUNT_NAME, newMainAccount.name)
                accountManager.setUserData(account, USER_DATA_MAIN_ACCOUNT_TYPE, newMainAccount.type)
            }

            _mainAccount = newMainAccount
        }

    override var url: String
        get() = AccountManager.get(context).getUserData(account, USER_DATA_URL)
                ?: throw IllegalStateException("Address book has no URL")
        set(url) = AccountManager.get(context).setUserData(account, USER_DATA_URL, url)

    /**
     * Only recorded for the account, as before synctools: synctools would also mark every contact read-only, so that
     * contacts apps don't allow editing them. Local changes to read-only address books are discarded when syncing.
     */
    var readOnly: Boolean
        get() = AccountManager.get(context).getUserData(account, USER_DATA_READ_ONLY) != null
        set(readOnly) = AccountManager.get(context).setUserData(account, USER_DATA_READ_ONLY, if (readOnly) "1" else null)

    var settings: ContentValues
        get() = androidAddressBook.settings
        set(values) { androidAddressBook.settings = values }

    fun update(journalEntity: JournalEntity) {
        val info = journalEntity.info
        val newAccountName = accountName(mainAccount, info)

        @TargetApi(Build.VERSION_CODES.LOLLIPOP)
        if (account.name != newAccountName && Build.VERSION.SDK_INT >= 21) {
            val accountManager = AccountManager.get(context)
            val future = accountManager.renameAccount(account, newAccountName, {
                try {
                    // update raw contacts to new account name
                    if (provider != null) {
                        val values = ContentValues(1)
                        values.put(RawContacts.ACCOUNT_NAME, newAccountName)
                        provider.update(RawContacts.CONTENT_URI.asSyncAdapter(), values, RawContacts.ACCOUNT_NAME + "=? AND " + RawContacts.ACCOUNT_TYPE + "=?",
                                arrayOf(account.name, account.type))
                    }
                } catch (e: RemoteException) {
                    Logger.log.log(Level.WARNING, "Couldn't re-assign contacts to new account name", e)
                }
            }, null)
            account = future.result
        }

        Logger.log.info("Address book write permission? = ${!journalEntity.isReadOnly}")
        readOnly = journalEntity.isReadOnly

        // make sure it will still be synchronized when contacts are updated
        ContentResolver.setSyncAutomatically(account, ContactsContract.AUTHORITY, true)
    }


    /**
     * Updates the address book from [cachedCollection].
     * @return whether the address book account had to be renamed
     */
    fun update(cachedCollection: CachedCollection): Boolean {
        val col = cachedCollection.col
        val newAccountName = accountName(mainAccount, cachedCollection)
        var renamed = false

        @TargetApi(Build.VERSION_CODES.LOLLIPOP)
        if (account.name != newAccountName && Build.VERSION.SDK_INT >= 21) {
            val accountManager = AccountManager.get(context)
            val future = accountManager.renameAccount(account, newAccountName, {
                try {
                    // update raw contacts to new account name
                    if (provider != null) {
                        val values = ContentValues(1)
                        values.put(RawContacts.ACCOUNT_NAME, newAccountName)
                        provider.update(RawContacts.CONTENT_URI.asSyncAdapter(), values, RawContacts.ACCOUNT_NAME + "=? AND " + RawContacts.ACCOUNT_TYPE + "=?",
                                arrayOf(account.name, account.type))
                    }
                } catch (e: RemoteException) {
                    Logger.log.log(Level.WARNING, "Couldn't re-assign contacts to new account name", e)
                }
            }, null)
            account = future.result
            renamed = true
        }

        readOnly = col.accessLevel == CollectionAccessLevel.ReadOnly
        Logger.log.info("Address book write permission? = ${!readOnly}")

        // make sure it will still be synchronized when contacts are updated
        ContentResolver.setSyncAutomatically(account, ContactsContract.AUTHORITY, true)

        return renamed
    }

    fun delete() {
        val accountManager = AccountManager.get(context)

        @Suppress("DEPRECATION")
        @TargetApi(Build.VERSION_CODES.LOLLIPOP_MR1)
        if (Build.VERSION.SDK_INT >= 22)
            accountManager.removeAccountExplicitly(account)
        else
            accountManager.removeAccount(account, null, null)
    }

    fun queryContacts(where: String?, whereArgs: Array<String>?): List<LocalContact> =
            runBlocking { androidAddressBook.queryRawContactRows(where, whereArgs).toList() }
                    .map { LocalContact(this, AndroidContact(androidAddressBook, it)) }

    fun queryGroups(where: String?, whereArgs: Array<String>?): List<LocalGroup> =
            runBlocking { androidAddressBook.queryGroupRows(null, where, whereArgs).toList() }
                    .map { LocalGroup(this, AndroidGroup(androidAddressBook, it)) }

    private fun <T: LocalAddress> List<T>.limitedById(limit: Int?) =
            sortedBy { it.id }.let { if (limit != null) it.take(limit) else it }

    fun findContactById(id: Long): LocalContact? =
            queryContacts("${RawContacts._ID}=?", arrayOf(id.toString())).firstOrNull()

    fun findGroupById(id: Long): LocalGroup? =
            queryGroups("${Groups._ID}=?", arrayOf(id.toString())).firstOrNull()

    fun findContactByUid(uid: String): LocalContact? =
            queryContacts("${RawContactColumns.UID}=?", arrayOf(uid)).firstOrNull()

    override fun findAll(): List<LocalAddress> =
            if (includeGroups)
                findAllContacts() + findAllGroups()
            else
                findAllContacts()

    fun findAllContacts() = queryContacts("${RawContacts.DELETED}==0", null)
    fun findAllGroups() = queryGroups("${Groups.DELETED}==0", null)

    /**
     * Returns an array of local contacts/groups which have been deleted locally. (DELETED != 0).
     */
    override fun findDeleted() =
            if (includeGroups)
                findDeletedContacts() + findDeletedGroups()
            else
                findDeletedContacts()

    fun findDeletedContacts() = queryContacts("${RawContacts.DELETED}!=0", null)
    fun findDeletedGroups() = queryGroups("${Groups.DELETED}!=0", null)

    /**
     * Returns an array of local contacts/groups which have been changed locally (DIRTY != 0).
     */
    override fun findDirty(limit: Int?) =
            if (includeGroups)
                findDirtyContacts(limit) + findDirtyGroups(limit) // FIXME: Doesn't rspect limit correctly, but not a big deal for now
            else
                findDirtyContacts(limit)

    fun findDirtyContacts(limit: Int? = null) = queryContacts("${RawContacts.DIRTY}!=0 AND ${RawContacts.DELETED}==0", null).limitedById(limit)
    fun findDirtyGroups(limit: Int? = null) = queryGroups("${Groups.DIRTY}!=0 AND ${Groups.DELETED}==0", null).limitedById(limit)

    /**
     * Returns an array of local contacts which don't have a file name yet.
     */
    override fun findWithoutFileName() =
            if (includeGroups)
                findWithoutFileNameContacts() + findWithoutFileNameGroups()
            else
                findWithoutFileNameContacts()

    fun findWithoutFileNameContacts() = queryContacts("${RawContactColumns.FILENAME} IS NULL", null)
    fun findWithoutFileNameGroups() = queryGroups("${GroupColumns.FILENAME} IS NULL", null)

    /**
     * Queries all contacts with DIRTY flag and checks whether their data checksum has changed, i.e.
     * if they're "really dirty" (= data has changed, not only metadata, which is not hashed).
     * The DIRTY flag is removed from contacts which are not "really dirty", i.e. from contacts
     * whose contact data checksum has not changed.
     * @return number of "really dirty" contacts
     */
    fun verifyDirty(): Int {
        if (!LocalContact.HASH_HACK)
            throw IllegalStateException("verifyDirty() should not be called on Android != 7")

        var reallyDirty = 0
        for (contact in findDirtyContacts()) {
            val lastHash = contact.getLastHashCode()
            val currentHash = contact.dataHashCode()
            if (lastHash == currentHash) {
                // hash is code still the same, contact is not "really dirty" (only metadata been have changed)
                Logger.log.log(Level.FINE, "Contact data hash has not changed, resetting dirty flag", contact)
                contact.resetDirty()
            } else {
                Logger.log.log(Level.FINE, "Contact data has changed from hash $lastHash to $currentHash", contact)
                reallyDirty++
            }
        }

        if (includeGroups)
            reallyDirty += findDirtyGroups().size

        return reallyDirty
    }

    override fun findByUid(uid: String): LocalAddress? =
            findContactByUid(uid)
                    ?: queryGroups("${GroupColumns.UID}=?", arrayOf(uid)).firstOrNull()

    override fun findByFilename(filename: String): LocalAddress? =
            queryContacts("${RawContactColumns.FILENAME}=?", arrayOf(filename)).firstOrNull()
                    ?: queryGroups("${GroupColumns.FILENAME}=?", arrayOf(filename)).firstOrNull()

    override fun count(): Long =
            androidAddressBook.countRawContacts(null, null).toLong()

    fun deleteAll() {
        client.delete(RawContacts.CONTENT_URI.asSyncAdapter(), null, null)
        client.delete(Groups.CONTENT_URI.asSyncAdapter(), null, null)
    }


    /* special group operations */
    fun getByGroupMembership(groupID: Long): List<LocalContact> {
        val ids = HashSet<Long>()
        client.query(ContactsContract.Data.CONTENT_URI.asSyncAdapter(),
                arrayOf(RawContacts.Data.RAW_CONTACT_ID),
                "(${GroupMembership.MIMETYPE}=? AND ${GroupMembership.GROUP_ROW_ID}=?) OR (${CachedGroupMembership.MIMETYPE}=? AND ${CachedGroupMembership.GROUP_ID}=?)",
                arrayOf(GroupMembership.CONTENT_ITEM_TYPE, groupID.toString(), CachedGroupMembership.CONTENT_ITEM_TYPE, groupID.toString()),
                null)?.use { cursor ->
            while (cursor.moveToNext())
                ids += cursor.getLong(0)
        }

        return ids.mapNotNull { findContactById(it) }
    }

    /**
     * Finds the first group with the given title. If there is no group with this
     * title, a new group is created.
     * @param title title of the group to look for
     * @return id of the group with given title
     */
    fun findOrCreateGroup(title: String): Long = androidAddressBook.findOrCreateGroup(title)

    fun removeEmptyGroups() {
        // find groups without members
        /** should be done using {@link Groups.SUMMARY_COUNT}, but it's not implemented in Android yet */
        queryGroups(null, null).filter { it.getMembers().isEmpty() }.forEach { group ->
            Logger.log.log(Level.FINE, "Deleting group", group)
            group.delete()
        }
    }


    /**
     * Converts data stored by app versions before synctools into what synctools expects, without marking anything dirty:
     * unknown vCard properties had the MIME type [LEGACY_UNKNOWN_PROPERTIES_MIME_TYPE], and pending group members
     * (only left over by an interrupted sync) were a [Parcel] with a list of UIDs. Old data is recognized by its form,
     * so this is a no-op once it's done.
     */
    fun migrateLegacyData() {
        val dataUri = ContactsContract.Data.CONTENT_URI.asSyncAdapter()
        val batch = ContactsBatchOperation(client)

        client.query(dataUri,
                arrayOf(ContactsContract.Data._ID, ContactsContract.Data.RAW_CONTACT_ID, UnknownProperty.UNKNOWN_PROPERTIES),
                "${ContactsContract.Data.MIMETYPE}=? AND ${RawContacts.ACCOUNT_TYPE}=? AND ${RawContacts.ACCOUNT_NAME}=?",
                arrayOf(LEGACY_UNKNOWN_PROPERTIES_MIME_TYPE, account.type, account.name), null)?.use { cursor ->
            while (cursor.moveToNext()) {
                batch += BatchOperation.CpoBuilder.newInsert(dataUri)
                        .withValue(ContactsContract.Data.RAW_CONTACT_ID, cursor.getLong(1))
                        .withValue(UnknownProperty.MIMETYPE, UnknownProperty.CONTENT_ITEM_TYPE)
                        .withValue(UnknownProperty.UNKNOWN_PROPERTIES, cursor.getString(2))
                batch += BatchOperation.CpoBuilder.newDelete(ContentUris.withAppendedId(dataUri, cursor.getLong(0)))
            }
        }

        client.query(androidAddressBook.groupsSyncUri(), arrayOf(Groups._ID, GroupColumns.PENDING_MEMBERS),
                "${GroupColumns.PENDING_MEMBERS} IS NOT NULL", null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getType(1) != Cursor.FIELD_TYPE_BLOB)
                    continue
                val members = mutableListOf<String>()
                val raw = cursor.getBlob(1)
                val parcel = Parcel.obtain()
                try {
                    parcel.unmarshall(raw, 0, raw.size)
                    parcel.setDataPosition(0)
                    parcel.readStringList(members)
                } finally {
                    parcel.recycle()
                }
                batch += BatchOperation.CpoBuilder.newUpdate(ContentUris.withAppendedId(androidAddressBook.groupsSyncUri(), cursor.getLong(0)))
                        .withValue(GroupColumns.PENDING_MEMBERS, PendingMemberships(members.toSet()).toString())
            }
        }

        if (batch.nextBackrefIdx() > 0) {
            Logger.log.info("Migrating ${batch.nextBackrefIdx()} rows of address book ${account.name} to the current data format")
            batch.commit()
        }
    }

    private fun tryMigrateLegacyData() {
        try {
            migrateLegacyData()
        } catch (e: Exception) {
            Logger.log.log(Level.WARNING, "Couldn't migrate address book ${account.name}, will retry", e)
        }
    }

    /** Fix all of the etags of all of the non-dirty contacts to be non-null.
     * Currently set to all ones.  */
    fun fixEtags() {
        val newEtag = "1111111111111111111111111111111111111111111111111111111111111111"
        val where = RawContacts.DIRTY + "=0 AND " + RawContactColumns.ETAG + " IS NULL"
        val fixed = client.update(RawContacts.CONTENT_URI.asSyncAdapter(), contentValuesOf(RawContactColumns.ETAG to newEtag), where, null)
        Logger.log.info("Fixed entries: $fixed")
    }
}
