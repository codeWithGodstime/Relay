"""
The write path for messages and reactions. The REST views and the WebSocket consumer both call these, so
both paths store and announce the same thing.

Nothing is kept for longer than it has to be: each message and reaction change writes one delivery row per
person still owed it. Acking a delivery deletes it, and a message with no deliveries left is deleted.
"""

from django.core.cache import cache
from django.db import transaction

from .models import Conversation, IdentityChange, Message, MessageDelivery, ReactionDelivery, SignalIdentity
from .presence import introduce
from .realtime import (
    message_wire_id,
    notify_conversation,
    notify_message,
    notify_reaction,
    reaction_wire_id,
)
from .serializers import MessageSerializer

# Most pending deliveries returned in one catch-up, over REST or the socket.
DELIVERY_BATCH = 200

# How long a sent message's answer is kept for a phone that sends it again (see send_message).
SENT_REMEMBER_SECONDS = 24 * 60 * 60

# How many times a phone may ask for one message to be encrypted again before it gives up on it.
MAX_RESENDS = 2

# Message.kind of the event recorded when an account's identity key changes.
KEY_CHANGED = "key_changed"


class ServiceError(Exception):
    """A request that cannot be done. `status` is the HTTP-style code the caller should report."""

    def __init__(self, detail: str, status: int = 400):
        super().__init__(detail)
        self.detail = detail
        self.status = status


def check_recipient_key(user, conversation: Conversation, identity_key) -> None:
    """
    Refuses (409) a one-to-one ciphertext made for a key the other person no longer uses, for example after they
    moved to a new phone. The sender's phone then fetches the new key and sends again. Older app versions send no
    key, and a person whose new phone has not published one yet has nothing to compare; both are let through.
    """
    if identity_key is None or conversation.is_group:
        return
    current = (
        SignalIdentity.objects.filter(user__conversations=conversation)
        .exclude(user=user)
        .values_list("identity_key", flat=True)
        .first()
    )
    if current is not None and current != identity_key:
        raise ServiceError("This contact's encryption key changed.", status=409)


def store_message(user, conversation: Conversation, ciphertext: str, reply_to_id: int | None) -> Message:
    if not isinstance(ciphertext, str) or not ciphertext:
        raise ServiceError("ciphertext is required.")
    if len(ciphertext) > 64_000:
        raise ServiceError("Message is too long.")
    if reply_to_id is not None:
        if isinstance(reply_to_id, bool) or not isinstance(reply_to_id, int) or reply_to_id < 1:
            raise ServiceError("reply_to must be a message id.")
        # A message is deleted once everyone has acked it, so a missing row is a normal reply target.
        # Only a row that still exists in another conversation is refused.
        reply = Message.objects.filter(pk=reply_to_id).first()
        if reply is not None and reply.conversation_id != conversation.id:
            raise ServiceError("Reply target is in another conversation.")
    recipients = conversation.participants.exclude(pk=user.pk)
    if not conversation.is_group and not recipients.exists():
        raise ServiceError("This contact is no longer on Relay.", status=410)
    with transaction.atomic():
        message = Message.objects.create(
            conversation=conversation, sender=user, ciphertext=ciphertext, reply_to=reply_to_id
        )
        MessageDelivery.objects.bulk_create(
            [MessageDelivery(message=message, recipient=person) for person in recipients]
        )
        first = not conversation.has_messages
        if first:
            conversation.has_messages = True
            conversation.save(update_fields=["has_messages"])
    notify_message(message)
    if first and not conversation.is_group:
        introduce(conversation)
    return message


def show_chat(conversation: Conversation) -> None:
    """
    Makes a one-to-one chat that began with a call visible, as a first message does. Only the caller that changes the
    row announces it, so two calls at once do it once. A chat deleted meanwhile has no row, so nothing happens.
    """
    if Conversation.objects.filter(pk=conversation.pk, has_messages=False).update(has_messages=True):
        introduce(conversation)
        notify_conversation(conversation)


def record_missed_call(caller, conversation: Conversation, callee_id: int) -> None:
    """
    Stores a missed call as an event for the callee only, with no ciphertext. It runs on a worker thread after the
    call rang out, so the rows are read again here: if the conversation, caller or callee was deleted meanwhile,
    nothing is stored.
    """
    with transaction.atomic():
        live = (
            Conversation.objects.filter(pk=conversation.pk, participants=caller.pk)
            .filter(participants=callee_id)
            .first()
        )
        if live is None:
            return
        message = Message.objects.create(conversation=live, sender_id=caller.pk, ciphertext="", kind="missed_call")
        MessageDelivery.objects.create(message=message, recipient_id=callee_id)
    show_chat(live)
    notify_message(message)


def send_message(user, conversation: Conversation, ciphertext, reply_to_id, client_id=None, identity_key=None) -> dict:
    """
    Stores a message and returns it as the API shape. A phone that lost the answer may send again with the
    same `client_id`; that returns the first result and stores nothing new. `identity_key` is the recipient key
    the ciphertext was made for (see check_recipient_key).
    """
    cache_key = None
    if client_id is not None:
        if not isinstance(client_id, str) or not 0 < len(client_id) <= 64:
            raise ServiceError("client_id must be a string of 1 to 64 characters.")
        cache_key = f"sent:{user.pk}:{conversation.pk}:{client_id}"
        sent = cache.get(cache_key)
        if sent is not None:
            return sent
    check_recipient_key(user, conversation, identity_key)
    data = dict(MessageSerializer(store_message(user, conversation, ciphertext, reply_to_id)).data)
    if cache_key is not None:
        cache.set(cache_key, data, SENT_REMEMBER_SECONDS)
    return data


