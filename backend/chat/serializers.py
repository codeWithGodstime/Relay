from django.contrib.auth import get_user_model
from django.db import transaction
from rest_framework import serializers

from .keys import (
    EC_PUBLIC_KEY_LEN,
    KYBER_PUBLIC_KEY_LEN,
    MAX_REGISTRATION_ID,
    MAX_UPLOAD_BATCH,
    SIGNATURE_LEN,
    decode_b64,
)
from .models import Contact, Conversation, Device, Message, OneTimePreKey, PushToken, SignalIdentity
from .otp import phone_from_token
from .phone import normalize_ng_phone

User = get_user_model()


class DeviceModelField(serializers.CharField):
    """A phone model name such as 'Samsung SM-A546E'. Trimmed, non-blank, max 120 chars."""

    def __init__(self, **kwargs):
        kwargs.setdefault("max_length", 120)
        super().__init__(**kwargs)

    def to_internal_value(self, data):
        value = super().to_internal_value(data).strip()
        if not value:
            raise serializers.ValidationError("This field may not be blank.")
        return value


class DeviceSerializer(serializers.ModelSerializer):
    model = DeviceModelField()

    class Meta:
        model = Device
        fields = ["id", "model", "created_at", "last_seen_at"]
        read_only_fields = ["id", "created_at", "last_seen_at"]


class OtpRequestSerializer(serializers.Serializer):
    phone = serializers.CharField()

    def validate_phone(self, value):
        try:
            phone = normalize_ng_phone(value)
        except ValueError as exc:
            raise serializers.ValidationError(str(exc))
        return phone


class OtpVerifySerializer(serializers.Serializer):
    phone = serializers.CharField()
    code = serializers.RegexField(r"^\d{6}$", error_messages={"invalid": "Enter the 6-digit code."})

    def validate_phone(self, value):
        try:
            return normalize_ng_phone(value)
        except ValueError as exc:
            raise serializers.ValidationError(str(exc))


class RegisterSerializer(serializers.Serializer):
    phone = serializers.CharField()
    name = serializers.CharField(max_length=150)
    password = serializers.CharField(write_only=True, min_length=8)
    device_model = DeviceModelField(required=False)
    verification_token = serializers.CharField(write_only=True)

    def validate_phone(self, value):
        try:
            phone = normalize_ng_phone(value)
        except ValueError as exc:
            raise serializers.ValidationError(str(exc))
        return phone

    def validate(self, attrs):
        if phone_from_token(attrs["verification_token"]) != attrs["phone"]:
            raise serializers.ValidationError({"verification_token": "Verify your number first."})
        return attrs

    @transaction.atomic
    def create(self, validated):
        user = User.objects.filter(username=validated["phone"]).first()
        if user is None:
            user = User.objects.create_user(
                username=validated["phone"],
                password=validated["password"],
                first_name=validated["name"],
            )
        else:
            # The same person on a new phone (the code proved the number). The account, its chats and its contacts
            # stay. The new password signs the old phone out. The old phone's keys go, so nobody encrypts for it.
            # Admin rights are never handed over by a text message.
            user.first_name = validated["name"]
            user.is_staff = False
            user.is_superuser = False
            user.set_password(validated["password"])
            user.save()
            SignalIdentity.objects.filter(user=user).delete()
            OneTimePreKey.objects.filter(user=user).delete()
            PushToken.objects.filter(user=user).delete()  # the old phone must not be woken for calls
        if validated.get("device_model"):
            Device.objects.create(user=user, model=validated["device_model"])
        return user


class UserSerializer(serializers.ModelSerializer):
    phone = serializers.CharField(source="username")
    name = serializers.CharField(source="first_name")

    class Meta:
        model = User
        fields = ["id", "phone", "name"]


class ContactSerializer(serializers.ModelSerializer):
    """Output shape for a contact: the saved account's phone and display name."""

    phone = serializers.CharField(source="contact.username", read_only=True)
    name = serializers.CharField(source="contact.first_name", read_only=True)

    class Meta:
        model = Contact
        fields = ["id", "phone", "name"]
        read_only_fields = ["id", "phone", "name"]


class ContactCreateSerializer(serializers.Serializer):
    """Input for adding a contact. Any accepted phone format; stored and matched in +234 form."""

    phone = serializers.CharField()

    def validate_phone(self, value):
        try:
            return normalize_ng_phone(value)
        except ValueError as exc:
            raise serializers.ValidationError(str(exc))


class ContactSyncSerializer(serializers.Serializer):
    """Input for matching the phone's address book: SHA-256 hashes of the numbers (see phone.hash_phone)."""

    hashes = serializers.ListField(child=serializers.RegexField(r"^[0-9a-f]{64}$"), max_length=1000)


class ConversationSerializer(serializers.ModelSerializer):
    participants = UserSerializer(many=True, read_only=True)

    class Meta:
        model = Conversation
        fields = ["id", "is_group", "title", "participants", "created_at"]
        read_only_fields = ["id", "created_at"]


