from django.contrib import admin

from .models import Conversation, Device, Message, OneTimePreKey, SignalIdentity

admin.site.register(Conversation)
admin.site.register(Message)


def shorten(value: str, length: int = 16) -> str:
    return f"{value[:length]}..." if value and len(value) > length else value


@admin.register(Device)
class DeviceAdmin(admin.ModelAdmin):
    list_display = ["user", "model", "created_at", "last_seen_at"]
    list_filter = ["model"]
    search_fields = ["user__phone", "model"]
    readonly_fields = ["user", "model", "created_at", "last_seen_at"]

    def has_add_permission(self, request):
        return False  # Devices are recorded by the phone itself (POST /api/devices/).


@admin.register(SignalIdentity)
class SignalIdentityAdmin(admin.ModelAdmin):
    """Public keys only. The private halves never reach the server, so there is nothing secret to show here."""

    list_display = ["user", "registration_id", "identity_key_short", "signed_prekey_id", "kyber_prekey_id", "updated_at"]
    search_fields = ["user__phone"]
    readonly_fields = [
        "user",
        "registration_id",
        "identity_key",
        "signed_prekey_id",
        "signed_prekey",
        "signed_prekey_signature",
        "kyber_prekey_id",
        "kyber_prekey",
        "kyber_prekey_signature",
        "updated_at",
    ]

    def has_add_permission(self, request):
        return False  # Uploaded by the phone (PUT /api/keys/identity/).

    @admin.display(description="identity key")
    def identity_key_short(self, obj):
        return shorten(obj.identity_key)


@admin.register(OneTimePreKey)
class OneTimePreKeyAdmin(admin.ModelAdmin):
    """Public one-time pre-keys. Each row is deleted when a peer uses it to start a session."""

    list_display = ["user", "key_id", "public_key_short", "created_at"]
    search_fields = ["user__phone"]
    list_filter = ["user"]
    readonly_fields = ["user", "key_id", "public_key", "created_at"]

    def has_add_permission(self, request):
        return False  # Uploaded by the phone (POST /api/keys/prekeys/).

    @admin.display(description="public key")
    def public_key_short(self, obj):
        return shorten(obj.public_key)
