package com.etesync.syncadapter.syncadapter

import android.accounts.AccountManager
import android.content.ContentUris
import android.content.ContentValues
import android.os.Parcel
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.GroupMembership
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.Groups
import android.provider.ContactsContract.RawContacts
import at.bitfire.synctools.mapping.contacts.Contact
import com.etebase.client.Collection
import com.etesync.syncadapter.App
import com.etesync.syncadapter.Constants
import com.etesync.syncadapter.resource.ItemParsing
import com.etesync.syncadapter.resource.LocalAddressBook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader
import java.util.UUID

class ContactSyncTest : SyncTestBase() {

    private fun vcard(uid: String, name: String, extra: String = "") = """
        BEGIN:VCARD
        VERSION:3.0
        UID:$uid
        FN:$name
        N:$name;;;;
        TEL;TYPE=CELL:+1 555 0100
        EMAIL;TYPE=HOME:first@example.com
        EXTRA
        END:VCARD
    """.trimIndent().replace("EXTRA", extra.trimIndent()).replace(Regex("\n\\s*\n"), "\n").replace("\n", "\r\n")

    private fun groupVcard(uid: String, name: String, members: List<String>) = (listOf(
            "BEGIN:VCARD", "VERSION:4.0", "UID:$uid", "KIND:group", "FN:$name"
    ) + members.map { "MEMBER:urn:uuid:$it" } + "END:VCARD").joinToString("\r\n")

    private fun localAddressBook(): LocalAddressBook =
            context.contentResolver.acquireContentProviderClient(ContactsContract.AUTHORITY)!!.let {
                LocalAddressBook.find(context, it, account).single()
            }

    /** The address book's contacts by UID, failing on duplicates. */
    private fun localContacts(): Map<String, Contact> {
        val contacts = localAddressBook().findAllContacts().map { it.getContact() }
        val byUid = contacts.associateBy { it.uid!! }
        assertEquals("Duplicate contacts: ${contacts.map { it.uid }}", contacts.size, byUid.size)
        return byUid
    }

    private fun localContactId(uid: String): Long =
            localAddressBook().findAllContacts().single { it.getContact().uid == uid }.id!!

    private fun remoteContacts(collection: Collection): Map<String, Contact> =
            otherDevice.items(collection).mapValues { (_, item) ->
                ItemParsing.parseContacts(item.contentString).single()
            }

    private fun createRemoteAddressBook(): Collection =
            otherDevice.createCollection(Constants.ETEBASE_TYPE_ADDRESS_BOOK, "Test contacts")

    // the way a contacts app changes contacts: through the provider, not as a sync adapter
    private fun userInsertContact(name: String): Long {
        val addressBookAccount = localAddressBook().account
        val values = ContentValues()
        values.put(RawContacts.ACCOUNT_TYPE, addressBookAccount.type)
        values.put(RawContacts.ACCOUNT_NAME, addressBookAccount.name)
        val id = ContentUris.parseId(context.contentResolver.insert(RawContacts.CONTENT_URI, values)!!)

        val nameValues = ContentValues()
        nameValues.put(Data.RAW_CONTACT_ID, id)
        nameValues.put(Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE)
        nameValues.put(StructuredName.DISPLAY_NAME, name)
        context.contentResolver.insert(Data.CONTENT_URI, nameValues)
        return id
    }

    private fun userAddEmail(rawContactId: Long, address: String) {
        val values = ContentValues()
        values.put(Data.RAW_CONTACT_ID, rawContactId)
        values.put(Data.MIMETYPE, Email.CONTENT_ITEM_TYPE)
        values.put(Email.ADDRESS, address)
        values.put(Email.TYPE, Email.TYPE_WORK)
        context.contentResolver.insert(Data.CONTENT_URI, values)
    }

    private fun userDelete(rawContactId: Long) =
            assertEquals(1, context.contentResolver.delete(ContentUris.withAppendedId(RawContacts.CONTENT_URI, rawContactId), null, null))

    private fun groupIdsOf(rawContactId: Long): Set<Long> =
            context.contentResolver.query(Data.CONTENT_URI, arrayOf(GroupMembership.GROUP_ROW_ID),
                    "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?",
                    arrayOf(rawContactId.toString(), GroupMembership.CONTENT_ITEM_TYPE), null)!!.use { cursor ->
                val ids = HashSet<Long>()
                while (cursor.moveToNext())
                    ids += cursor.getLong(0)
                ids
            }

