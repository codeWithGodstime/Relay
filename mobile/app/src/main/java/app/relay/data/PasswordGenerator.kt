package app.relay.data

import java.security.SecureRandom

private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
private const val LENGTH = 32

private val random = SecureRandom()

/**
 * A random password for the account, generated on device. The user never types it.
 * It is used only for Basic auth and is never shown or logged.
 */
fun generatePassword(): String {
    val chars = CharArray(LENGTH) { ALPHABET[random.nextInt(ALPHABET.length)] }
    return String(chars)
}
