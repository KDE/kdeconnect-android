/*
 * SPDX-FileCopyrightText: 2014 Albert Vaca Cintora <albertvaka@gmail.com>
 * SPDX-FileCopyrightText: 2018 Simon Redman <simon@ergotech.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.helpers

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.PhoneLookup
import android.util.Base64
import android.util.Base64OutputStream
import android.util.Log
import androidx.core.net.toUri
import java.io.ByteArrayOutputStream

/**
 * Helper object for contacts-related operations.
 */
object ContactsHelper {
    /**
     * The tag used for logging.
     */
    private const val TAG: String = "ContactsHelper"

    data class PhoneNumberLookupResult(
        val name: String? = null,
        val photoId: String? = null
    )

    /**
     * Lookup the name and photoID of a contact given a phone number.
     *
     * Only the first match is returned.
     *
     * @param context the context running the request.
     * @param number the phone number to lookup.
     *
     * @return a map containing the `name` and `photoID` of the contact, or an empty map if the contact could not be found.
     */
    fun phoneNumberLookup(
        context: Context,
        number: String
    ): PhoneNumberLookupResult {
        val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        val columns = arrayOf(
            PhoneLookup.DISPLAY_NAME,
            PhoneLookup.PHOTO_URI,
        )
        try {
            context.contentResolver.query(uri, columns, null, null, null).use { cursor ->
                // Take the first match only
                if (cursor != null && cursor.moveToFirst()) {
                    val name = cursor.getColumnIndex(PhoneLookup.DISPLAY_NAME).takeIf { it != -1 }?.let {
                        cursor.getString(it)
                    }
                    val photoId = cursor.getColumnIndex(PhoneLookup.PHOTO_URI).takeIf { it != -1 }?.let {
                        cursor.getString(it)
                    }
                    return PhoneNumberLookupResult(name, photoId)
                }
            }
        } catch (_: Exception) {
        }
        return PhoneNumberLookupResult()
    }

    /**
     * Get the base64 encoded photo for a contact.
     *
     * @param context the context running the request.
     * @param photoId the photoId of the contact.
     *
     * @return the base64 encoded photo, or null if the photo could not be encoded.
     */
    fun photoId64Encoded(
        context: Context,
        photoId: String
    ): String? {
        val photoUri = photoId.toUri()
        val encodedPhoto = ByteArrayOutputStream()
        return try {
            context.contentResolver.openInputStream(photoUri)!!.use { input ->
                Base64OutputStream(encodedPhoto, Base64.DEFAULT).use { output ->
                    input.copyTo(output, 1024)
                }
            }
            encodedPhoto.toString()
        } catch (ex: Exception) {
            Log.e(TAG, "Error encoding photo", ex)
            null
        }
    }

