from django.conf import settings
from django.db import models


class Conversation(models.Model):
    """A 1:1 or group thread. Membership is the participants relation."""

    participants = models.ManyToManyField(settings.AUTH_USER_MODEL, related_name="conversations")
    is_group = models.BooleanField(default=False)
    title = models.CharField(max_length=120, blank=True)
    created_by = models.ForeignKey(
        settings.AUTH_USER_MODEL,
        null=True,
        blank=True,
        on_delete=models.SET_NULL,
        related_name="created_conversations",
    )
    # True once the first message is stored. A new empty chat is visible only to its creator until then.
    has_messages = models.BooleanField(default=False)
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        ordering = ["-created_at"]


class Profile(models.Model):
    """
    What the server keeps about an account besides its sign-in. Made for every user by a signal (see signals.py).
    `phone_hash` lets a phone look for its contacts without uploading their numbers (see phone.hash_phone).
    `last_seen_at` is when the app was last open in front; null when it never was.
    """

    user = models.OneToOneField(settings.AUTH_USER_MODEL, on_delete=models.CASCADE, related_name="profile")
    phone_hash = models.CharField(max_length=64, db_index=True)
    last_seen_at = models.DateTimeField(null=True, blank=True)

    def __str__(self):
        return str(self.user)


class PushToken(models.Model):
    """
    The Firebase token of the phone signed in to this account, used to wake it for a call. The row itself means
    this app supports calls. A blank token means it does, but the phone has no push token right now.
    """

    user = models.OneToOneField(settings.AUTH_USER_MODEL, on_delete=models.CASCADE, related_name="push_token")
    token = models.CharField(max_length=512, blank=True)
    updated_at = models.DateTimeField(auto_now=True)


class Device(models.Model):
    """
    A phone model an account has used. Stored per account, one row per model name,
    so re-registering the same model only refreshes `last_seen_at`.
    """

    user = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.CASCADE, related_name="devices")
    model = models.CharField(max_length=120)
    created_at = models.DateTimeField(auto_now_add=True)
    last_seen_at = models.DateTimeField(auto_now=True)

    class Meta:
        ordering = ["-last_seen_at", "id"]
        constraints = [models.UniqueConstraint(fields=["user", "model"], name="unique_device_model_per_user")]

    def __str__(self):
        return f"{self.user} - {self.model}"


class Contact(models.Model):
    """A saved contact: `owner` has added `contact`, a registered Relay account, by phone number."""

    owner = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.CASCADE, related_name="contacts")
    contact = models.ForeignKey(
        settings.AUTH_USER_MODEL, on_delete=models.CASCADE, related_name="saved_by"
    )
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        ordering = ["created_at", "id"]
        constraints = [models.UniqueConstraint(fields=["owner", "contact"], name="unique_contact_per_owner")]

    def __str__(self):
        return f"{self.owner} -> {self.contact}"


class Message(models.Model):
    """
    The server stores only libsignal ciphertext (base64 envelope) and never reads it. The row lives only
    until every recipient has acked it (see MessageDelivery); then it is deleted. `reply_to` is a plain id,
    so deleting the message a reply answers does not change the reply.
    """

    conversation = models.ForeignKey(Conversation, on_delete=models.CASCADE, related_name="messages")
    sender = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.CASCADE, related_name="messages")
    ciphertext = models.TextField()
    # "message" is a text from a person. "key_changed" is an event with no ciphertext: a participant's identity key
    # changed. Both people get it in the thread. "missed_call" is an event with no ciphertext: a call rang out
    # unanswered. Only the callee gets it.
    kind = models.CharField(max_length=16, default="message")
    reply_to = models.BigIntegerField(null=True, blank=True)
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        ordering = ["created_at", "id"]
        indexes = [models.Index(fields=["conversation", "created_at"])]


class MessageDelivery(models.Model):
    """
    One recipient who has not acked this message yet. Acked rows are deleted; a message with none left is deleted.
    `needs_resend` is set when the recipient's phone could not decrypt it (it was encrypted for an earlier phone).
    The message then waits until the sender's phone encrypts it again. `resends` counts those requests.
    """

    message = models.ForeignKey(Message, on_delete=models.CASCADE, related_name="deliveries")
    recipient = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.CASCADE, related_name="message_deliveries")
    needs_resend = models.BooleanField(default=False)
    resends = models.PositiveSmallIntegerField(default=0)

    class Meta:
        ordering = ["id"]
        constraints = [models.UniqueConstraint(fields=["message", "recipient"], name="unique_delivery_per_recipient")]


