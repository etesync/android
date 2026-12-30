/*
 * Copyright © 2013 – 2015 Ricki Hirner (bitfire web engineering).
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the GNU Public License v3.0
 * which accompanies this distribution, and is available at
 * http://www.gnu.org/licenses/gpl.html
 */

package com.etesync.syncadapter.resource

import android.net.Uri
import android.os.Build
import android.provider.ContactsContract.CommonDataKinds.GroupMembership
import android.provider.ContactsContract.RawContacts
import android.text.TextUtils
import androidx.core.content.contentValuesOf
import at.bitfire.synctools.mapping.contacts.Contact
import at.bitfire.synctools.storage.BatchOperation
import at.bitfire.synctools.storage.contacts.AddressContract.RawContactColumns
import at.bitfire.synctools.storage.contacts.AndroidContact
import at.bitfire.synctools.storage.contacts.ContactsBatchOperation
import com.etesync.syncadapter.log.Logger
import java.util.UUID
import java.util.logging.Level

class LocalContact(
        val addressBook: LocalAddressBook,
        val androidContact: AndroidContact
) : LocalAddress {
    companion object {
        internal const val COLUMN_HASHCODE = RawContactColumns.HASHCODE

        internal val HASH_HACK = Build.VERSION_CODES.N <= Build.VERSION.SDK_INT && Build.VERSION.SDK_INT < Build.VERSION_CODES.O
    }

    constructor(addressBook: LocalAddressBook, contact: Contact, fileName: String?, eTag: String?)
            : this(addressBook, AndroidContact(addressBook.androidAddressBook, contact, fileName, eTag))

    override val id: Long?
        get() = androidContact.id

    override val fileName: String?
        get() = androidContact.fileName

    override var eTag: String?
        get() = androidContact.eTag
        set(value) { androidContact.eTag = value }

    override val uuid: String?
        get() = getContact().uid

    override val isLocalOnly: Boolean
        get() = TextUtils.isEmpty(eTag)

    override val content: String
        get() {
            Logger.log.log(Level.FINE, "Preparing upload of VCard $uuid")
            return ItemParsing.writeContact(getContact())
        }

    override fun getContact(): Contact = androidContact.getContact()

    fun add(): Uri = androidContact.add()

    /** Replaces the contact's data. Group memberships are kept, like before synctools, which deletes them on update. */
    fun update(data: Contact): Uri {
        val groups = androidContact.getGroupMemberships().toSet()
        val uri = androidContact.update(data)
        if (groups.isNotEmpty()) {
            val batch = ContactsBatchOperation(addressBook.client)
            for (groupId in groups)
                batch += BatchOperation.CpoBuilder.newInsert(androidContact.dataSyncURI())
                        .withValue(GroupMembership.MIMETYPE, GroupMembership.CONTENT_ITEM_TYPE)
                        .withValue(GroupMembership.RAW_CONTACT_ID, id)
                        .withValue(GroupMembership.GROUP_ROW_ID, groupId)
            batch.commit()
            androidContact.groupMemberships += groups
        }
        return uri
    }

    override fun delete(): Int {
        androidContact.delete()
        return 1
    }

    fun resetDirty() {
        androidContact.update(contentValuesOf(RawContacts.DIRTY to 0))
    }

    override fun resetDeleted() {
        androidContact.update(contentValuesOf(RawContacts.DELETED to 0))
    }

    override fun clearDirty(eTag: String?) {
        val values = contentValuesOf(RawContacts.DIRTY to 0)
        if (eTag != null)
            values.put(RawContactColumns.ETAG, eTag)

        if (HASH_HACK) {
            // workaround for Android 7 which sets DIRTY flag when only meta-data is changed
            val hashCode = dataHashCode()
            values.put(COLUMN_HASHCODE, hashCode)
            Logger.log.finer("Clearing dirty flag with eTag = $eTag, contact hash = $hashCode")
        }

        androidContact.update(values)
        this.eTag = eTag
    }

    override fun legacyPrepareForUpload(fileName: String?) {
        val uid = UUID.randomUUID().toString()
        val newFileName = fileName ?: uid
        androidContact.update(contentValuesOf(
                RawContactColumns.FILENAME to newFileName,
                RawContactColumns.UID to uid
        ))
        androidContact.fileName = newFileName
    }

    override fun prepareForUpload(fileName: String, uid: String) {
        androidContact.update(contentValuesOf(
                RawContactColumns.FILENAME to fileName,
                RawContactColumns.UID to uid
        ))
        getContact().uid = uid
        androidContact.fileName = fileName
    }

    fun updateAsDirty(contact: Contact): Uri {
        val uri = update(contact)
        androidContact.update(contentValuesOf(RawContacts.DIRTY to 1))
        return uri
    }

    fun createAsDirty(): Uri {
        val uri = add()
        androidContact.update(contentValuesOf(RawContacts.DIRTY to 1))
        return uri
    }

    /**
     * Calculates a hash code from the contact's data (VCard) and group memberships.
     * Attention: re-reads the contact from the database, discarding all changes in memory
     * @return hash code of contact data (including group memberships)
     */
    internal fun dataHashCode(): Int {
        if (!HASH_HACK)
            throw IllegalStateException("dataHashCode() should not be called on Android != 7")

        androidContact.setContact(null)
        androidContact.groupMemberships.clear()
        androidContact.cachedGroupMemberships.clear()

        // groupMemberships is filled by getContact()
        val dataHash = getContact().hashCode()
        val groupHash = androidContact.groupMemberships.hashCode()
        Logger.log.finest("Calculated data hash = $dataHash, group memberships hash = $groupHash")
        return dataHash xor groupHash
    }

    fun updateHashCode(batch: BatchOperation?) {
        if (!HASH_HACK)
            throw IllegalStateException("updateHashCode() should not be called on Android != 7")

        val hashCode = dataHashCode()
        Logger.log.fine("Storing contact hash = $hashCode")

        if (batch == null)
            androidContact.update(contentValuesOf(COLUMN_HASHCODE to hashCode))
        else
            batch += BatchOperation.CpoBuilder
                    .newUpdate(androidContact.rawContactSyncURI())
                    .withValue(COLUMN_HASHCODE, hashCode)
    }

    fun getLastHashCode(): Int {
        if (!HASH_HACK)
            throw IllegalStateException("getLastHashCode() should not be called on Android != 7")

        addressBook.client.query(androidContact.rawContactSyncURI(), arrayOf(COLUMN_HASHCODE), null, null, null)?.use { c ->
            if (c.moveToNext() && !c.isNull(0))
                return c.getInt(0)
        }
        return 0
    }

    fun addToGroup(batch: ContactsBatchOperation, groupID: Long) = androidContact.addToGroup(batch, groupID)

    fun removeGroupMemberships(batch: BatchOperation) = androidContact.removeGroupMemberships(batch)

    /**
     * Returns the IDs of all groups the contact was member of (cached memberships).
     * Cached memberships are kept in sync with memberships by the app and are used to determine
     * whether a membership has been deleted/added when a raw contact is dirty.
     */
    fun getCachedGroupMemberships(): Set<Long> = androidContact.getCachedGroupMemberships()

    /** Returns the IDs of all groups the contact is member of. */
    fun getGroupMemberships(): Set<Long> = androidContact.getGroupMemberships()

    override fun toString() = "LocalContact(id=$id, fileName=$fileName)"
}
