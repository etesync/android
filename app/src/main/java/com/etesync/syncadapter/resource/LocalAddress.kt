/*
 * Copyright © 2013 – 2015 Ricki Hirner (bitfire web engineering).
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the GNU Public License v3.0
 * which accompanies this distribution, and is available at
 * http://www.gnu.org/licenses/gpl.html
 */

package com.etesync.syncadapter.resource

import at.bitfire.synctools.mapping.contacts.Contact

interface LocalAddress: LocalResource<Contact> {
    val id: Long?
    var eTag: String?

    fun getContact(): Contact
}
