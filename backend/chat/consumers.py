from channels.db import database_sync_to_async
from channels.generic.websocket import AsyncJsonWebsocketConsumer

from .models import Conversation, Message, Reaction
from .realtime import notify_typing, set_typing, user_group
from .serializers import MessageSerializer, ReactionSerializer
from .services import ServiceError, clear_reaction, set_reaction, store_message

# Close code for "not signed in". Sent before accept, so the handshake is refused.
UNAUTHORIZED = 4401
# Most messages sent back in one catch-up.
RESUME_LIMIT = 200


class ChatConsumer(AsyncJsonWebsocketConsumer):
    """
    One socket per signed-in phone. It carries everything live in both directions:

    Phone -> server requests, each with an "id" the server answers with "ack" or "error":
      send     {conversation_id, ciphertext, reply_to?}      -> ack with the saved message
      react    {conversation_id, message_id, ciphertext}      -> ack with the saved reaction
      unreact  {conversation_id, message_id}                  -> ack
      resume   {after}  messages with a larger id, oldest first, then ack with the last id
    Phone -> server, no answer: {"type": "typing", ...} and {"type": "ping"}.

    Server -> phone events: message, reaction, typing, conversation, keys_low, and revoked (then closed).
    """

    async def connect(self):
        user = self.scope.get("user")
        if user is None or not user.is_authenticated:
            await self.close(code=UNAUTHORIZED)
            return
        self.user = user
        self.group = user_group(user.pk)
        await self.channel_layer.group_add(self.group, self.channel_name)
        await self.accept()
        await self.send_json({"type": "ready", "user_id": user.pk})

    async def disconnect(self, code):
        group = getattr(self, "group", None)
        if group:
            await self.channel_layer.group_discard(group, self.channel_name)

    async def receive_json(self, content, **kwargs):
        kind = content.get("type")
        if kind == "ping":
            await self.send_json({"type": "pong"})
        elif kind == "typing":
            await self._typing(content)
        elif kind in ("send", "react", "unreact", "resume"):
            await self._request(kind, content)
        else:
            await self.send_json({"type": "error", "detail": "Unknown event."})

    # ---- Requests that need an answer ----------------------------------------------------------

    async def _request(self, kind, content):
        request_id = content.get("id")
        try:
            if kind == "resume":
                await self._resume(request_id, content)
                return
            body = await database_sync_to_async(self._run)(kind, content)
            await self.send_json({"type": "ack", "id": request_id, **body})
        except ServiceError as exc:
            await self.send_json({"type": "error", "id": request_id, "status": exc.status, "detail": exc.detail})
        except (Conversation.DoesNotExist, Message.DoesNotExist):
            await self.send_json({"type": "error", "id": request_id, "status": 404, "detail": "Not found."})
        except (TypeError, ValueError):
            await self.send_json({"type": "error", "id": request_id, "status": 400, "detail": "Bad request."})

    def _run(self, kind, content):
        """Database work for send, react and unreact. Runs in a worker thread."""
        conversation = self._conversation(content.get("conversation_id"))
        if kind == "send":
            message = store_message(self.user, conversation, content.get("ciphertext"), content.get("reply_to"))
            return {"message": MessageSerializer(message).data}
        message = self._message(conversation, content.get("message_id"))
        if kind == "react":
            reaction = set_reaction(self.user, conversation, message, content.get("ciphertext"))
            return {"reaction": ReactionSerializer(reaction).data}
        clear_reaction(self.user, conversation, message)
        return {}

    def _conversation(self, conversation_id) -> Conversation:
        if not isinstance(conversation_id, int):
            raise ValueError("conversation_id")
        return Conversation.objects.get(pk=conversation_id, participants=self.user)

    def _message(self, conversation, message_id) -> Message:
        if not isinstance(message_id, int):
            raise ValueError("message_id")
        return Message.objects.get(pk=message_id, conversation=conversation)

    async def _resume(self, request_id, content):
        after = content.get("after", 0)
        if not isinstance(after, int) or after < 0:
            await self.send_json({"type": "error", "id": request_id, "status": 400, "detail": "Bad request."})
            return
        missed = await database_sync_to_async(self._missed)(after)
        for message in missed:
            await self.send_json(_message_event(message))
        last_id = missed[-1].id if missed else after
        await self.send_json({"type": "ack", "id": request_id, "last_id": last_id, "count": len(missed)})

    def _missed(self, after):
        return list(
            Message.objects.filter(conversation__participants=self.user, id__gt=after)
            .select_related("sender")
            .order_by("id")[:RESUME_LIMIT]
        )

    async def _typing(self, content):
        conversation = await database_sync_to_async(self._conversation_or_none)(content.get("conversation_id"))
        if conversation is None:
            await self.send_json({"type": "error", "detail": "Not in this conversation."})
            return
        active = bool(content.get("active", True))
        await database_sync_to_async(set_typing)(conversation, self.user, active)
        await database_sync_to_async(notify_typing)(conversation, self.user, active)

    def _conversation_or_none(self, conversation_id):
        try:
            return self._conversation(conversation_id)
        except (ValueError, Conversation.DoesNotExist):
            return None

    # ---- Events pushed by realtime.py. Method names are the event "type" with dots as underscores ----

    async def chat_message(self, event):
        await self.send_json(_message_event(event))

    async def chat_typing(self, event):
        if event["user_id"] == self.user.pk:
            return  # Never echo a person's own typing back to them.
        await self.send_json(
            {
                "type": "typing",
                "conversation_id": event["conversation_id"],
                "user_id": event["user_id"],
                "name": event["name"],
                "active": event["active"],
            }
        )

    async def chat_conversation(self, event):
        await self.send_json({"type": "conversation", "conversation_id": event["conversation_id"]})

    async def chat_reaction(self, event):
        await self.send_json(
            {
                "type": "reaction",
                "conversation_id": event["conversation_id"],
                "message_id": event["message_id"],
                "user_id": event["user_id"],
                "reaction_id": event["reaction_id"],
                "ciphertext": event["ciphertext"],
                "removed": event["removed"],
            }
        )

    async def chat_keys_low(self, event):
        await self.send_json({"type": "keys_low"})

    async def chat_revoked(self, event):
        # The account was deleted or disabled after this socket opened. Close it with the same code as a refused handshake.
        await self.close(code=UNAUTHORIZED)


def _message_event(message):
    """The `message` event for a stored message. Accepts a Message or the event dict from realtime.py."""
    if isinstance(message, dict):
        return {"type": "message", **{k: message[k] for k in _MESSAGE_FIELDS}}
    return {
        "type": "message",
        "conversation_id": message.conversation_id,
        "message_id": message.id,
        "sender_id": message.sender_id,
        "ciphertext": message.ciphertext,
        "reply_to": message.reply_to_id,
        "created_at": message.created_at.isoformat(),
    }


_MESSAGE_FIELDS = ("conversation_id", "message_id", "sender_id", "ciphertext", "reply_to", "created_at")