class ReactionDelivery(models.Model):
    """
    One reaction change owed to the other person in a 1:1 chat, not yet acked. `ciphertext` is the emoji,
    encrypted with the same libsignal session as the message; empty when the reaction was removed.
    `message_id` is a plain id, so a reaction does not vanish with its message.
    """

    recipient = models.ForeignKey(
        settings.AUTH_USER_MODEL, on_delete=models.CASCADE, related_name="reaction_deliveries"
    )
    message_id = models.BigIntegerField()
    user = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.CASCADE, related_name="+")
    conversation = models.ForeignKey(Conversation, on_delete=models.CASCADE, related_name="+")
    ciphertext = models.TextField(blank=True)
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        ordering = ["id"]


class IdentityChange(models.Model):
    """
    "The keys of `user` changed", owed to `recipient` until their phone has dropped the old session and fetched the
    new keys. Kept here so a phone that was offline still gets it. Only the newest change matters, so there is one row
    per pair. A newer change replaces the row, with a new id: a late ack of the older one then removes nothing.
    """

    recipient = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.CASCADE, related_name="identity_changes")
    user = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.CASCADE, related_name="+")
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        ordering = ["id"]
        constraints = [models.UniqueConstraint(fields=["recipient", "user"], name="unique_identity_change_per_pair")]


class PhoneVerification(models.Model):
    """
    A one-time code sent to a number during signup. Only a hash of the code is stored.
    A code is used once, expires after a few minutes, and locks after too many wrong tries.
    """

    phone = models.CharField(max_length=14)
    code_hash = models.CharField(max_length=64)
    attempts = models.PositiveSmallIntegerField(default=0)
    consumed = models.BooleanField(default=False)
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        ordering = ["-created_at", "-id"]
        indexes = [models.Index(fields=["phone", "created_at"])]


class SignalIdentity(models.Model):
    """
    The public half of one account's libsignal keys. The private keys stay on the phone.
    `identity_key` is the long-term key. `signed_prekey` and `kyber_prekey` are signed by it, so a
    peer can check they came from this account. Values are base64 of the libsignal serialization.
    """

    user = models.OneToOneField(
        settings.AUTH_USER_MODEL, on_delete=models.CASCADE, related_name="signal_identity"
    )
    registration_id = models.PositiveIntegerField()
    identity_key = models.CharField(max_length=64)
    signed_prekey_id = models.PositiveIntegerField()
    signed_prekey = models.CharField(max_length=64)
    signed_prekey_signature = models.CharField(max_length=128)
    kyber_prekey_id = models.PositiveIntegerField()
    kyber_prekey = models.TextField()
    kyber_prekey_signature = models.CharField(max_length=128)
    updated_at = models.DateTimeField(auto_now=True)


class OneTimePreKey(models.Model):
    """
    A single-use EC pre-key. A peer who starts a session takes one (and it is deleted), which gives
    that session forward secrecy. When none are left, peers can still start a session without one.
    """

    user = models.ForeignKey(
        settings.AUTH_USER_MODEL, on_delete=models.CASCADE, related_name="one_time_prekeys"
    )
    key_id = models.PositiveIntegerField()
    public_key = models.CharField(max_length=64)
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        ordering = ["id"]
        constraints = [models.UniqueConstraint(fields=["user", "key_id"], name="unique_prekey_per_user")]


class TypingState(models.Model):
    """Last time `user` typed in `conversation`. Rows older than a few seconds mean "not typing"."""

    conversation = models.ForeignKey(Conversation, on_delete=models.CASCADE, related_name="typing_states")
    user = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.CASCADE, related_name="typing_states")
    updated_at = models.DateTimeField(auto_now=True)

    class Meta:
        constraints = [models.UniqueConstraint(fields=["conversation", "user"], name="unique_typing_per_user")]