def record_key_change(user) -> None:
    """
    Puts a "key changed" event in each one-to-one thread with this account that has messages. It carries no
    ciphertext: it only says the key changed, which the server already knows. Every participant gets it as a
    delivery, the changed account included, so both people see it in the thread.
    """
    for conversation in Conversation.objects.filter(participants=user, is_group=False, has_messages=True):
        with transaction.atomic():
            message = Message.objects.create(conversation=conversation, sender=user, ciphertext="", kind=KEY_CHANGED)
            MessageDelivery.objects.bulk_create(
                [MessageDelivery(message=message, recipient=person) for person in conversation.participants.all()]
            )
        notify_message(message)


def ack_identity_change(user, change_id) -> None:
    """The phone replaced its session with that contact. An id that is not the caller's, or is outdated, is ignored."""
    if isinstance(change_id, bool) or not isinstance(change_id, int):
        raise ServiceError("change_id must be a number.")
    IdentityChange.objects.filter(pk=change_id, recipient=user).delete()


def ensure_reactable(conversation: Conversation) -> None:
    if conversation.is_group:
        raise ServiceError("Reactions are only available in one-to-one chats for now.")


def set_reaction(user, conversation: Conversation, message_id: int, ciphertext: str, identity_key=None) -> ReactionDelivery:
    ensure_reactable(conversation)
    check_recipient_key(user, conversation, identity_key)
    if not isinstance(ciphertext, str) or not ciphertext or len(ciphertext) > 4096:
        raise ServiceError("ciphertext is required.")
    delivery = write_reaction_delivery(user, conversation, message_id, ciphertext)
    notify_reaction(delivery, removed=False)
    return delivery


def clear_reaction(user, conversation: Conversation, message_id: int) -> None:
    ensure_reactable(conversation)
    delivery = write_reaction_delivery(user, conversation, message_id, "")
    notify_reaction(delivery, removed=True)


def write_reaction_delivery(user, conversation: Conversation, message_id: int, ciphertext: str) -> ReactionDelivery:
    """One reaction change for the other person. An empty ciphertext means the reaction was removed."""
    if isinstance(message_id, bool) or not isinstance(message_id, int) or message_id < 1:
        raise ServiceError("message_id must be a message id.")
    # The message may already be deleted (everyone acked it), so a missing row is fine.
    # A row that exists must belong to this conversation.
    row_conversation = Message.objects.filter(pk=message_id).values_list("conversation_id", flat=True).first()
    if row_conversation is not None and row_conversation != conversation.id:
        raise ServiceError("Not found.", status=404)
    other = conversation.participants.exclude(pk=user.pk).first()
    if other is None:
        raise ServiceError("This contact is no longer on Relay.", status=410)
    return ReactionDelivery.objects.create(
        recipient=other,
        conversation=conversation,
        message_id=message_id,
        user=user,
        ciphertext=ciphertext,
    )


def pending_for(user, limit: int | None) -> list[dict]:
    """
    What this person has not acked yet, oldest first (by when it was created, so a reaction comes after the
    message it is on). Message and reaction items share one id space, see message_wire_id. `limit=None`
    returns everything. Messages waiting to be encrypted again by their sender are left out.
    """
    messages = (
        MessageDelivery.objects.filter(recipient=user, needs_resend=False)
        .select_related("message", "message__sender", "message__conversation")
        .order_by("message__created_at", "id")
    )
    reactions = (
        ReactionDelivery.objects.filter(recipient=user)
        .select_related("user", "conversation")
        .order_by("created_at", "id")
    )
    if limit is not None:
        messages = messages[:limit]
        reactions = reactions[:limit]
    items = [
        (
            d.message.created_at,
            {
                "delivery_id": message_wire_id(d.id),
                "type": "message",
                "conversation_id": d.message.conversation_id,
                "message_id": d.message_id,
                "sender_id": d.message.sender_id,
                "sender_phone": d.message.sender.username,
                "ciphertext": d.message.ciphertext,
                "kind": d.message.kind,
                "reply_to": d.message.reply_to,
                "created_at": d.message.created_at.isoformat(),
            },
        )
        for d in messages
    ]
    items += [
        (
            r.created_at,
            {
                "delivery_id": reaction_wire_id(r.id),
                "type": "reaction",
                "conversation_id": r.conversation_id,
                "message_id": r.message_id,
                "user_id": r.user_id,
                "user_phone": r.user.username,
                "ciphertext": r.ciphertext,
                "removed": r.ciphertext == "",
            },
        )
        for r in reactions
    ]
    items.sort(key=lambda item: (item[0], item[1]["delivery_id"]))
    items = [item for _, item in items]
    return items if limit is None else items[:limit]


def ack_deliveries(user, ids: list[int]) -> None:
    """
    Removes the caller's deliveries with these wire ids (even = message, odd = reaction). A message whose
    last recipient has acked is deleted, together with its ciphertext. Ids that are not the caller's are ignored.
    """
    message_delivery_ids = [i // 2 for i in ids if i % 2 == 0]
    reaction_delivery_ids = [i // 2 for i in ids if i % 2 == 1]
    with transaction.atomic():
        acked = MessageDelivery.objects.filter(recipient=user, id__in=message_delivery_ids)
        message_ids = list(acked.values_list("message_id", flat=True))
        acked.delete()
        Message.objects.filter(pk__in=message_ids, deliveries__isnull=True).delete()
        ReactionDelivery.objects.filter(recipient=user, id__in=reaction_delivery_ids).delete()