    /**
     * Get VCards using serial database lookups. This is tragically slow, so call only when needed.
     *
     * There is a faster API specified using ContactsContract.Contacts.CONTENT_MULTI_VCARD_URI,
     * but there does not seem to be a way to figure out which ID resulted in which VCard using that API.
     *
     * @param context [android.content.Context] running the request.
     * @param ids collection of uIDs to look up.
     * @return lazy sequence of uIDs paired with the corresponding VCard. Each VCard is only read
     * when the sequence reaches it, so callers that consume it one by one never hold every VCard in memory.
     */
    private fun getVCardsSlow(context: Context, ids: Collection<uID>): Sequence<Pair<uID, VCardBuilder>> {
        return ids.asSequence().mapNotNull { id ->
            val lookupKey = id.toString()
            val vcardURI =
                Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_VCARD_URI, lookupKey)

            try {
                context.contentResolver.openInputStream(vcardURI).use { input ->
                    if (input == null) {
                        Log.w("Contacts", "ContentResolver did not give us a stream for the VCard for uID $id")
                        return@mapNotNull null
                    }
                    val vcard = StringBuilder()
                    input.reader().use { reader ->
                        val buffer = CharArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val read = reader.read(buffer)
                            if (read < 0) break
                            vcard.appendRange(buffer, 0, read)
                        }
                    }
                    id to VCardBuilder(vcard)
                }
            } catch (e: Exception) {
                Log.e("Contacts", "Exception while fetching vcards", e)
                null
            }
        }
    }

    /**
     * Get the VCard for every specified raw contact ID.
     *
     * @param context [android.content.Context] running the request.
     * @param ids collection of raw contact IDs to look up.
     * @return lazy sequence of raw contact IDs paired with the corresponding VCard.
     */
    fun getVCardsForContactIDs(context: Context, ids: Collection<uID>): Sequence<Pair<uID, VCardBuilder>> {
        return getVCardsSlow(context, ids)
    }

    /**
     * Get the last-modified timestamp for every contact in the database.
     *
     * @param context [android.content.Context] running the request.
     * @return map of contact uID to last-modified timestamp.
     */
    fun getAllContactTimestamps(context: Context): Map<uID, Long> {
        val projection = arrayOf(uID.COLUMN, ContactsContract.Contacts.CONTACT_LAST_UPDATED_TIMESTAMP)
        val toReturn = HashMap<uID, Long>()
        context.contentResolver.query(ContactsContract.Contacts.CONTENT_URI, projection, null, null, null)?.use { cursor ->
            val uIDIndex = cursor.getColumnIndexOrThrow(uID.COLUMN)
            val timestampIndex = cursor.getColumnIndexOrThrow(ContactsContract.Contacts.CONTACT_LAST_UPDATED_TIMESTAMP)
            while (cursor.moveToNext()) {
                val lookupKey: String? = cursor.getString(uIDIndex)
                if (lookupKey == null) {
                    Log.w(TAG, "Got a contact without a lookup key, skipping it")
                    continue
                }
                val timestamp = if (cursor.isNull(timestampIndex)) 0L else cursor.getLong(timestampIndex)
                toReturn[uID(lookupKey)] = timestamp
            }
        }
        return toReturn
    }

    /**
     * This is a cheap ripoff of com.android.vcard.VCardBuilder.
     *
     * Maybe in the future that library will be made public and we can switch to using that!
     *
     * The main similarity is the usage of .toString() to produce the finalized VCard and the
     * usage of .appendLine(String, String) to add stuff to the vcard.
     *
     * @param vcardBody the vcard to build upon. It is taken over (and modified) rather than copied,
     * so the caller must not use it afterwards.
     */
    class VCardBuilder internal constructor(private val vcardBody: StringBuilder) {
        init {
            // Remove the end tag in place. We will add it back on in .toString()
            // Throws if VCARD_END is missing, so a malformed vcard fails closed rather than being silently accepted.
            val endIndex = vcardBody.indexOf(VCARD_END)
            require(endIndex >= 0) { "VCard is missing $VCARD_END" }
            vcardBody.setLength(endIndex)
        }

        /**
         * Appends one line with a given property name and value.
         *
         * Please note that this method does not check the validity of the property name and value.
         * So, you need to make sure that the property name and value are valid.
         *
         * @param propertyName the name of the property to append.
         * @param rawValue the value of the property to append.
         */
        fun appendLine(propertyName: String, rawValue: String) {
            vcardBody.append(propertyName)
                .append(VCARD_DATA_SEPARATOR)
                .append(rawValue)
                .append("\n")
        }

        /**
         * Converts the VCard to standard VCard format.
         *
         * Please note that this method does not check the validity of the VCard.
         * So, you need to make sure that the VCard is valid.
         *
         * @return the VCard in standard VCard format.
         */
        override fun toString(): String {
            // Temporarily append the end tag so the final String is produced with a single copy,
            // instead of copying the body and then copying it again to concatenate VCARD_END.
            val bodyLength = vcardBody.length
            vcardBody.append(VCARD_END)
            return vcardBody.toString().also { vcardBody.setLength(bodyLength) }
        }

        companion object {
            const val VCARD_END: String = "END:VCARD" // Written to terminate the vcard
            const val VCARD_DATA_SEPARATOR: String = ":"
        }
    }

    /**
     * Essentially a typedef of the type used for a unique identifier.
     *
     * @param contactLookupKey the lookup key of the contact.
     * We use the LOOKUP_KEY column of the Contacts table as a unique ID, since that's what it's.
     */
    @Suppress("ClassName")
    class uID(val contactLookupKey: String) {
        override fun toString(): String = this.contactLookupKey

        override fun hashCode(): Int = contactLookupKey.hashCode()

        override fun equals(other: Any?): Boolean {
            if (other is uID) {
                return contactLookupKey == other.contactLookupKey
            }
            return contactLookupKey == other
        }

        companion object {
            /**
             * Which Contacts column this uID is pulled from
             */
            const val COLUMN: String = ContactsContract.Contacts.LOOKUP_KEY
        }
    }
}
