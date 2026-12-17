"""
Real-time events. Each account has a channel group `user.<id>`. The server pushes an event to the
groups of everyone who should see it. The REST views and the WebSocket consumer both use these helpers,
so the two paths produce the same events.

Events (what the phone receives over the socket):
  chat.message      a new message was stored in a conversation
  chat.typing       someone started or stopped typing
  chat.conversation a conversation was created that includes this account
  chat.reaction     someone reacted to, or removed a reaction from, a message (carries the ciphertext)
  chat.keys_low     this account's one-time pre-keys are running low
  chat.revoked      this account was deleted or disabled; the socket closes (code 4401)
"""

from asgiref.sync import async_to_sync
from channels.layers import get_channel_layer

from .models import Conversation, TypingState


def user_group(user_id: int) -> str:
    return f"user.{user_id}"


def _publish(user_ids, event: dict) -> None:
    layer = get_channel_layer()
    if layer is None:
        return
    for user_id in user_ids:
        async_to_sync(layer.group_send)(user_group(user_id), event)


def _participant_ids(conversation: Conversation) -> list[int]:
    return list(conversation.participants.values_list("id", flat=True))


def notify_message(message) -> None:
    # The event carries the stored ciphertext, so the recipient can show the message without fetching the
    # whole thread again. The server already sends this ciphertext to each participant over REST.
    _publish(
        _participant_ids(message.conversation),
        {
            "type": "chat.message",
            "conversation_id": message.conversation_id,
            "message_id": message.id,
            "sender_id": message.sender_id,
            "ciphertext": message.ciphertext,
            "reply_to": message.reply_to_id,
            "created_at": message.created_at.isoformat(),
        },
    )


def notify_typing(conversation: Conversation, user, active: bool) -> None:
    _publish(
        _participant_ids(conversation),
        {
            "type": "chat.typing",
            "conversation_id": conversation.id,
            "user_id": user.pk,
            "name": user.first_name,
            "active": active,
        },
    )


def notify_conversation(conversation: Conversation) -> None:
    _publish(
        _participant_ids(conversation),
        {"type": "chat.conversation", "conversation_id": conversation.id},
    )


def notify_conversation_changed(user_ids, conversation_id: int) -> None:
    """The list of conversations changed for these people (a thread was removed, or someone left it)."""
    _publish(list(user_ids), {"type": "chat.conversation", "conversation_id": conversation_id})


def notify_reaction(conversation: Conversation, message, user, reaction_id: int, ciphertext: str | None) -> None:
    # ciphertext is None (and reaction_id 0) when the reaction was removed.
    _publish(
        _participant_ids(conversation),
        {
            "type": "chat.reaction",
            "conversation_id": conversation.id,
            "message_id": message.id,
            "user_id": user.pk,
            "reaction_id": reaction_id,
            "ciphertext": ciphertext or "",
            "removed": ciphertext is None,
        },
    )


def notify_keys_low(user_id: int) -> None:
    # The server is running short of one-time pre-keys for this account. The phone uploads more.
    _publish([user_id], {"type": "chat.keys_low"})


def notify_revoked(user_id: int) -> None:
    # Sign-in is checked only when the socket opens. Without this, a deleted or disabled account keeps
    # receiving messages on its open socket until the app restarts.
    _publish([user_id], {"type": "chat.revoked"})


def set_typing(conversation: Conversation, user, active: bool) -> None:
    """Stores the typing state the REST GET reads. Clearing deletes the row."""
    if active:
        state, _ = TypingState.objects.get_or_create(conversation=conversation, user=user)
        state.save(update_fields=["updated_at"])
    else:
        TypingState.objects.filter(conversation=conversation, user=user).delete()
