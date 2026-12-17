from django.contrib.auth import get_user_model
from rest_framework import serializers

from .keys import (
    EC_PUBLIC_KEY_LEN,
    KYBER_PUBLIC_KEY_LEN,
    MAX_REGISTRATION_ID,
    MAX_UPLOAD_BATCH,
    SIGNATURE_LEN,
    decode_b64,
)
from .models import Contact, Conversation, Device, Message, Reaction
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
        if User.objects.filter(username=phone).exists():
            raise serializers.ValidationError("This number already has an account.")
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
        if User.objects.filter(username=phone).exists():
            raise serializers.ValidationError("This number already has an account.")
        return phone

    def validate(self, attrs):
        if phone_from_token(attrs["verification_token"]) != attrs["phone"]:
            raise serializers.ValidationError({"verification_token": "Verify your number first."})
        return attrs

    def create(self, validated):
        user = User.objects.create_user(
            username=validated["phone"],
            password=validated["password"],
            first_name=validated["name"],
        )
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
    """Input for matching the phone's address book. Invalid numbers are skipped, not rejected."""

    phones = serializers.ListField(child=serializers.CharField(max_length=32), max_length=1000)


class ConversationSerializer(serializers.ModelSerializer):
    participants = UserSerializer(many=True, read_only=True)
    last_message = serializers.SerializerMethodField()

    class Meta:
        model = Conversation
        fields = ["id", "is_group", "title", "participants", "created_at", "last_message"]
        read_only_fields = ["id", "created_at"]

    def get_last_message(self, conversation):
        last = conversation.messages.select_related("sender").order_by("-id").first()
        return MessageSerializer(last).data if last is not None else None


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


class ReactionSerializer(serializers.ModelSerializer):
    user_id = serializers.IntegerField(read_only=True)

    class Meta:
        model = Reaction
        fields = ["id", "user_id", "ciphertext", "created_at"]
        read_only_fields = fields


class ReactionWriteSerializer(serializers.Serializer):
    """The encrypted emoji for the caller's reaction on one message."""

    ciphertext = serializers.CharField(max_length=4096)


class MessageSerializer(serializers.ModelSerializer):
    sender = UserSerializer(read_only=True)
    reply_to = serializers.PrimaryKeyRelatedField(
        queryset=Message.objects.all(), required=False, allow_null=True
    )
    reactions = ReactionSerializer(many=True, read_only=True)

    class Meta:
        model = Message
        fields = ["id", "conversation", "sender", "ciphertext", "reply_to", "reactions", "created_at"]
        read_only_fields = ["id", "conversation", "sender", "reactions", "created_at"]

    def validate_reply_to(self, value):
        conversation = self.context["conversation"]
        if value is not None and value.conversation_id != conversation.id:
            raise serializers.ValidationError("Reply target is in another conversation.")
        return value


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
