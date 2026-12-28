import asyncio
import time
import uuid

from channels.db import database_sync_to_async
from channels.generic.websocket import AsyncJsonWebsocketConsumer
from django.db import transaction

from .calls import (
    MAX_OFFERS_PER_MINUTE,
    MAX_UNACKED_CHARS,
    MAX_UNACKED_EVENTS,
    Call,
    ack_call,
    calls,
    deliver,
    finish,
    offer_times,
    pending_calls,
    push_tasks,
    start_timer,
    wake_phone,
    write_safely,
    write_tasks,
)
from .models import Conversation, IdentityChange, MessageDelivery, PushToken
from .presence import active_sockets, peers_presence, record_presence
from .realtime import (
    identity_event,
    notify_message,
    notify_resend,
    notify_typing,
    resend_event,
    set_typing,
    user_group,
)
from .services import (
    MAX_RESENDS,
    ServiceError,
    ack_deliveries,
    ack_identity_change,
    check_recipient_key,
    clear_reaction,
    pending_for,
    send_message,
    set_reaction,
    show_chat,
)

# Close code for "not signed in". Sent before accept, so the handshake is refused.
UNAUTHORIZED = 4401

# The kinds of a "call" request. The encrypted ones carry ciphertext; "end" carries a reason in the clear.
CALL_KINDS = ("offer", "ringing", "answer", "ice", "update", "end")
ENCRYPTED_CALL_KINDS = ("offer", "answer", "ice", "update")
END_REASONS = ("ended", "declined", "busy", "unreadable", "blocked", "joined")


