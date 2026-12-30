/*
 * Copyright © 2013 – 2015 Ricki Hirner (bitfire web engineering).
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the GNU Public License v3.0
 * which accompanies this distribution, and is available at
 * http://www.gnu.org/licenses/gpl.html
 */

package com.etesync.syncadapter.resource

import android.content.ContentUris
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.Groups
import android.text.TextUtils
import androidx.core.content.contentValuesOf
import at.bitfire.synctools.mapping.contacts.Contact
import at.bitfire.synctools.storage.BatchOperation
import at.bitfire.synctools.storage.contacts.AddressContract.CachedGroupMembership
import at.bitfire.synctools.storage.contacts.AddressContract.GroupColumns
import at.bitfire.synctools.storage.contacts.AddressContract.asSyncAdapter
import at.bitfire.synctools.storage.contacts.AndroidGroup
import at.bitfire.synctools.storage.contacts.ContactsBatchOperation
import com.etesync.syncadapter.log.Logger
import java.util.UUID
import java.util.logging.Level

class LocalGroup(
        val addressBook: LocalAddressBook,
        val androidGroup: AndroidGroup
) : LocalAddress {
    companion object {
        /**
         * Processes all groups with pending members: the memberships of downloaded groups are applied
         * once all contacts are there, keeping cached memberships in sync. Then the pending members are cleared.
         */
        fun applyPendingMemberships(addressBook: LocalAddressBook) {
            for (group in addressBook.queryGroups("${GroupColumns.PENDING_MEMBERS} IS NOT NULL", null)) {
                val membersIds = group.androidGroup.pendingMemberships.mapNotNull { uid ->
                    Logger.log.fine("Assigning member: $uid")
                    addressBook.findContactByUid(uid)?.id
                }

                val batch = ContactsBatchOperation(addressBook.client)
                group.setMembers(batch, membersIds)
                batch.commit()
            }
        }
    }

    constructor(addressBook: LocalAddressBook, contact: Contact, fileName: String?, eTag: String?)
            : this(addressBook, AndroidGroup(addressBook.androidAddressBook, contact, fileName, eTag))

    override val id: Long?
        get() = androidGroup.id

    override val fileName: String?
        get() = androidGroup.fileName

    override var eTag: String?
        get() = androidGroup.eTag
        set(value) { androidGroup.eTag = value }

    override val uuid: String?
        get() = fileName

    override val isLocalOnly: Boolean
        get() = TextUtils.isEmpty(eTag)

    override val content: String
        get() {
            Logger.log.log(Level.FINE, "Preparing upload of VCard $uuid")
            return ItemParsing.writeContact(getContact())
        }

    override fun getContact(): Contact = androidGroup.getContact()

    fun add(): Uri = androidGroup.add()

    fun update(data: Contact): Uri = androidGroup.update(data)

    override fun delete(): Int {
        androidGroup.delete()
        return 1
    }

    override fun clearDirty(eTag: String?) {
        val id = requireNotNull(id)

        val values = contentValuesOf(Groups.DIRTY to 0)
        this.eTag = eTag
        if (eTag != null)
            values.put(GroupColumns.ETAG, eTag)
        androidGroup.update(values)

        // update cached group memberships
        val batch = ContactsBatchOperation(addressBook.client)
        val dataUri = ContactsContract.Data.CONTENT_URI.asSyncAdapter()

        // delete cached group memberships
        batch += BatchOperation.CpoBuilder.newDelete(dataUri)
                .withSelection(
                        CachedGroupMembership.MIMETYPE + "=? AND " + CachedGroupMembership.GROUP_ID + "=?",
                        arrayOf(CachedGroupMembership.CONTENT_ITEM_TYPE, id.toString())
                )

        // insert updated cached group memberships
        for (member in getMembers())
            batch += BatchOperation.CpoBuilder.newInsert(dataUri)
                    .withValue(CachedGroupMembership.MIMETYPE, CachedGroupMembership.CONTENT_ITEM_TYPE)
                    .withValue(CachedGroupMembership.RAW_CONTACT_ID, member)
                    .withValue(CachedGroupMembership.GROUP_ID, id)

        batch.commit()
    }

    override fun legacyPrepareForUpload(fileName: String?) {
        val uid = UUID.randomUUID().toString()
        val newFileName = fileName ?: uid
        androidGroup.update(contentValuesOf(
                GroupColumns.FILENAME to newFileName,
                GroupColumns.UID to uid
        ))
        androidGroup.fileName = newFileName
    }

    override fun prepareForUpload(fileName: String, uid: String) {
        androidGroup.update(contentValuesOf(
                GroupColumns.FILENAME to fileName,
                GroupColumns.UID to uid
        ))
        getContact().uid = uid
        androidGroup.fileName = fileName
    }

    override fun resetDeleted() {
        androidGroup.update(contentValuesOf(Groups.DELETED to 0))
    }

    private fun setMembers(batch: ContactsBatchOperation, members: List<Long>) {
        val id = id!!
        Logger.log.fine("Assigning members to group $id")

        // required for workaround for Android 7 which sets DIRTY flag when only meta-data is changed
        val changeContactIDs = HashSet<Long>()

        // delete all memberships and cached memberships for this group
        for (contact in addressBook.getByGroupMembership(id)) {
            contact.removeGroupMemberships(batch)
            changeContactIDs += contact.id!!
        }

        // insert memberships
        for (memberId in members) {
            Logger.log.fine("Assigning member: $memberId")
            val member = addressBook.findContactById(memberId)
            if (member != null) {
                member.addToGroup(batch, id)
                changeContactIDs += memberId
            } else
                Logger.log.warning("Group member not found: $memberId")
        }

        if (LocalContact.HASH_HACK)
            // workaround for Android 7 which sets DIRTY flag when only meta-data is changed
            changeContactIDs
                    .mapNotNull { addressBook.findContactById(it) }
                    .forEach { it.updateHashCode(batch) }

        // remove pending memberships
        batch += BatchOperation.CpoBuilder.newUpdate(ContentUris.withAppendedId(addressBook.androidAddressBook.groupsSyncUri(), id))
                .withValue(GroupColumns.PENDING_MEMBERS, null)
    }

    fun updateAsDirty(group: Contact, members: List<Long>): Uri {
        val ret = update(group)
        androidGroup.update(contentValuesOf(Groups.DIRTY to 1))

        val batch = ContactsBatchOperation(addressBook.client)
        setMembers(batch, members)
        batch.commit()

        return ret
    }

    fun createAsDirty(members: List<Long>): Uri {
        val ret = add()
        androidGroup.update(contentValuesOf(Groups.DIRTY to 1))

        val batch = ContactsBatchOperation(addressBook.client)
        setMembers(batch, members)
        batch.commit()

        return ret
    }

    /** Lists the raw contact IDs of all members of this group. */
    internal fun getMembers(): List<Long> = androidGroup.getMembers()

    override fun toString() = "LocalGroup(id=$id, fileName=$fileName)"
}
