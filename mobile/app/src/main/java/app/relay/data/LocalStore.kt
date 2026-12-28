package app.relay.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Where a stored message is in its life. An unsent message is a row whose id equals its local_id (negative). */
object MessageState {
    const val SENT = 0
    const val PENDING = 1
    const val WAITING = 2
    const val FAILED = 3

    /** Received, but this phone could not decrypt it. The sender was asked to send it again. */
    const val UNREADABLE = 4
}

/** The sender id of a note the app itself adds to a thread: the contact's security code changed. */
const val NOTE_SENDER = 0L

/** The sender id of the note for this phone's own key change (its account moved to a new phone). */
const val NOTE_SELF_SENDER = -1L

/** The sender id of a call line about an incoming call that this phone wrote itself: the caller's id is not known. */
const val CALL_PEER_SENDER = -2L

/** The [StoredMessage.kind] of a line about a voice call. It is never sent, replied to or reacted to. */
const val CALL_KIND = "call"

/**
 * A message this phone has stored, already decrypted. [text] is a placeholder when it could not be read.
 * [localId] is set only on messages this phone sent: it is the id the message had before the server numbered it,
 * and it stays as the row's identity on screen. [state] is a [MessageState]. [peerPhone] is who an unsent
 * message goes to (empty for groups).
 */
data class StoredMessage(
    val id: Long,
    val conversationId: Long,
    val senderId: Long,
    val text: String,
    val replyTo: Long?,
    val createdAtMs: Long,
    val localId: Long? = null,
    val state: Int = MessageState.SENT,
    val peerPhone: String? = null,
    /** False for a received message until its chat is opened. */
    val seen: Boolean = true,
    /** "message", or "call" for a line about a voice call, whose [text] is what the thread shows. */
    val kind: String = "message",
)

/**
 * One person's reaction on a message. [emoji] is empty when it was removed. [deliveryId] is the server's
 * delivery that set it (0 for this phone's own changes), so an older delivery never overwrites a newer one.
 */
data class StoredReaction(val messageId: Long, val userId: Long, val emoji: String, val deliveryId: Long)

/**
 * This phone's copy of the chat history, in SQLite. The server keeps a message only until this phone acks it,
 * so this database is the only history there is. It also holds the outbox: messages typed here that are not
 * delivered yet. It is wiped on sign-out and when another account signs in.
 */
