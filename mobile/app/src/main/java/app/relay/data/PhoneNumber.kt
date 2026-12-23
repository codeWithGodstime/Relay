package app.relay.data

import java.security.MessageDigest

private val LOCAL = Regex("^0\\d{10}$")
private val BARE = Regex("^[1-9]\\d{9}$")
private val INTL = Regex("^\\+234\\d{10}$")

/**
 * Nigerian numbers only. Mirrors backend/chat/phone.py.
 * The 10 digits after +234 are the national number and do not start with 0, so the
 * usual form is 803 123 4567. A leading 0 is tolerated (0803 123 4567).
 * Returns the +234 form, or null when the format is invalid.
 */
fun normalizeNgPhone(raw: String): String? {
    val compact = raw.replace(Regex("[\\s\\-()]"), "")
    return when {
        LOCAL.matches(compact) -> "+234" + compact.substring(1)
        BARE.matches(compact) -> "+234$compact"
        INTL.matches(compact) -> compact
        else -> null
    }
}

/**
 * Whether the field may show this text while typing: digits only, at most 10 of them,
 * or 11 when it starts with the local 0.
 */
fun acceptsPhoneInput(raw: String): Boolean {
    if (!raw.all { it.isDigit() }) return false
    val maxDigits = if (raw.startsWith("0")) 11 else 10
    return raw.length <= maxDigits
}

/**
 * SHA-256 of a +234 number, as hex. Contacts are looked up on the server by this hash, so the address book's numbers
 * never leave the phone. Mirrors hash_phone in backend/chat/phone.py.
 */
fun hashPhone(e164: String): String =
    MessageDigest.getInstance("SHA-256").digest(e164.toByteArray()).joinToString("") { "%02x".format(it) }

/** Display form, e.g. +234 803 123 4567. */
fun formatNgPhone(e164: String): String =
    if (e164.length == 14) "${e164.substring(0, 4)} ${e164.substring(4, 7)} ${e164.substring(7, 10)} ${e164.substring(10)}"
    else e164
