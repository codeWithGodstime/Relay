package app.relay.data

/**
 * What the security-code screen shows for one contact.
 *
 * [code] is the safety number for the key we trust, or null before any conversation exists. [verified]
 * means the user checked that code in person. [keyChanged] means the contact presented a different key;
 * [changedCode] is the safety number for that new key, which the user must compare before accepting it.
 */
data class SecurityInfo(
    val code: String?,
    val verified: Boolean,
    val keyChanged: Boolean,
    val changedCode: String?,
)
