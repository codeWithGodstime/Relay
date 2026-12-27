"""
The calls in progress: who is in each, its state, and the events a phone has not acked yet. Call setup is libsignal
ciphertext that is only relayed, never stored in the database or logged.

Everything is in memory, like the channel layer, so this needs a single process, and a restart forgets every call.
`calls` is read and changed only from the event loop. There are no locks, so state can change at every `await`.
"""

import asyncio
import logging
import time
from collections import defaultdict
from dataclasses import dataclass, field

from channels.db import database_sync_to_async
from channels.layers import get_channel_layer
from django.conf import settings
from django.utils import timezone

from .models import PushToken
from .push import PUSH_SECONDS, push_executor, send_call_push
from .realtime import user_group
from .services import record_missed_call

logger = logging.getLogger(__name__)

# The phone stops ringing after 45 s. This is the backup for a caller that vanished.
RING_SECONDS = 60
# How long an ended call is kept, so an `end` that was not acked can be sent again.
ENDED_KEEP_SECONDS = 60
MAX_CALL_SECONDS = 4 * 60 * 60
MAX_OFFERS_PER_MINUTE = 6
# Unacked events kept for one person in one call, to protect the server's memory. `end` does not count.
MAX_UNACKED_EVENTS = 100
# And the ciphertext characters those events may hold together.
MAX_UNACKED_CHARS = 500_000


@dataclass
class Call:
    id: str
    conversation: object
    caller: object
    callee: object
    state: str = "ringing"  # "ringing", "answered", "ended"
    started: float = field(default_factory=time.monotonic)
    next_seq: dict[int, int] = field(default_factory=lambda: defaultdict(lambda: 1))  # by user id
    unacked: dict[int, list[dict]] = field(default_factory=lambda: defaultdict(list))  # by user id
    timer: asyncio.Task | None = None

    @property
    def conversation_id(self) -> int:
        return self.conversation.pk

    @property
    def caller_id(self) -> int:
        return self.caller.pk

    @property
    def callee_id(self) -> int:
        return self.callee.pk

    def age_ms(self) -> int:
        return int((time.monotonic() - self.started) * 1000)


calls: dict[str, Call] = {}

# When each account's offers of the last minute were made (time.monotonic()), for MAX_OFFERS_PER_MINUTE.
offer_times: dict[int, list[float]] = {}

# The event loop holds tasks weakly, so the timers are kept here until they are done.
timer_tasks: set[asyncio.Task] = set()
# The wake_phone tasks, kept the same way.
push_tasks: set[asyncio.Task] = set()
# The write_safely tasks, kept the same way.
write_tasks: set[asyncio.Task] = set()
# Whether this process has said that Firebase is not set up.
push_warned = False


async def deliver(call: Call, user_id: int, event: dict) -> None:
    """
    Numbers one event for this person, keeps it until they ack it, and sends it to their sockets. `event` holds the
    kind and what goes with it. It is queued before the first await. The event is always "from" the other person in
    the call, also when the server made it.
    """
    sender = call.caller if user_id == call.callee_id else call.callee
    item = {
        **event,
        "type": "call",
        "call_id": call.id,
        "conversation_id": call.conversation_id,
        "seq": call.next_seq[user_id],
        "from_phone": sender.username,
        "from_name": sender.first_name,
    }
    call.next_seq[user_id] += 1
    call.unacked[user_id].append(item)
    await get_channel_layer().group_send(user_group(user_id), {**item, "type": "chat.call", "age_ms": call.age_ms()})


async def wake_phone(user_id: int) -> None:
    """
    Sends the push that wakes this person's app for a call. Runs as its own task, so the caller never waits for
    Firebase. The send runs on push_executor: the database thread and the default executor are shared by everyone.
    """
    global push_warned
    if not settings.FIREBASE_CREDENTIALS:
        if not push_warned:
            push_warned = True
            logger.warning("RELAY_FIREBASE_CREDENTIALS is not set, so calls only ring in an open app.")
        return
    deadline = time.monotonic() + PUSH_SECONDS
    try:
        rows = PushToken.objects.filter(user_id=user_id)
        token = await database_sync_to_async(rows.values_list("token", flat=True).first)()
        if not token:
            return
        loop = asyncio.get_running_loop()
        if not await loop.run_in_executor(push_executor, send_call_push, token, deadline):
            # Only if it is still the same: the phone may have uploaded a new token while Firebase was answering.
            await database_sync_to_async(rows.filter(token=token).update)(token="", updated_at=timezone.now())
    except Exception as exc:
        # No traceback: a database error can quote the token.
        logger.warning("Could not wake a phone for a call: %s", type(exc).__name__)


async def write_safely(write, *args) -> None:
    """
    A database write that nothing waits for, run as its own task. It has its own thread: Channels uses the shared
    database thread before it hands any event to a socket, so a slow write there would hold events back.
    """
    try:
        await database_sync_to_async(write, thread_sensitive=False)(*args)
    except Exception as exc:
        # No traceback: a database error can quote what was being written.
        logger.warning("Could not %s: %s", write.__name__.replace("_", " "), type(exc).__name__)


async def finish(call: Call, reason: str, by: int | None) -> None:
    """
    Ends a call, once. `by` is the person who ended it, who is not told; None means the server, which tells both.
    Everything still queued is dropped, so a phone that wakes late never rings.
    """
    if call.state == "ended":
        return
    missed = (
        call.state == "ringing"
        and reason not in ("declined", "unreadable", "joined")
        and (by != call.callee_id or reason in ("busy", "blocked"))
    )
    call.state = "ended"
    # A timer that is ending its own call must be left to finish.
    if call.timer is not None and call.timer is not asyncio.current_task():
        call.timer.cancel()
    call.unacked.clear()
    asyncio.get_running_loop().call_later(ENDED_KEEP_SECONDS, calls.pop, call.id, None)
    for user_id in (call.caller_id, call.callee_id):
        if user_id != by:
            await deliver(call, user_id, {"kind": "end", "reason": reason})
    # Not awaited: a new offer is not delivered until the caller's previous call has finished.
    if missed:
        task = asyncio.create_task(write_safely(record_missed_call, call.caller, call.conversation, call.callee_id))
        write_tasks.add(task)
        task.add_done_callback(write_tasks.discard)


async def expire(call: Call, seconds: float) -> None:
    await asyncio.sleep(seconds)
    await finish(call, "ended", None)


def start_timer(call: Call) -> None:
    """The limit on the state the call is in now: ringing, or answered. Replaces the earlier one."""
    if call.timer is not None:
        call.timer.cancel()
    seconds = RING_SECONDS if call.state == "ringing" else MAX_CALL_SECONDS
    call.timer = asyncio.create_task(expire(call, seconds))
    timer_tasks.add(call.timer)
    call.timer.add_done_callback(timer_tasks.discard)


def pending_calls(user_id: int) -> list[dict]:
    """The events this person has not acked, with each call's age now."""
    return [
        {**item, "age_ms": call.age_ms()} for call in calls.values() for item in call.unacked.get(user_id, [])
    ]


def ack_call(user_id: int, call_id: str, seq: int) -> None:
    call = calls.get(call_id)
    if call is not None and user_id in call.unacked:
        call.unacked[user_id] = [item for item in call.unacked[user_id] if item["seq"] != seq]