    override fun waitForProviderCleanup() {
        waitUntil("the address books to be removed") {
            AccountManager.get(context).getAccountsByType(App.addressBookAccountType).isEmpty()
        }
        val rawContacts = RawContacts.CONTENT_URI.buildUpon()
                .appendQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER, "true").build()
        val selection = "${RawContacts.ACCOUNT_TYPE}=?"
        val selectionArgs = arrayOf(App.addressBookAccountType)
        val noContactsLeft = {
            context.contentResolver.query(rawContacts, arrayOf(RawContacts._ID), selection, selectionArgs, null)!!
                    .use { it.count == 0 }
        }
        try {
            waitUntil("the contacts of the removed address books to be removed", 10_000, noContactsLeft)
        } catch (e: AssertionError) {
            // The contacts provider sometimes misses the removal of an account that was added a moment before,
            // and keeps its contacts until the next account change.
            context.contentResolver.delete(rawContacts, selection, selectionArgs)
            assertTrue(noContactsLeft())
        }
    }

    @Test
    fun remoteChangesReachTheDevice() {
        val addressBook = createRemoteAddressBook()
        val uid = UUID.randomUUID().toString()
        otherDevice.add(addressBook, uid, vcard(uid, "Jane Doe"))

        syncContacts()
        val contact = localContacts().getValue(uid)
        assertEquals("Jane Doe", contact.displayName)
        assertEquals("+1 555 0100", contact.phoneNumbers.single().property.text)
        assertEquals("first@example.com", contact.emails.single().property.value)

        otherDevice.update(addressBook, uid, vcard(uid, "Jane Smith"))
        syncContacts()
        assertEquals("Jane Smith", localContacts().getValue(uid).displayName)

        otherDevice.delete(addressBook, uid)
        syncContacts()
        assertTrue(localContacts().isEmpty())
    }

    @Test
    fun localChangesReachTheServer() {
        val addressBook = createRemoteAddressBook()
        syncContacts()

        val id = userInsertContact("Made On Phone")
        syncContacts()
        val uploaded = remoteContacts(addressBook).values.single()
        assertEquals("Made On Phone", uploaded.displayName)
        assertEquals(uploaded.uid, localContacts().keys.single())

        userAddEmail(id, "added@example.com")
        syncContacts()
        assertEquals(listOf("added@example.com"), remoteContacts(addressBook).getValue(uploaded.uid!!).emails.map { it.property.value })

        userDelete(id)
        syncContacts()
        assertTrue(otherDevice.items(addressBook).isEmpty())
        assertTrue(localContacts().isEmpty())
    }

    @Test
    fun groupsAndUnknownPropertiesSurviveALocalEdit() {
        val addressBook = createRemoteAddressBook()
        val contactUid = UUID.randomUUID().toString()
        val groupUid = UUID.randomUUID().toString()
        otherDevice.add(addressBook, contactUid, vcard(contactUid, "Grouped Person", "X-ETESYNC-TEST:kept"))
        otherDevice.add(addressBook, groupUid, groupVcard(groupUid, "Friends", listOf(contactUid)))
        syncContacts()

        val group = localAddressBook().findAllGroups().single()
        assertEquals("Friends", group.getContact().displayName)
        val contactId = localContactId(contactUid)
        assertEquals(setOf(group.id!!), groupIdsOf(contactId))

        userAddEmail(contactId, "second@example.com")
        syncContacts()

        val remote = remoteContacts(addressBook)
        val contact = remote.getValue(contactUid)
        assertEquals(setOf("first@example.com", "second@example.com"), contact.emails.map { it.property.value }.toSet())
        assertTrue("Unknown property lost: ${contact.unknownProperties}", contact.unknownProperties?.contains("X-ETESYNC-TEST:kept") == true)
        assertEquals(setOf(contactUid), remote.getValue(groupUid).members)

        // the unknown properties row is replaced on update, not added to
        val unknownRows = context.contentResolver.query(Data.CONTENT_URI, arrayOf(Data._ID),
                "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?",
                arrayOf(contactId.toString(), "x.davdroid/unknown-properties"), null)!!.use { it.count }
        assertEquals(1, unknownRows)
    }

    @Test
    fun wipeAndLoginRestoresEverything() {
        val addressBook = createRemoteAddressBook()
        val contactUid = UUID.randomUUID().toString()
        val groupUid = UUID.randomUUID().toString()
        otherDevice.add(addressBook, contactUid, vcard(contactUid, "Remote Person"))
        otherDevice.add(addressBook, groupUid, groupVcard(groupUid, "Family", listOf(contactUid)))
        syncContacts()
        userInsertContact("Phone Person")
        syncContacts()

        val before = localContacts().mapValues { it.value.displayName }
        assertEquals(2, before.size)
        val etagsBefore = otherDevice.items(addressBook).mapValues { it.value.etag }

        wipe()
        account = login()
        syncContacts()
        syncContacts()

        assertEquals(before, localContacts().mapValues { it.value.displayName })
        val group = localAddressBook().findAllGroups().single()
        assertEquals(setOf(group.id!!), groupIdsOf(localContactId(contactUid)))
        assertEquals(etagsBefore, otherDevice.items(addressBook).mapValues { it.value.etag })
    }

    @Test
    fun remoteUpdateKeepsGroupMemberships() {
        val addressBook = createRemoteAddressBook()
        val contactUid = UUID.randomUUID().toString()
        val groupUid = UUID.randomUUID().toString()
        otherDevice.add(addressBook, contactUid, vcard(contactUid, "Grouped Person"))
        otherDevice.add(addressBook, groupUid, groupVcard(groupUid, "Team", listOf(contactUid)))
        syncContacts()
        val groupId = localAddressBook().findAllGroups().single().id!!
        assertEquals(setOf(groupId), groupIdsOf(localContactId(contactUid)))

        otherDevice.update(addressBook, contactUid, vcard(contactUid, "Renamed Person"))
        syncContacts()

        assertEquals("Renamed Person", localContacts().getValue(contactUid).displayName)
        assertEquals(setOf(groupId), groupIdsOf(localContactId(contactUid)))

        // and nothing is uploaded because of it
        val etags = otherDevice.items(addressBook).mapValues { it.value.etag }
        syncContacts()
        assertEquals(etags, otherDevice.items(addressBook).mapValues { it.value.etag })
        assertEquals(setOf(contactUid), remoteContacts(addressBook).getValue(groupUid).members)
    }

    /** What app versions before synctools stored has to keep working after an update, without uploading anything. */
    @Test
    fun dataOfOlderAppVersionsIsKept() {
        val addressBook = createRemoteAddressBook()
        val contactUid = UUID.randomUUID().toString()
        val groupUid = UUID.randomUUID().toString()
        otherDevice.add(addressBook, contactUid, vcard(contactUid, "Old Person", "X-ETESYNC-TEST:kept"))
        otherDevice.add(addressBook, groupUid, groupVcard(groupUid, "Old Group", listOf(contactUid)))
        syncContacts()
        val book = localAddressBook()
        val contactId = localContactId(contactUid)
        val groupId = book.findAllGroups().single().id!!
        val etags = otherDevice.items(addressBook).mapValues { it.value.etag }

        // Older versions kept unknown properties under their own MIME type, and an interrupted sync could leave
        // the members of a group pending, as a Parcel.
        val dataUri = syncAdapterUri(Data.CONTENT_URI, book)
        val unknownProperties = rowsOf(contactId, "x.davdroid/unknown-properties").single()
        assertEquals(1, context.contentResolver.delete(dataUri, "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?",
                arrayOf(contactId.toString(), "x.davdroid/unknown-properties")))
        context.contentResolver.insert(dataUri, ContentValues().apply {
            put(Data.RAW_CONTACT_ID, contactId)
            put(Data.MIMETYPE, "x.syncadapter/unknown-properties")
            put(Data.DATA1, unknownProperties)
        })
        context.contentResolver.delete(dataUri, "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?",
                arrayOf(contactId.toString(), GroupMembership.CONTENT_ITEM_TYPE))
        val parcel = Parcel.obtain()
        val pendingMembers = try {
            parcel.writeStringList(listOf(contactUid))
            parcel.marshall()
        } finally {
            parcel.recycle()
        }
        assertEquals(1, context.contentResolver.update(
                ContentUris.withAppendedId(syncAdapterUri(Groups.CONTENT_URI, book), groupId),
                ContentValues().apply { put(Groups.SYNC3, pendingMembers) }, null, null))

        syncContacts()

        assertEquals(listOf(unknownProperties), rowsOf(contactId, "x.davdroid/unknown-properties"))
        assertTrue(rowsOf(contactId, "x.syncadapter/unknown-properties").isEmpty())
        assertEquals(setOf(groupId), groupIdsOf(contactId))
        assertEquals(setOf(contactUid), localContacts().keys)
        assertEquals(1, localAddressBook().findAllGroups().size)
        assertEquals(etags, otherDevice.items(addressBook).mapValues { it.value.etag })
        assertTrue("Contacts left dirty", localAddressBook().findDirty(null).isEmpty())

        // a later local edit uploads the contact with its unknown properties
        userAddEmail(contactId, "later@example.com")
        syncContacts()
        val contact = remoteContacts(addressBook).getValue(contactUid)
        assertTrue("Unknown property lost: ${contact.unknownProperties}", contact.unknownProperties?.contains("X-ETESYNC-TEST:kept") == true)
        assertEquals(setOf(contactUid), remoteContacts(addressBook).getValue(groupUid).members)
    }

    private fun syncAdapterUri(uri: android.net.Uri, book: LocalAddressBook) = uri.buildUpon()
            .appendQueryParameter(ContactsContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(RawContacts.ACCOUNT_NAME, book.account.name)
            .appendQueryParameter(RawContacts.ACCOUNT_TYPE, book.account.type)
            .build()

    private fun rowsOf(rawContactId: Long, mimeType: String): List<String?> =
            context.contentResolver.query(Data.CONTENT_URI, arrayOf(Data.DATA1),
                    "${Data.RAW_CONTACT_ID}=? AND ${Data.MIMETYPE}=?",
                    arrayOf(rawContactId.toString(), mimeType), null)!!.use { cursor ->
                val rows = mutableListOf<String?>()
                while (cursor.moveToNext())
                    rows += cursor.getString(0)
                rows
            }
}
