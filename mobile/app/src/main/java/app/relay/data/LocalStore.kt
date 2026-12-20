package app.relay.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** A message this phone has stored, already decrypted. [text] is a placeholder when it could not be read. */
data class StoredMessage(
    val id: Long,
    val conversationId: Long,
    val senderId: Long,
    val text: String,
    val replyTo: Long?,
    val createdAtMs: Long,
)

/**
 * One person's reaction on a message. [emoji] is empty when it was removed. [deliveryId] is the server's
 * delivery that set it (0 for this phone's own changes), so an older delivery never overwrites a newer one.
 */
data class StoredReaction(val messageId: Long, val userId: Long, val emoji: String, val deliveryId: Long)

/**
 * This phone's copy of the chat history, in SQLite. The server keeps a message only until this phone acks it,
 * so this database is the only history there is. It is wiped on sign-out and when another account signs in.
 */
class LocalStore(context: Context) : SQLiteOpenHelper(context.applicationContext, "relay.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE messages (" +
                "id INTEGER PRIMARY KEY, " +
                "conversation_id INTEGER NOT NULL, " +
                "sender_id INTEGER NOT NULL, " +
                "text TEXT NOT NULL, " +
                "reply_to INTEGER, " +
                "created_at_ms INTEGER NOT NULL)",
        )
        db.execSQL("CREATE INDEX messages_by_conversation ON messages (conversation_id, created_at_ms)")
        db.execSQL(
            "CREATE TABLE reactions (" +
                "message_id INTEGER NOT NULL, " +
                "user_id INTEGER NOT NULL, " +
                "emoji TEXT NOT NULL, " +
                "delivery_id INTEGER NOT NULL, " +
                "PRIMARY KEY (message_id, user_id))",
        )
    }

    /** Version 1 is the first version. Nothing is upgraded yet. */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun hasMessage(id: Long): Boolean = readableDatabase
        .rawQuery("SELECT 1 FROM messages WHERE id = ?", arrayOf(id.toString()))
        .use { it.moveToFirst() }

    fun putMessage(message: StoredMessage) {
        val values = ContentValues().apply {
            put("id", message.id)
            put("conversation_id", message.conversationId)
            put("sender_id", message.senderId)
            put("text", message.text)
            if (message.replyTo == null) putNull("reply_to") else put("reply_to", message.replyTo)
            put("created_at_ms", message.createdAtMs)
        }
        writableDatabase.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** The messages of one conversation, oldest first. */
    fun messages(conversationId: Long): List<StoredMessage> = readableDatabase
        .query(
            "messages", null, "conversation_id = ?", arrayOf(conversationId.toString()),
            null, null, "created_at_ms, id",
        )
        .use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        StoredMessage(
                            id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
                            conversationId = cursor.getLong(cursor.getColumnIndexOrThrow("conversation_id")),
                            senderId = cursor.getLong(cursor.getColumnIndexOrThrow("sender_id")),
                            text = cursor.getString(cursor.getColumnIndexOrThrow("text")),
                            replyTo = if (cursor.isNull(cursor.getColumnIndexOrThrow("reply_to"))) null
                            else cursor.getLong(cursor.getColumnIndexOrThrow("reply_to")),
                            createdAtMs = cursor.getLong(cursor.getColumnIndexOrThrow("created_at_ms")),
                        ),
                    )
                }
            }
        }

    /** The newest message of a conversation, or null when it has none here. */
    fun latestMessage(conversationId: Long): StoredMessage? = readableDatabase
        .query(
            "messages", null, "conversation_id = ?", arrayOf(conversationId.toString()),
            null, null, "created_at_ms DESC, id DESC", "1",
        )
        .use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            StoredMessage(
                id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
                conversationId = cursor.getLong(cursor.getColumnIndexOrThrow("conversation_id")),
                senderId = cursor.getLong(cursor.getColumnIndexOrThrow("sender_id")),
                text = cursor.getString(cursor.getColumnIndexOrThrow("text")),
                replyTo = if (cursor.isNull(cursor.getColumnIndexOrThrow("reply_to"))) null
                else cursor.getLong(cursor.getColumnIndexOrThrow("reply_to")),
                createdAtMs = cursor.getLong(cursor.getColumnIndexOrThrow("created_at_ms")),
            )
        }

    /** The reactions on one message that are still set (removed ones are not returned). */
    fun reactionsOn(messageId: Long): List<StoredReaction> = readableDatabase
        .query("reactions", null, "message_id = ? AND emoji <> ''", arrayOf(messageId.toString()), null, null, null)
        .use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        StoredReaction(
                            messageId = cursor.getLong(cursor.getColumnIndexOrThrow("message_id")),
                            userId = cursor.getLong(cursor.getColumnIndexOrThrow("user_id")),
                            emoji = cursor.getString(cursor.getColumnIndexOrThrow("emoji")),
                            deliveryId = cursor.getLong(cursor.getColumnIndexOrThrow("delivery_id")),
                        ),
                    )
                }
            }
        }

    /** The stored reaction of one person on one message, including a removed one (empty emoji). Null when none. */
    fun reactionOf(messageId: Long, userId: Long): StoredReaction? = readableDatabase
        .query(
            "reactions", null, "message_id = ? AND user_id = ?",
            arrayOf(messageId.toString(), userId.toString()), null, null, null,
        )
        .use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            StoredReaction(
                messageId = cursor.getLong(cursor.getColumnIndexOrThrow("message_id")),
                userId = cursor.getLong(cursor.getColumnIndexOrThrow("user_id")),
                emoji = cursor.getString(cursor.getColumnIndexOrThrow("emoji")),
                deliveryId = cursor.getLong(cursor.getColumnIndexOrThrow("delivery_id")),
            )
        }

    fun putReaction(reaction: StoredReaction) {
        val values = ContentValues().apply {
            put("message_id", reaction.messageId)
            put("user_id", reaction.userId)
            put("emoji", reaction.emoji)
            put("delivery_id", reaction.deliveryId)
        }
        writableDatabase.insertWithOnConflict("reactions", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Deletes every row. Called on sign-out, account deletion and account switch. */
    fun wipe() {
        writableDatabase.delete("messages", null, null)
        writableDatabase.delete("reactions", null, null)
    }
}