class StartConversationSerializer(serializers.Serializer):
    phones = serializers.ListField(child=serializers.CharField(), min_length=1, max_length=50)
    title = serializers.CharField(max_length=120, required=False, allow_blank=True)

    def validate_phones(self, values):
        normalized = []
        for raw in values:
            try:
                normalized.append(normalize_ng_phone(raw))
            except ValueError as exc:
                raise serializers.ValidationError(str(exc))
        return list(dict.fromkeys(normalized))

    def validate(self, attrs):
        request_user = self.context["request"].user
        attrs["users"] = list(User.objects.filter(username__in=attrs["phones"]))
        found = {u.username for u in attrs["users"]}
        missing = [p for p in attrs["phones"] if p not in found and p != request_user.username]
        if missing:
            raise serializers.ValidationError({"phones": f"Not on Relay: {', '.join(missing)}"})
        return attrs


class DeliveryAckSerializer(serializers.Serializer):
    """Ids of deliveries this phone has stored."""

    ids = serializers.ListField(child=serializers.IntegerField(), max_length=500, allow_empty=False)


class PushTokenSerializer(serializers.Serializer):
    """Input for `push-token/`: this phone's push token. Blank when the phone has none right now."""

    token = serializers.CharField(max_length=512, allow_blank=True)


class ReactionWriteSerializer(serializers.Serializer):
    """The encrypted emoji for the caller's reaction on one message."""

    ciphertext = serializers.CharField(max_length=4096)
    recipient_identity_key = serializers.CharField(required=False, max_length=64)


class MessageSerializer(serializers.ModelSerializer):
    sender = UserSerializer(read_only=True)
    reply_to = serializers.IntegerField(required=False, allow_null=True, min_value=1)
    # Input only: a phone that resends with the same client_id gets the first answer back (see send_message).
    client_id = serializers.CharField(write_only=True, required=False, max_length=64)
    # Input only: the recipient key the ciphertext was made for (see check_recipient_key).
    recipient_identity_key = serializers.CharField(write_only=True, required=False, max_length=64)

    class Meta:
        model = Message
        fields = [
            "id",
            "conversation",
            "sender",
            "ciphertext",
            "reply_to",
            "client_id",
            "recipient_identity_key",
            "created_at",
        ]
        read_only_fields = ["id", "conversation", "sender", "created_at"]


class Base64KeyField(serializers.CharField):
    """A base64 string that must decode to exactly `length` bytes. Stored as sent."""

    def __init__(self, length: int, **kwargs):
        self.length = length
        kwargs.setdefault("max_length", 4096)
        super().__init__(**kwargs)

    def to_internal_value(self, data):
        value = super().to_internal_value(data).strip()
        try:
            decode_b64(value, self.length)
        except ValueError as exc:
            raise serializers.ValidationError(str(exc))
        return value


class SignedPreKeySerializer(serializers.Serializer):
    id = serializers.IntegerField(min_value=0, max_value=2**24 - 1)
    public_key = Base64KeyField(EC_PUBLIC_KEY_LEN)
    signature = Base64KeyField(SIGNATURE_LEN)


class KyberPreKeySerializer(serializers.Serializer):
    id = serializers.IntegerField(min_value=0, max_value=2**24 - 1)
    public_key = Base64KeyField(KYBER_PUBLIC_KEY_LEN)
    signature = Base64KeyField(SIGNATURE_LEN)


class SignalIdentitySerializer(serializers.Serializer):
    """Input for `keys/identity/`: the identity key plus the signed and last-resort Kyber pre-keys."""

    registration_id = serializers.IntegerField(min_value=1, max_value=MAX_REGISTRATION_ID)
    identity_key = Base64KeyField(EC_PUBLIC_KEY_LEN)
    signed_prekey = SignedPreKeySerializer()
    kyber_prekey = KyberPreKeySerializer()


class OneTimePreKeyItemSerializer(serializers.Serializer):
    key_id = serializers.IntegerField(min_value=0, max_value=2**24 - 1)
    public_key = Base64KeyField(EC_PUBLIC_KEY_LEN)


class OneTimePreKeyUploadSerializer(serializers.Serializer):
    prekeys = OneTimePreKeyItemSerializer(many=True, allow_empty=False)

    def validate_prekeys(self, value):
        if len(value) > MAX_UPLOAD_BATCH:
            raise serializers.ValidationError(f"Upload at most {MAX_UPLOAD_BATCH} pre-keys at once.")
        ids = [item["key_id"] for item in value]
        if len(set(ids)) != len(ids):
            raise serializers.ValidationError("Pre-key ids must be unique in one upload.")
        return value


class SignedPreKeyRotationSerializer(serializers.Serializer):
    """Input for `keys/signed-prekey/`: a new signed pre-key and Kyber pre-key. One-time keys are not touched."""

    signed_prekey = SignedPreKeySerializer()
    kyber_prekey = KyberPreKeySerializer()
