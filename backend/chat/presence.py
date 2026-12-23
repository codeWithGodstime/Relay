"""
Who is online. An account is online while its app is open in front on a phone with a live socket. The phone reports
"active" when the app comes to the front and leaves it; a closed socket counts as leaving.

The open sockets are kept in memory, like the channel layer, so this needs a single process (see CHANNEL_LAYERS). A
restart closes every socket, so nobody is left online by mistake. Only `last_seen_at` is stored.

Only people who share a one-to-one chat with messages see each other's presence.
"""

from django.contrib.auth import get_user_model
from django.utils import timezone

from .models import Conversation, Profile
from .realtime import notify_presence

# User id -> channel names of its sockets with the app in front. Changed only from the event loop (the consumer).
active_sockets: dict[int, set[str]] = {}


def presence_event(user) -> dict:
    last_seen = user.profile.last_seen_at
    return {
        "type": "presence",
        "phone": user.username,
        "online": user.pk in active_sockets,
        "last_seen_at": last_seen.isoformat() if last_seen else None,
    }


def presence_peers(user):
    """The accounts that see this one's presence, and whose presence it sees."""
    chats = Conversation.objects.filter(participants=user, is_group=False, has_messages=True)
    return get_user_model().objects.filter(conversations__in=chats).exclude(pk=user.pk).distinct()


def record_presence(user) -> None:
    """The account just came online or went offline: stores the time and tells its peers."""
    Profile.objects.filter(user=user).update(last_seen_at=timezone.now())
    # Read fresh: the account may have been deleted while its socket was open.
    current = get_user_model().objects.select_related("profile").filter(pk=user.pk).first()
    if current is not None:
        notify_presence(list(presence_peers(current).values_list("pk", flat=True)), presence_event(current))


def peers_presence(user) -> list[dict]:
    """Everyone's presence this account may see, for a phone that just came to the front."""
    return [presence_event(peer) for peer in presence_peers(user).select_related("profile")]


def introduce(conversation: Conversation) -> None:
    """The first message of a one-to-one chat was stored: from now on the two people see each other's presence."""
    people = list(conversation.participants.select_related("profile"))
    for person in people:
        notify_presence([other.pk for other in people if other.pk != person.pk], presence_event(person))