class ChatConsumer(AsyncJsonWebsocketConsumer):
    """
    One socket per signed-in phone. It carries everything live in both directions:

    Phone -> server requests, each with an "id" the server answers with "ack" or "error":
      send     {conversation_id, ciphertext, reply_to?, client_id?, recipient_identity_key?}
               -> ack with the saved message. Error 409 when recipient_identity_key is no longer the other
                  person's key: fetch the new one and send again (react and resend do the same). A repeat with the same client_id (the phone lost the
                  answer) gets the same message back and stores nothing new.
      react    {conversation_id, message_id, ciphertext, recipient_identity_key?}  -> ack
      unreact  {conversation_id, message_id}                  -> ack
      retry    {conversation_id, message_id}  this phone cannot decrypt the message: ask its sender to
               encrypt it again -> ack with "accepted" (false: give up on it)
      resend   {conversation_id, message_id, ciphertext, recipient_identity_key?}  the sender's answer to a
               "resend" event. An empty ciphertext means it no longer has the message -> ack
      resume   {}  the key changes this phone has not handled yet, then every pending delivery (no limit), oldest
               first, then the resend requests for messages this account sent, then the call events it has not acked,
               then ack with the count of everything sent
      identity_ack {change_id}  this phone dropped its old session with that contact and has their new keys -> ack
      ack      {ids}  deliveries this phone has stored; the server deletes them -> ack
      call     {conversation_id, call_id, kind, ciphertext?, recipient_identity_key?, reason?}  one step of a
               one-to-one voice call, relayed to the other person -> ack. call_id is a UUID the caller's phone made.
               kind: offer (caller), ringing and answer (called phone), ice, update and end (both). offer, answer,
               ice and update need ciphertext; end needs a reason: ended, declined, busy, unreadable, blocked or
               joined. A repeated offer or answer is acked and does nothing, and so is an end of an ended call.
               A new offer ends the caller's previous call. Errors: 400 bad fields, 404 unknown call or not in it,
               409 key changed, 410 contact gone, 426 the other app has no calls, 429 too many.
      call_ack {call_id, seq}  this phone has handled that call event -> ack
    Phone -> server, no answer: {"type": "typing", ...}, {"type": "ping"} and {"type": "presence", "active": bool}:
    the app came to the front or left it. Going active is followed by one presence event per person it chats with.

    Server -> phone events: message, reaction (each with a delivery_id to ack), typing, conversation,
    resend, keys_low, identity (a contact's key changed; stored until identity_ack), presence, and revoked (then
    closed), and call {call_id, conversation_id, kind, seq, from_phone, from_name, age_ms, ciphertext?, reason?}:
    age_ms is how old the call is, so a late phone rings only for the time left. Each is answered with call_ack.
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
            await self.set_active(False)

    async def set_active(self, active: bool):
        """Records whether the app is in front on this socket. The account is online while any of its sockets is."""
        was_online = self.user.pk in active_sockets
        sockets = active_sockets.setdefault(self.user.pk, set())
        if active:
            sockets.add(self.channel_name)
        else:
            sockets.discard(self.channel_name)
        if not sockets:
            del active_sockets[self.user.pk]
        if was_online != bool(sockets):
            await database_sync_to_async(record_presence)(self.user)

    async def receive_json(self, content, **kwargs):
        kind = content.get("type")
        request_id = content.get("id")

        if kind == "ping":
            await self.send_json({"type": "pong"})
            return

        if kind == "typing":
            try:
                conversation = await database_sync_to_async(self.get_conversation)(content.get("conversation_id"))
            except (ValueError, Conversation.DoesNotExist):
                await self.send_json({"type": "error", "detail": "Not in this conversation."})
                return
            active = bool(content.get("active", True))
            await database_sync_to_async(set_typing)(conversation, self.user, active)
            await database_sync_to_async(notify_typing)(conversation, self.user, active)
            return

        if kind == "presence":
            active = bool(content.get("active"))
            await self.set_active(active)
            if active:
                for item in await database_sync_to_async(peers_presence)(self.user):
                    await self.send_json(item)
            return

        if kind not in ("send", "react", "unreact", "retry", "resend", "resume", "ack", "identity_ack", "call", "call_ack"):
            await self.send_json({"type": "error", "detail": "Unknown event."})
            return

        try:
            if kind == "resume":
                pending = await database_sync_to_async(self.write_to_db)(kind, content)
                for item in pending["items"]:
                    await self.send_json(item)
                # Read here, on the event loop, after the messages, so each call's state and age are current.
                waiting = pending_calls(self.user.pk)
                for item in waiting:
                    await self.send_json(item)
                await self.send_json({"type": "ack", "id": request_id, "count": len(pending["items"]) + len(waiting)})
            elif kind == "ack":
                ids = content.get("ids")
                if not isinstance(ids, list) or not all(isinstance(i, int) for i in ids) or len(ids) > 500:
                    raise ValueError("ids")
                await database_sync_to_async(ack_deliveries)(self.user, ids)
                await self.send_json({"type": "ack", "id": request_id})
            elif kind in ("call", "call_ack"):
                call_id = content.get("call_id")
                # Only the usual 36 character form. It is passed on as sent: the phone compares it with the encrypted copy.
                if not isinstance(call_id, str) or str(uuid.UUID(call_id)) != call_id.lower():
                    raise ValueError("call_id")
                if kind == "call_ack":
                    seq = content.get("seq")
                    if isinstance(seq, bool) or not isinstance(seq, int):
                        raise ValueError("seq")
                    ack_call(self.user.pk, call_id, seq)
                    await self.send_json({"type": "ack", "id": request_id})
                    return
                call_kind = content.get("kind")
                conversation_id = content.get("conversation_id")
                ciphertext = content.get("ciphertext")
                reason = content.get("reason")
                if call_kind not in CALL_KINDS:
                    raise ValueError("kind")
                if isinstance(conversation_id, bool) or not isinstance(conversation_id, int):
                    raise ValueError("conversation_id")
                if reason not in (END_REASONS if call_kind == "end" else (None,)):
                    raise ValueError("reason")
                if call_kind in ENCRYPTED_CALL_KINDS:
                    if not isinstance(ciphertext, str) or not 0 < len(ciphertext) <= 64_000:
                        raise ValueError("ciphertext")
                elif ciphertext is not None:
                    raise ValueError("ciphertext")

                # The call can change at every await, so it is looked up and checked again after each one.
                call = calls.get(call_id)
                if call_kind == "offer":
                    if call is None:
                        checked = await database_sync_to_async(self.write_to_db)(kind, content)
                        call = calls.get(call_id)
                    if call is not None:
                        if call.caller_id != self.user.pk:
                            raise ServiceError("Not found.", status=404)
                    else:
                        # Only offers that got this far count, so sending again after a 409 is not punished.
                        now = time.monotonic()
                        # Forget accounts with no offer in the last minute, so this does not grow without limit.
                        for user_id, times in list(offer_times.items()):
                            if now - times[-1] >= 60:
                                del offer_times[user_id]
                        recent = [t for t in offer_times.get(self.user.pk, []) if now - t < 60]
                        if len(recent) >= MAX_OFFERS_PER_MINUTE:
                            raise ServiceError("Too many calls. Wait a minute.", status=429)
                        offer_times[self.user.pk] = recent + [now]
                        call = Call(call_id, checked["conversation"], self.user, checked["callee"])
                        calls[call_id] = call
                        start_timer(call)
                        previous = [c for c in calls.values() if c.caller_id == self.user.pk and c is not call]
                        for old in previous:
                            await finish(old, "ended", self.user.pk)
                        if call.state != "ended":
                            await deliver(call, call.callee_id, {"kind": "offer", "ciphertext": ciphertext})
                            # Also when a socket is open: Android can freeze an app without closing its socket.
                            push = asyncio.create_task(wake_phone(call.callee_id))
                            push_tasks.add(push)
                            push.add_done_callback(push_tasks.discard)
                            if not call.conversation.has_messages:
                                # A first call in a new chat: the called person must see the chat.
                                task = asyncio.create_task(write_safely(show_chat, call.conversation))
                                write_tasks.add(task)
                                task.add_done_callback(write_tasks.discard)
                else:
                    if (
                        call is None
                        or self.user.pk not in (call.caller_id, call.callee_id)
                        or call.conversation_id != conversation_id
                    ):
                        raise ServiceError("Not found.", status=404)
                    if call_kind in ("ringing", "answer") and self.user.pk != call.callee_id:
                        raise ValueError("kind")
                    repeated = call_kind == "answer" and call.state == "answered"
                    if call_kind in ENCRYPTED_CALL_KINDS and call.state != "ended" and not repeated:
                        await database_sync_to_async(self.write_to_db)(kind, content)
                        if calls.get(call_id) is not call:
                            raise ServiceError("Not found.", status=404)
                    if call.state == "ended":
                        if call_kind != "end":
                            raise ServiceError("Not found.", status=404)
                    elif call_kind == "end":
                        await finish(call, reason, self.user.pk)
                    elif call_kind != "answer" or call.state == "ringing":
                        other = call.callee_id if self.user.pk == call.caller_id else call.caller_id
                        waiting = call.unacked.get(other, [])
                        characters = sum(len(item.get("ciphertext", "")) for item in waiting) + len(ciphertext or "")
                        if len(waiting) >= MAX_UNACKED_EVENTS or characters > MAX_UNACKED_CHARS:
                            raise ServiceError("Too many call events are waiting.", status=429)
                        if call_kind == "answer":
                            call.state = "answered"
                            start_timer(call)
                        event = {"kind": call_kind}
                        if ciphertext is not None:
                            event["ciphertext"] = ciphertext
                        await deliver(call, other, event)
                await self.send_json({"type": "ack", "id": request_id})
            else:
                body = await database_sync_to_async(self.write_to_db)(kind, content)
                await self.send_json({"type": "ack", "id": request_id, **body})
        except ServiceError as exc:
            await self.send_json({"type": "error", "id": request_id, "status": exc.status, "detail": exc.detail})
        except Conversation.DoesNotExist:
            await self.send_json({"type": "error", "id": request_id, "status": 404, "detail": "Not found."})
        except (TypeError, ValueError):
            await self.send_json({"type": "error", "id": request_id, "status": 400, "detail": "Bad request."})

    def write_to_db(self, kind, content):
        """Database work for every request except ack. Runs in a worker thread."""
        if kind == "resume":
            requests = MessageDelivery.objects.filter(message__sender=self.user, needs_resend=True)
            requests = requests.select_related("message", "recipient")
            # Key changes go first: the old session must be gone before a message made with the new keys is opened.
            changes = IdentityChange.objects.filter(recipient=self.user).select_related("user")
            return {
                "items": [identity_event(c) for c in changes]
                + pending_for(self.user, None)
                + [resend_event(d) for d in requests]
            }
        if kind == "identity_ack":
            ack_identity_change(self.user, content.get("change_id"))
            return {}
        conversation = self.get_conversation(content.get("conversation_id"))
        if kind == "call":
            identity_key = content.get("recipient_identity_key")
            if content["kind"] != "offer":
                check_recipient_key(self.user, conversation, identity_key)
                return {}
            if conversation.is_group:
                raise ServiceError("Calls are only available in one-to-one chats.")
            callee = conversation.participants.exclude(pk=self.user.pk).first()
            if callee is None:
                raise ServiceError("This contact is no longer on Relay.", status=410)
            if not PushToken.objects.filter(user=callee).exists():
                raise ServiceError("This contact needs to update Relay to receive calls.", status=426)
            check_recipient_key(self.user, conversation, identity_key)
            return {"conversation": conversation, "callee": callee}
        if kind == "send":
            message = send_message(
                self.user,
                conversation,
                content.get("ciphertext"),
                content.get("reply_to"),
                content.get("client_id"),
                content.get("recipient_identity_key"),
            )
            return {"message": message}
        # The message may already be gone (acked and deleted); the service checks it if it still exists.
        message_id = content.get("message_id")
        if kind == "react":
            set_reaction(
                self.user,
                conversation,
                message_id,
                content.get("ciphertext"),
                content.get("recipient_identity_key"),
            )
        elif kind in ("retry", "resend"):
            if conversation.is_group or isinstance(message_id, bool) or not isinstance(message_id, int):
                raise ValueError("message_id")
            deliveries = MessageDelivery.objects.filter(
                message_id=message_id, message__conversation=conversation
            ).select_related("message", "message__sender", "recipient")
            if kind == "retry":
                delivery = deliveries.filter(recipient=self.user).first()
                if delivery is None or (delivery.resends >= MAX_RESENDS and not delivery.needs_resend):
                    return {"accepted": False}
                if not delivery.needs_resend:
                    delivery.needs_resend = True
                    delivery.resends += 1
                    delivery.save(update_fields=["needs_resend", "resends"])
                    notify_resend(delivery)
                return {"accepted": True}
            delivery = deliveries.filter(message__sender=self.user, needs_resend=True).first()
            if delivery is None:
                return {}  # Already answered, or the recipient is gone.
            ciphertext = content.get("ciphertext")
            if not isinstance(ciphertext, str) or len(ciphertext) > 64_000:
                raise ServiceError("ciphertext is required.")
            message = delivery.message
            if ciphertext:
                check_recipient_key(self.user, conversation, content.get("recipient_identity_key"))
                message.ciphertext = ciphertext
            else:
                # Delivered as it was. The recipient's next retry is refused, so it stops waiting.
                delivery.resends = MAX_RESENDS
            delivery.needs_resend = False
            with transaction.atomic():
                message.save(update_fields=["ciphertext"])
                delivery.save(update_fields=["needs_resend", "resends"])
            notify_message(message)
        else:
            clear_reaction(self.user, conversation, message_id)
        return {}

    def get_conversation(self, conversation_id) -> Conversation:
        if not isinstance(conversation_id, int):
            raise ValueError("conversation_id")
        return Conversation.objects.get(pk=conversation_id, participants=self.user)

    # ---- Events pushed by realtime.py. Method names are the event "type" with dots as underscores ----

    async def chat_message(self, event):
        await self.send_json({**event, "type": "message"})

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
        await self.send_json({**event, "type": "reaction"})

    async def chat_resend(self, event):
        await self.send_json({**event, "type": "resend"})

    async def chat_identity(self, event):
        await self.send_json({**event, "type": "identity"})

    async def chat_presence(self, event):
        await self.send_json({**event, "type": "presence"})

    async def chat_call(self, event):
        await self.send_json({**event, "type": "call"})

    async def chat_keys_low(self, event):
        await self.send_json({"type": "keys_low"})

    async def chat_revoked(self, event):
        # The account was deleted, disabled or moved to another phone after this socket opened. Close it with the same code as a refused handshake.
        # Left first, so nothing more is queued for this socket to be handled after it closed.
        await self.channel_layer.group_discard(self.group, self.channel_name)
        for call in [c for c in calls.values() if self.user.pk in (c.caller_id, c.callee_id)]:
            await finish(call, "ended", None)
        # This socket is out of the group, so the `end` events made above are sent here.
        for item in pending_calls(self.user.pk):
            await self.send_json(item)
        await self.close(code=UNAUTHORIZED)