class LocalStore(context: Context) : SQLiteOpenHelper(context.applicationContext, "relay.db", null, 4) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE messages (" +
                "id INTEGER PRIMARY KEY, " +
                "conversation_id INTEGER NOT NULL, " +
                "sender_id INTEGER NOT NULL, " +
                "text TEXT NOT NULL, " +
                "reply_to INTEGER, " +
                "created_at_ms INTEGER NOT NULL, " +
                "local_id INTEGER, " +
                "state INTEGER NOT NULL DEFAULT 0, " +
                "peer_phone TEXT, " +
                "seen INTEGER NOT NULL DEFAULT 1, " +
                "kind TEXT NOT NULL DEFAULT 'message')",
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

    /**
     * Version 2 adds the outbox columns, version 3 the seen flag, version 4 the kind. The history is kept, counts as
     * seen, and is all messages.
     */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE messages ADD COLUMN local_id INTEGER")
            db.execSQL("ALTER TABLE messages ADD COLUMN state INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE messages ADD COLUMN peer_phone TEXT")
        }
        if (oldVersion < 3) db.execSQL("ALTER TABLE messages ADD COLUMN seen INTEGER NOT NULL DEFAULT 1")
        if (oldVersion < 4) db.execSQL("ALTER TABLE messages ADD COLUMN kind TEXT NOT NULL DEFAULT 'message'")
    }

    fun message(id: Long): StoredMessage? = readableDatabase
        .query("messages", null, "id = ?", arrayOf(id.toString()), null, null, null)
        .use { cursor -> if (cursor.moveToFirst()) cursor.toMessage() else null }

    /**
     * Fills in a message that was unreadable before. It keeps its place in the thread. With [unread] it counts as new
     * again, because the reader has only seen its placeholder.
     */
    fun setText(id: Long, text: String, unread: Boolean) {
        val values = ContentValues().apply {
            put("text", text)
            put("state", MessageState.SENT)
            if (unread) put("seen", 0)
        }
        writableDatabase.update("messages", values, "id = ?", arrayOf(id.toString()))
    }

    private fun valuesOf(message: StoredMessage) = ContentValues().apply {
        put("id", message.id)
        put("conversation_id", message.conversationId)
        put("sender_id", message.senderId)
        put("text", message.text)
        if (message.replyTo == null) putNull("reply_to") else put("reply_to", message.replyTo)
        put("created_at_ms", message.createdAtMs)
        if (message.localId == null) putNull("local_id") else put("local_id", message.localId)
        put("state", message.state)
        if (message.peerPhone == null) putNull("peer_phone") else put("peer_phone", message.peerPhone)
        put("seen", if (message.seen) 1 else 0)
        put("kind", message.kind)
    }

    private fun Cursor.toMessage() = StoredMessage(
        id = getLong(getColumnIndexOrThrow("id")),
        conversationId = getLong(getColumnIndexOrThrow("conversation_id")),
        senderId = getLong(getColumnIndexOrThrow("sender_id")),
        text = getString(getColumnIndexOrThrow("text")),
        replyTo = if (isNull(getColumnIndexOrThrow("reply_to"))) null else getLong(getColumnIndexOrThrow("reply_to")),
        createdAtMs = getLong(getColumnIndexOrThrow("created_at_ms")),
        localId = if (isNull(getColumnIndexOrThrow("local_id"))) null else getLong(getColumnIndexOrThrow("local_id")),
        state = getInt(getColumnIndexOrThrow("state")),
        peerPhone = if (isNull(getColumnIndexOrThrow("peer_phone"))) null else getString(getColumnIndexOrThrow("peer_phone")),
        seen = getInt(getColumnIndexOrThrow("seen")) != 0,
        kind = getString(getColumnIndexOrThrow("kind")),
    )

    /**
     * Stores [message] with a time that is never earlier than the newest message already in its conversation,
     * so a thread stays in arrival order and a row never moves once shown. Returns the message as stored.
     */
    @Synchronized
    fun putInOrder(message: StoredMessage): StoredMessage {
        val db = writableDatabase
        val newest = db.rawQuery(
            "SELECT MAX(created_at_ms) FROM messages WHERE conversation_id = ?",
            arrayOf(message.conversationId.toString()),
        ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
        var stamp = maxOf(message.createdAtMs, (newest ?: Long.MIN_VALUE) + 1)
        if (message.id > 0) {
            // Catching up after being offline, a live message can arrive before older missed ones. When received
            // rows with a larger server id are already here, this one takes the earliest of their times, and the
            // abs(id) tie-break in [messages] puts it before them.
            val earliestNewer = db.rawQuery(
                "SELECT MIN(created_at_ms) FROM messages " +
                    "WHERE conversation_id = ? AND local_id IS NULL AND id > ?",
                arrayOf(message.conversationId.toString(), message.id.toString()),
            ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
            if (earliestNewer != null) stamp = earliestNewer
        }
        val stamped = message.copy(createdAtMs = stamp)
        db.insertWithOnConflict("messages", null, valuesOf(stamped), SQLiteDatabase.CONFLICT_REPLACE)
        return stamped
    }

    /**
     * The messages of one conversation, oldest first. Unsent rows have negative ids that count down, so
     * abs(id) puts the earlier one first when the times tie.
     */
    fun messages(conversationId: Long): List<StoredMessage> = readableDatabase
        .query(
            "messages", null, "conversation_id = ?", arrayOf(conversationId.toString()),
            null, null, "created_at_ms, abs(id)",
        )
        .use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toMessage()) } }

    /** The newest message of a conversation (notes are skipped), or null when it has none here. */
    fun latestMessage(conversationId: Long): StoredMessage? = readableDatabase
        .query(
            "messages", null, "conversation_id = ? AND sender_id NOT IN ($NOTE_SENDER, $NOTE_SELF_SENDER)",
            arrayOf(conversationId.toString()),
            null, null, "created_at_ms DESC, abs(id) DESC", "1",
        )
        .use { cursor -> if (cursor.moveToFirst()) cursor.toMessage() else null }

    /** How many received messages of a conversation have not been seen yet. */
    fun unreadCount(conversationId: Long): Int = readableDatabase
        .rawQuery("SELECT COUNT(*) FROM messages WHERE conversation_id = ? AND seen = 0", arrayOf(conversationId.toString()))
        .use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }

    /** Marks every message of a conversation as seen. Returns the ids that were not, oldest first. */
    @Synchronized
    fun markSeen(conversationId: Long): List<Long> {
        val db = writableDatabase
        val where = "conversation_id = ? AND seen = 0"
        val args = arrayOf(conversationId.toString())
        val ids = db.query("messages", arrayOf("id"), where, args, null, null, "created_at_ms, abs(id)")
            .use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }
        if (ids.isNotEmpty()) db.update("messages", ContentValues().apply { put("seen", 1) }, where, args)
        return ids
    }

    /** The oldest message still waiting to be delivered (pending or waiting), or null. */
    fun nextUnsent(): StoredMessage? = readableDatabase
        .query(
            "messages", null, "state IN (?, ?)",
            arrayOf(MessageState.PENDING.toString(), MessageState.WAITING.toString()),
            null, null, "created_at_ms, id DESC", "1",
        )
        .use { cursor -> if (cursor.moveToFirst()) cursor.toMessage() else null }

    /**
     * Puts failed messages back in the outbox: those of one contact, or all of them when [peerPhone] is null. Used when
     * their keys are published again, and on each socket connect, since a missed key-change event is not sent again.
     * Returns the conversations they are in, so those threads can be read again.
     */
    @Synchronized
    fun requeueFailed(peerPhone: String? = null): List<Long> {
        val db = writableDatabase
        val where = if (peerPhone == null) "state = ?" else "peer_phone = ? AND state = ?"
        val args = if (peerPhone == null) {
            arrayOf(MessageState.FAILED.toString())
        } else {
            arrayOf(peerPhone, MessageState.FAILED.toString())
        }
        val conversations = db.query("messages", arrayOf("conversation_id"), where, args, "conversation_id", null, null)
            .use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }
        if (conversations.isNotEmpty()) {
            db.update("messages", ContentValues().apply { put("state", MessageState.PENDING) }, where, args)
        }
        return conversations
    }

    /** Sets the state of an unsent message (the row whose id is [localId]). */
    fun setState(localId: Long, state: Int) {
        val values = ContentValues().apply { put("state", state) }
        writableDatabase.update("messages", values, "id = ?", arrayOf(localId.toString()))
    }

    /**
     * The server numbered a pending message: replaces its id with [serverId] and marks it sent. The local id and
     * the time stay, so the row keeps its place. Returns false when the pending row is gone (a sign-out wiped it).
     */
    @Synchronized
    fun markSent(localId: Long, serverId: Long): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("id", serverId)
                put("state", MessageState.SENT)
            }
            val changed = db.updateWithOnConflict(
                "messages", values, "id = ? AND local_id = ?",
                arrayOf(localId.toString(), localId.toString()), SQLiteDatabase.CONFLICT_REPLACE,
            )
            db.setTransactionSuccessful()
            return changed > 0
        } finally {
            db.endTransaction()
        }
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

    /** Every reaction still set on the messages of one conversation, in one query. */
    fun reactionsIn(conversationId: Long): List<StoredReaction> = readableDatabase
        .rawQuery(
            "SELECT message_id, user_id, emoji, delivery_id FROM reactions WHERE emoji <> '' AND message_id IN " +
                "(SELECT id FROM messages WHERE conversation_id = ?)",
            arrayOf(conversationId.toString()),
        )
        .use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(StoredReaction(cursor.getLong(0), cursor.getLong(1), cursor.getString(2), cursor.getLong(3)))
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
