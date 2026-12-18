"""
The write path for messages and reactions. The REST views and the WebSocket consumer both call these, so
both paths store and announce the same thing.
"""

from .models import Conversation, Message, Reaction
from .realtime import notify_message, notify_reaction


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
    reply = None
    if reply_to_id is not None:
        reply = Message.objects.filter(pk=reply_to_id).first()
        if reply is None or reply.conversation_id != conversation.id:
            raise ServiceError("Reply target is in another conversation.")
    message = Message.objects.create(
        conversation=conversation, sender=user, ciphertext=ciphertext, reply_to=reply
    )
    notify_message(message)
    return message


def ensure_reactable(conversation: Conversation) -> None:
    if conversation.is_group:
        raise ServiceError("Reactions are only available in one-to-one chats for now.")


def set_reaction(user, conversation: Conversation, message: Message, ciphertext: str) -> Reaction:
    ensure_reactable(conversation)
    if not isinstance(ciphertext, str) or not ciphertext or len(ciphertext) > 4096:
        raise ServiceError("ciphertext is required.")
    reaction, _ = Reaction.objects.update_or_create(
        message=message, user=user, defaults={"ciphertext": ciphertext}
    )
    notify_reaction(conversation, message, user, reaction.id, ciphertext)
    return reaction


def clear_reaction(user, conversation: Conversation, message: Message) -> None:
    ensure_reactable(conversation)
    deleted, _ = Reaction.objects.filter(message=message, user=user).delete()
    if deleted:
        notify_reaction(conversation, message, user, 0, None)
