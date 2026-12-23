"""
Real-time events. Each account has a channel group `user.<id>`. The server pushes an event to the
groups of everyone who should see it. The REST views and the WebSocket consumer both use these helpers,
so the two paths produce the same events.

Events (what the phone receives over the socket):
  chat.message      a new message was stored in a conversation
  chat.typing       someone started or stopped typing
  chat.conversation a conversation was created that includes this account
  chat.reaction     someone reacted to, or removed a reaction from, a message (carries the ciphertext)
  chat.resend       a recipient could not decrypt a message this account sent; its phone encrypts it again
  chat.keys_low     this account's one-time pre-keys are running low
  chat.revoked      this account was deleted, disabled or moved to another phone; the socket closes (code 4401)
  chat.identity     a contact's identity key changed (new install or new phone); drop the session built on the old key
  chat.presence     someone this account chats with came online or went offline
"""

from asgiref.sync import async_to_sync
from channels.layers import get_channel_layer
from django.db import transaction

from .models import Conversation, IdentityChange, SignalIdentity, TypingState


def user_group(user_id: int) -> str:
    return f"user.{user_id}"


def publish(user_ids, event: dict) -> None:
    layer = get_channel_layer()
    if layer is None:
        return
    for user_id in user_ids:
        async_to_sync(layer.group_send)(user_group(user_id), event)


def message_wire_id(delivery_id: int) -> int:
    """
    Messages and reactions are separate tables with their own counters, but the phone acks one number space.
    Message deliveries take the even numbers and reaction deliveries the odd ones.
    """
    return delivery_id * 2


def reaction_wire_id(delivery_id: int) -> int:
    return delivery_id * 2 + 1


def participant_ids(conversation: Conversation) -> list[int]:
    return list(conversation.participants.values_list("id", flat=True))


def notify_message(message) -> None:
    # One event per recipient, carrying that recipient's delivery id. The phone acks the id once it has stored
    # the message; the sender stores its own copy at send time, so the sender gets no event.
    for delivery in message.deliveries.all():
        publish(
            [delivery.recipient_id],
            {
                "type": "chat.message",
                "delivery_id": message_wire_id(delivery.id),
                "conversation_id": message.conversation_id,
                "message_id": message.id,
                "sender_id": message.sender_id,
                "sender_phone": message.sender.username,
                "ciphertext": message.ciphertext,
                "kind": message.kind,
                "reply_to": message.reply_to,
                "created_at": message.created_at.isoformat(),
            },
        )


def resend_event(delivery) -> dict:
    """What the sender's phone needs to encrypt one message again. `attempt` starts at 1."""
    return {
        "type": "resend",
        "conversation_id": delivery.message.conversation_id,
        "message_id": delivery.message_id,
        "recipient_phone": delivery.recipient.username,
        "attempt": delivery.resends,
    }


def notify_resend(delivery) -> None:
    publish([delivery.message.sender_id], {**resend_event(delivery), "type": "chat.resend"})


def notify_typing(conversation: Conversation, user, active: bool) -> None:
    publish(
        participant_ids(conversation),
        {
            "type": "chat.typing",
            "conversation_id": conversation.id,
            "user_id": user.pk,
            "name": user.first_name,
            "active": active,
        },
    )


def notify_conversation(conversation: Conversation) -> None:
    publish(
        participant_ids(conversation),
        {"type": "chat.conversation", "conversation_id": conversation.id},
    )


def notify_conversation_changed(user_ids, conversation_id: int) -> None:
    """The list of conversations changed for these people (a thread was removed, or someone left it)."""
    publish(list(user_ids), {"type": "chat.conversation", "conversation_id": conversation_id})


def notify_reaction(delivery, removed: bool) -> None:
    # Only the other person in a one-to-one chat hears about a reaction. The sender keeps its own copy.
    publish(
        [delivery.recipient_id],
        {
            "type": "chat.reaction",
            "delivery_id": reaction_wire_id(delivery.id),
            "conversation_id": delivery.conversation_id,
            "message_id": delivery.message_id,
            "user_id": delivery.user_id,
            "user_phone": delivery.user.username,
            "ciphertext": delivery.ciphertext,
            "removed": removed,
        },
    )


def notify_keys_low(user_id: int) -> None:
    # The server is running short of one-time pre-keys for this account. The phone uploads more.
    publish([user_id], {"type": "chat.keys_low"})


def notify_revoked(user_id: int) -> None:
    # Sign-in is checked only when the socket opens. Without this, a deleted or disabled account keeps
    # receiving messages on its open socket until the app restarts.
    publish([user_id], {"type": "chat.revoked"})


def notify_identity_changed(user) -> None:
    """
    This account's identity key changed (a new install, or a move to a new phone). Everyone who shares a one-to-one
    chat with it drops the session built on the old key, so the next message is built from the keys it has now.
    The server cannot change a session on another phone, so it tells that phone to drop its copy. The event is stored
    (IdentityChange) until that phone acks it, so a phone that is offline gets it on its next connect.
    """
    peers = (
        Conversation.participants.through.objects.filter(conversation__participants=user, conversation__is_group=False)
        .exclude(user=user)
        .values_list("user_id", flat=True)
        .distinct()
    )
    for peer_id in list(peers):
        with transaction.atomic():
            IdentityChange.objects.filter(recipient_id=peer_id, user=user).delete()
            change = IdentityChange.objects.create(recipient_id=peer_id, user=user)
        publish([peer_id], {**identity_event(change), "type": "chat.identity"})


def identity_event(change: IdentityChange) -> dict:
    """
    The phone acks `change_id` once it has replaced its session with `phone`. `identity_key` is their key now, so a
    phone that already has a session on it keeps that session. It is null until their new phone publishes its keys.
    """
    key = SignalIdentity.objects.filter(user=change.user_id).values_list("identity_key", flat=True).first()
    return {"type": "identity", "change_id": change.id, "phone": change.user.username, "identity_key": key}


def notify_presence(user_ids, event: dict) -> None:
    publish(user_ids, {**event, "type": "chat.presence"})


def set_typing(conversation: Conversation, user, active: bool) -> None:
    """Stores the typing state the REST GET reads. Clearing deletes the row."""
    if active:
        state, _ = TypingState.objects.get_or_create(conversation=conversation, user=user)
        state.save(update_fields=["updated_at"])
    else:
        TypingState.objects.filter(conversation=conversation, user=user).delete()
