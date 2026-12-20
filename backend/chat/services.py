"""
The write path for messages and reactions. The REST views and the WebSocket consumer both call these, so
both paths store and announce the same thing.

Nothing is kept for longer than it has to be: each message and reaction change writes one delivery row per
person still owed it. Acking a delivery deletes it, and a message with no deliveries left is deleted.
"""

from django.db import transaction

from .models import Conversation, Message, MessageDelivery, ReactionDelivery
from .realtime import notify_message, notify_reaction

# Most pending deliveries returned in one catch-up, over REST or the socket.
DELIVERY_BATCH = 200


class ServiceError(Exception):
    """A request that cannot be done. `status` is the HTTP-style code the caller should report."""

    def __init__(self, detail: str, status: int = 400):
        super().__init__(detail)
        self.detail = detail
        self.status = status


def store_message(user, conversation: Conversation, ciphertext: str, reply_to_id: int | None) -> Message:
    if not isinstance(ciphertext, str) or not ciphertext:
        raise ServiceError("ciphertext is required.")
    if len(ciphertext) > 64_000:
        raise ServiceError("Message is too long.")
    if reply_to_id is not None:
        reply = Message.objects.filter(pk=reply_to_id).first()
        if reply is None or reply.conversation_id != conversation.id:
            raise ServiceError("Reply target is in another conversation.")
    with transaction.atomic():
        message = Message.objects.create(
            conversation=conversation, sender=user, ciphertext=ciphertext, reply_to=reply_to_id
        )
        recipients = conversation.participants.exclude(pk=user.pk)
        MessageDelivery.objects.bulk_create(
            [MessageDelivery(message=message, recipient=person) for person in recipients]
        )
        if not conversation.has_messages:
            conversation.has_messages = True
            conversation.save(update_fields=["has_messages"])
    notify_message(message)
    return message


def ensure_reactable(conversation: Conversation) -> None:
    if conversation.is_group:
        raise ServiceError("Reactions are only available in one-to-one chats for now.")


def set_reaction(user, conversation: Conversation, message: Message, ciphertext: str) -> ReactionDelivery:
    ensure_reactable(conversation)
    if not isinstance(ciphertext, str) or not ciphertext or len(ciphertext) > 4096:
        raise ServiceError("ciphertext is required.")
    delivery = write_reaction_delivery(user, conversation, message, ciphertext)
    notify_reaction(delivery, removed=False)
    return delivery


def clear_reaction(user, conversation: Conversation, message: Message) -> None:
    ensure_reactable(conversation)
    delivery = write_reaction_delivery(user, conversation, message, "")
    notify_reaction(delivery, removed=True)


def write_reaction_delivery(user, conversation: Conversation, message: Message, ciphertext: str) -> ReactionDelivery:
    """One reaction change for the other person. An empty ciphertext means the reaction was removed."""
    other = conversation.participants.exclude(pk=user.pk).first()
    return ReactionDelivery.objects.create(
        recipient=other,
        conversation=conversation,
        message_id=message.id,
        user=user,
        ciphertext=ciphertext,
    )


def pending_for(user, limit: int) -> list[dict]:
    """What this person has not acked yet, oldest first. Message and reaction items share one ordering."""
    messages = (
        MessageDelivery.objects.filter(recipient=user)
        .select_related("message", "message__sender", "message__conversation")
        .order_by("id")[:limit]
    )
    reactions = (
        ReactionDelivery.objects.filter(recipient=user)
        .select_related("user", "conversation")
        .order_by("id")[:limit]
    )
    items = [
        {
            "delivery_id": d.id,
            "type": "message",
            "conversation_id": d.message.conversation_id,
            "message_id": d.message_id,
            "sender_id": d.message.sender_id,
            "sender_phone": d.message.sender.username,
            "ciphertext": d.message.ciphertext,
            "reply_to": d.message.reply_to,
            "created_at": d.message.created_at.isoformat(),
        }
        for d in messages
    ]
    items += [
        {
            "delivery_id": r.id,
            "type": "reaction",
            "conversation_id": r.conversation_id,
            "message_id": r.message_id,
            "user_id": r.user_id,
            "user_phone": r.user.username,
            "ciphertext": r.ciphertext,
            "removed": r.ciphertext == "",
        }
        for r in reactions
    ]
    return sorted(items, key=lambda item: item["delivery_id"])[:limit]


def ack_deliveries(user, ids: list[int]) -> None:
    """
    Removes the caller's deliveries with these ids. A message whose last recipient has acked is deleted,
    together with its ciphertext. Ids that are not the caller's are ignored.
    """
    with transaction.atomic():
        acked = MessageDelivery.objects.filter(recipient=user, id__in=ids)
        message_ids = list(acked.values_list("message_id", flat=True))
        acked.delete()
        Message.objects.filter(pk__in=message_ids, deliveries__isnull=True).delete()
        ReactionDelivery.objects.filter(recipient=user, id__in=ids).delete()
