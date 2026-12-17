from channels.db import database_sync_to_async
from channels.generic.websocket import AsyncJsonWebsocketConsumer

from .models import Conversation
from .realtime import notify_typing, set_typing, user_group

# Close code for "not signed in". Sent before accept, so the handshake is refused.
UNAUTHORIZED = 4401


class ChatConsumer(AsyncJsonWebsocketConsumer):
    """
    One socket per signed-in phone. The server pushes events to it (see realtime.py). The phone can
    send {"type": "typing", "conversation_id": n, "active": bool} and {"type": "ping"}.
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
        else:
            await self.send_json({"type": "error", "detail": "Unknown event."})

    async def _typing(self, content):
        conversation = await database_sync_to_async(self._conversation_for)(content.get("conversation_id"))
        if conversation is None:
            await self.send_json({"type": "error", "detail": "Not in this conversation."})
            return
        active = bool(content.get("active", True))
        await database_sync_to_async(set_typing)(conversation, self.user, active)
        await database_sync_to_async(notify_typing)(conversation, self.user, active)

    def _conversation_for(self, conversation_id):
        if not isinstance(conversation_id, int):
            return None
        return Conversation.objects.filter(pk=conversation_id, participants=self.user).first()

    # Handlers for events pushed by realtime.py. Method names are the event "type" with dots as underscores.

    async def chat_message(self, event):
        await self.send_json(
            {
                "type": "message",
                "conversation_id": event["conversation_id"],
                "message_id": event["message_id"],
                "sender_id": event["sender_id"],
                "ciphertext": event["ciphertext"],
                "reply_to": event["reply_to"],
                "created_at": event["created_at"],
            }
        )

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
            }
        )
