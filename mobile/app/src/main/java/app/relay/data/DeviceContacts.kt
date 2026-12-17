package app.relay.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

/** One number from the device address book, in +234 form, with the name saved on the device. */
data class DeviceContact(val name: String, val phoneE164: String)

/** True when the app may read the address book. */
fun hasContactsPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

/** Android 17 (API 37) and later: may this app reach devices on the local network? Always true before that. */
const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

fun needsLocalNetworkPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT >= 37 &&
        ContextCompat.checkSelfPermission(context, LOCAL_NETWORK_PERMISSION) != PackageManager.PERMISSION_GRANTED

/**
 * Reads the device address book and returns each Nigerian number once, in +234 form.
 * Numbers that do not normalize are skipped. Needs READ_CONTACTS, and blocks, so call it off the
 * main thread. Returns an empty list when permission is missing.
 */
fun readDeviceContacts(context: Context): List<DeviceContact> {
    val projection = arrayOf(
        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
        ContactsContract.CommonDataKinds.Phone.NUMBER,
    )
    val byNumber = LinkedHashMap<String, DeviceContact>()
    try {
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            projection,
            null,
            null,
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC",
        )?.use { cursor ->
            val nameIndex = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numberIndex = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (cursor.moveToNext()) {
                val e164 = normalizeNgPhone(cursor.getString(numberIndex).orEmpty()) ?: continue
                val name = cursor.getString(nameIndex).orEmpty().trim()
                // Keep the first name seen for each number. Later duplicates add nothing.
                if (!byNumber.containsKey(e164)) {
                    byNumber[e164] = DeviceContact(name = name, phoneE164 = e164)
                }
            }
        }
    } catch (e: SecurityException) {
        return emptyList()
    }
    return byNumber.values.toList()
}
