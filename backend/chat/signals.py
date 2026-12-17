"""
Closes an account's open WebSockets when the account is deleted or disabled. The socket checks sign-in
only at the handshake, so without this the phone keeps receiving until it reconnects.
"""

from django.contrib.auth import get_user_model
from django.db.models.signals import post_save, pre_delete
from django.dispatch import receiver

from .realtime import notify_revoked

User = get_user_model()


@receiver(pre_delete, sender=User)
def revoke_on_delete(sender, instance, **kwargs):
    notify_revoked(instance.pk)


@receiver(post_save, sender=User)
def revoke_when_disabled(sender, instance, **kwargs):
    if not instance.is_active:
        notify_revoked(instance.pk)
