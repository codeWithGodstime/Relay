package app.relay.data

private val LOCAL = Regex("^0\\d{10}$")
private val INTL = Regex("^\\+234\\d{10}$")

/**
 * Nigerian numbers only. Mirrors backend/chat/phone.py.
 * Returns the +234 form, or null when the format is invalid.
 */
fun normalizeNgPhone(raw: String): String? {
    val compact = raw.replace(Regex("[\\s\\-()]"), "")
    return when {
        LOCAL.matches(compact) -> "+234" + compact.substring(1)
        INTL.matches(compact) -> compact
        else -> null
    }
}

/** Display form, e.g. +234 803 123 4567. */
fun formatNgPhone(e164: String): String =
    if (e164.length == 14) "${e164.substring(0, 4)} ${e164.substring(4, 7)} ${e164.substring(7, 10)} ${e164.substring(10)}"
    else e164
