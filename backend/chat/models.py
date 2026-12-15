from django.conf import settings
from django.db import models


class Conversation(models.Model):
    """A 1:1 or group thread. Membership is the participants relation."""

    participants = models.ManyToManyField(settings.AUTH_USER_MODEL, related_name="conversations")
    is_group = models.BooleanField(default=False)
    title = models.CharField(max_length=120, blank=True)
    created_by = models.ForeignKey(
        settings.AUTH_USER_MODEL, on_delete=models.CASCADE, related_name="created_conversations"
    )
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        ordering = ["-created_at"]


class Message(models.Model):
    """
    The server stores only libsignal ciphertext (base64 envelope) and never
    reads it. `reply_to` links a reply to the message it answers.
    """

    conversation = models.ForeignKey(Conversation, on_delete=models.CASCADE, related_name="messages")
    sender = models.ForeignKey(settings.AUTH_USER_MODEL, on_delete=models.CASCADE, related_name="messages")
    ciphertext = models.TextField()
    reply_to = models.ForeignKey(
        "self", null=True, blank=True, on_delete=models.SET_NULL, related_name="replies"
    )
    created_at = models.DateTimeField(auto_now_add=True)

    class Meta:
        ordering = ["created_at", "id"]
        indexes = [models.Index(fields=["conversation", "created_at"])]
