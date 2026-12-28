from datetime import timedelta

from django.contrib.auth import get_user_model
from django.db import transaction
from django.db.models import Q
from django.shortcuts import get_object_or_404
from django.utils import timezone
from rest_framework import generics, status
from rest_framework.permissions import AllowAny, IsAuthenticated
from rest_framework.response import Response

from .backends import remember_password
from .keys import BUNDLE_DEVICE_ID, LOW_WATER_MARK, MAX_ONE_TIME_PREKEYS
from .models import (
    Contact,
    Conversation,
    Device,
    MessageDelivery,
    OneTimePreKey,
    PushToken,
    SignalIdentity,
    TypingState,
)
from .otp import ResendTooSoon, check_code, issue_code, make_token
from .phone import normalize_ng_phone
from .realtime import (
    notify_conversation,
    notify_conversation_changed,
    notify_identity_changed,
    notify_keys_low,
    notify_resend,
    notify_revoked,
    notify_typing,
)
from .services import (
    DELIVERY_BATCH,
    ServiceError,
    record_key_change,
    ack_deliveries,
    clear_reaction,
    pending_for,
    send_message,
    set_reaction,
)
from .serializers import (
    ContactCreateSerializer,
    ContactSerializer,
    ContactSyncSerializer,
    ConversationSerializer,
    DeliveryAckSerializer,
    DeviceSerializer,
    MessageSerializer,
    OneTimePreKeyUploadSerializer,
    OtpRequestSerializer,
    OtpVerifySerializer,
    PushTokenSerializer,
    ReactionWriteSerializer,
    RegisterSerializer,
    SignalIdentitySerializer,
    SignedPreKeyRotationSerializer,
    StartConversationSerializer,
    UserSerializer,
)
from .turn import ice_servers

User = get_user_model()


class RegisterView(generics.CreateAPIView):
    serializer_class = RegisterSerializer
    permission_classes = [AllowAny]
    authentication_classes = []

    def create(self, request, *args, **kwargs):
        serializer = self.get_serializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        old = User.objects.filter(username=serializer.validated_data["phone"]).first()
        if old is not None and not old.is_active:
            return Response({"detail": "This account is disabled."}, status=status.HTTP_403_FORBIDDEN)
        # An account already on this number moves to this phone (see RegisterSerializer.create).
        user = serializer.save()
        if old is not None:
            notify_revoked(user.pk)  # closes the old phone's socket
            record_key_change(user)  # both people see the change in their threads
            notify_identity_changed(user)  # contacts drop the session built on the old keys
        # The app signs in right after this, so skip the slow hash on its first request.
        remember_password(user, serializer.validated_data["password"])
        return Response(UserSerializer(user).data, status=status.HTTP_201_CREATED)


class OtpRequestView(generics.GenericAPIView):
    """Sends a six-digit code to any Nigerian number, new or already on Relay."""

    serializer_class = OtpRequestSerializer
    permission_classes = [AllowAny]
    authentication_classes = []

    def post(self, request, *args, **kwargs):
        serializer = self.get_serializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        phone = serializer.validated_data["phone"]
        try:
            issue_code(phone)
        except ResendTooSoon:
            return Response(
                {"detail": "Wait a moment before asking for another code."},
                status=status.HTTP_429_TOO_MANY_REQUESTS,
            )
        return Response({"detail": "Code sent.", "expires_in": 300}, status=status.HTTP_200_OK)


class OtpVerifyView(generics.GenericAPIView):
    """Checks the code. On success returns a token that `register/` requires."""

    serializer_class = OtpVerifySerializer
    permission_classes = [AllowAny]
    authentication_classes = []

    def post(self, request, *args, **kwargs):
        serializer = self.get_serializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        phone = serializer.validated_data["phone"]
        if not check_code(phone, serializer.validated_data["code"]):
            return Response({"detail": "That code is incorrect."}, status=status.HTTP_400_BAD_REQUEST)
        return Response({"verification_token": make_token(phone)}, status=status.HTTP_200_OK)


class MeView(generics.RetrieveDestroyAPIView):
    """
    GET returns my account. DELETE deletes it, with my keys, contacts and reactions. One-to-one threads stay for the
    other person, with their history. Groups stay for the rest.
    """

    serializer_class = UserSerializer

    def get_object(self):
        return self.request.user

    def perform_destroy(self, user):
        # The account leaves its threads; the other person keeps each one-to-one thread and its history. A group
        # is only left by this account, and stays for the rest.
        with transaction.atomic():
            mine = list(Conversation.objects.filter(participants=user))
            # The other person in each thread is told on their socket, so their list reloads.
            direct_notice = [
                (c.id, list(c.participants.exclude(pk=user.pk).values_list("pk", flat=True)))
                for c in mine
                if not c.is_group
            ]
            group_ids = [c.pk for c in mine if c.is_group]
            # The revoke signal closes this account's socket as the user row goes.
            user.delete()
            Conversation.objects.filter(participants=None).delete()
            groups_left = list(Conversation.objects.filter(pk__in=group_ids))
        for conversation_id, people in direct_notice:
            notify_conversation_changed(people, conversation_id)
        for conversation in groups_left:
            notify_conversation(conversation)


class DeviceListView(generics.ListCreateAPIView):
    """
    GET lists the phone models on my account. POST records a model: the first
    POST creates it (201), and repeating the same model only refreshes last_seen_at (200).
    """

    serializer_class = DeviceSerializer
    permission_classes = [IsAuthenticated]

    def get_queryset(self):
        return Device.objects.filter(user=self.request.user)

    def create(self, request, *args, **kwargs):
        serializer = self.get_serializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        device, created = Device.objects.get_or_create(
            user=request.user, model=serializer.validated_data["model"]
        )
        if not created:
            device.save(update_fields=["last_seen_at"])
        code = status.HTTP_201_CREATED if created else status.HTTP_200_OK
        return Response(DeviceSerializer(device).data, status=code)


class PushTokenView(generics.GenericAPIView):
    """
    PUT stores this phone's push token, which wakes it for a call. A blank token means the phone supports calls but
    has none right now. One phone, one account: a non-blank token held by another account is removed from that account.
    """

    serializer_class = PushTokenSerializer
    permission_classes = [IsAuthenticated]

    def put(self, request, *args, **kwargs):
        serializer = self.get_serializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        token = serializer.validated_data["token"]
        with transaction.atomic():
            if token:
                PushToken.objects.filter(token=token).exclude(user=request.user).delete()
            PushToken.objects.update_or_create(user=request.user, defaults={"token": token})
        return Response(status=status.HTTP_204_NO_CONTENT)


class IceServersView(generics.GenericAPIView):
    """
    GET returns the TURN and STUN addresses with a temporary login, valid 12 to 18 hours. An empty list means TURN is not
    set up on this server. Never cached.
    """

    permission_classes = [IsAuthenticated]

    def get(self, request, *args, **kwargs):
        response = Response({"ice_servers": ice_servers(request.user.pk)})
        response["Cache-Control"] = "no-store"
        return response


class ContactListCreateView(generics.ListCreateAPIView):
    """
    GET lists my contacts. POST adds a contact by phone number. The number must
    belong to a registered Relay account.
    """

    permission_classes = [IsAuthenticated]

    def get_queryset(self):
        return Contact.objects.filter(owner=self.request.user).select_related("contact")

    def get_serializer_class(self):
        return ContactCreateSerializer if self.request.method == "POST" else ContactSerializer

    def create(self, request, *args, **kwargs):
        serializer = ContactCreateSerializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        phone = serializer.validated_data["phone"]
        if phone == request.user.username:
            return Response(
                {"detail": "You can't add your own number."}, status=status.HTTP_400_BAD_REQUEST
            )
        contact_user = User.objects.filter(username=phone).first()
        if contact_user is None:
            return Response(
                {"detail": "No Relay account for this number."}, status=status.HTTP_404_NOT_FOUND
            )
        contact, created = Contact.objects.get_or_create(owner=request.user, contact=contact_user)
        if not created:
            return Response({"detail": "Already in your contacts."}, status=status.HTTP_409_CONFLICT)
        return Response(ContactSerializer(contact).data, status=status.HTTP_201_CREATED)


class ContactSyncView(generics.GenericAPIView):
    """
    POST takes a hash of each number in the phone's address book, never the numbers. It returns the hashes that belong
    to a Relay account, with the account's name, and saves those as my contacts. The rest are not stored.
    """

    serializer_class = ContactSyncSerializer
    permission_classes = [IsAuthenticated]

    def post(self, request, *args, **kwargs):
        serializer = ContactSyncSerializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        matched = list(
            User.objects.filter(profile__phone_hash__in=set(serializer.validated_data["hashes"]))
            .exclude(pk=request.user.pk)
            .select_related("profile")
        )
        Contact.objects.bulk_create(
            [Contact(owner=request.user, contact=person) for person in matched], ignore_conflicts=True
        )
        matches = [{"hash": person.profile.phone_hash, "name": person.first_name} for person in matched]
        return Response({"matches": matches}, status=status.HTTP_200_OK)


class ConversationListView(generics.ListCreateAPIView):
    """GET lists my conversations. POST starts one with the given phone numbers."""

    def get_queryset(self):
        # A new conversation is visible only to its creator until its first message is sent. Starting a chat
        # from the contact screen must not show up on the other person's phone.
        return (
            Conversation.objects.filter(participants=self.request.user)
            .filter(Q(has_messages=True) | Q(created_by=self.request.user))
            .distinct()
            .prefetch_related("participants")
        )

    def get_serializer_class(self):
        return StartConversationSerializer if self.request.method == "POST" else ConversationSerializer

    def create(self, request, *args, **kwargs):
        serializer = StartConversationSerializer(data=request.data, context={"request": request})
        serializer.is_valid(raise_exception=True)
        others = [u for u in serializer.validated_data["users"] if u.pk != request.user.pk]
        users = others + [request.user]
        is_group = len(users) > 2
        if not is_group and len(others) == 1:
            # One chat per pair: reuse the existing one, even if it is still empty.
            pair = {request.user.pk, others[0].pk}
            candidates = (
                Conversation.objects.filter(is_group=False, participants=request.user)
                .filter(participants=others[0])
                .prefetch_related("participants")
            )
            existing = next((c for c in candidates if {p.pk for p in c.participants.all()} == pair), None)
            if existing is not None:
                return Response(ConversationSerializer(existing).data, status=status.HTTP_200_OK)
        conversation = Conversation.objects.create(
            is_group=is_group,
            title=serializer.validated_data.get("title", ""),
            created_by=request.user,
        )
        conversation.participants.set(users)
        # Only the creator's own lists change now. The others hear about it with the first message.
        notify_conversation_changed([request.user.pk], conversation.id)
        return Response(ConversationSerializer(conversation).data, status=status.HTTP_201_CREATED)


class MessageCreateView(generics.CreateAPIView):
    """
    POST sends a message in one conversation (the REST fallback for the socket's `send`). Only participants
    can post. Messages are not listed here: each phone gets them as pending deliveries.
    """

    serializer_class = MessageSerializer
    permission_classes = [IsAuthenticated]

    def create(self, request, *args, **kwargs):
        conversation = get_object_or_404(
            Conversation, pk=self.kwargs["conversation_id"], participants=request.user
        )
        serializer = self.get_serializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        try:
            message = send_message(
                request.user,
                conversation,
                serializer.validated_data.get("ciphertext"),
                serializer.validated_data.get("reply_to"),
                serializer.validated_data.get("client_id"),
                serializer.validated_data.get("recipient_identity_key"),
            )
        except ServiceError as exc:
            return Response({"detail": exc.detail}, status=exc.status)
        return Response(message, status=status.HTTP_201_CREATED)


class DeliveryListView(generics.GenericAPIView):
    """What this phone has not stored yet, oldest first: messages and reactions. Each item has a `delivery_id`."""

    permission_classes = [IsAuthenticated]

    def get(self, request, *args, **kwargs):
        return Response({"deliveries": pending_for(request.user, DELIVERY_BATCH)})


class DeliveryAckView(generics.GenericAPIView):
    """
    Called once this phone has stored these deliveries. The server deletes them; a message whose last
    recipient has acked is deleted with its ciphertext. Body: `{"ids": [delivery_id, ...]}`.
    """

    permission_classes = [IsAuthenticated]
    serializer_class = DeliveryAckSerializer

    def post(self, request, *args, **kwargs):
        serializer = self.get_serializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        ack_deliveries(request.user, serializer.validated_data["ids"])
        return Response(status=status.HTTP_204_NO_CONTENT)


class ReactionView(generics.GenericAPIView):
    """
    The caller's reaction to one message. PUT sets it (replacing any earlier one), DELETE removes it.
    The body is `{"ciphertext": "..."}`, the emoji encrypted for the other person. Only participants
    can react, and only in one-to-one chats: group chats are not end-to-end encrypted yet.
    """

    permission_classes = [IsAuthenticated]
    serializer_class = ReactionWriteSerializer

    def get_conversation(self):
        # The message may already be deleted (everyone acked it), so only the conversation is looked up here.
        return get_object_or_404(
            Conversation, pk=self.kwargs["conversation_id"], participants=self.request.user
        )

    def put(self, request, *args, **kwargs):
        conversation = self.get_conversation()
        serializer = self.get_serializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        try:
            set_reaction(
                request.user,
                conversation,
                self.kwargs["message_id"],
                serializer.validated_data["ciphertext"],
                serializer.validated_data.get("recipient_identity_key"),
            )
        except ServiceError as exc:
            return Response({"detail": exc.detail}, status=exc.status)
        return Response(status=status.HTTP_204_NO_CONTENT)

    def delete(self, request, *args, **kwargs):
        conversation = self.get_conversation()
        try:
            clear_reaction(request.user, conversation, self.kwargs["message_id"])
        except ServiceError as exc:
            return Response({"detail": exc.detail}, status=exc.status)
        return Response(status=status.HTTP_204_NO_CONTENT)


class SignalIdentityView(generics.GenericAPIView):
    """
    PUT uploads this account's public identity: registration id, identity key, signed pre-key and
    last-resort Kyber pre-key. Re-sending replaces the previous set (a fresh install generates new keys).
    GET returns whether the identity is uploaded.
    """

    serializer_class = SignalIdentitySerializer
    permission_classes = [IsAuthenticated]

    def get(self, request, *args, **kwargs):
        identity = SignalIdentity.objects.filter(user=request.user).first()
        return Response({"uploaded": identity is not None})

    def put(self, request, *args, **kwargs):
        serializer = self.get_serializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        data = serializer.validated_data
        previous = SignalIdentity.objects.filter(user=request.user).values_list("identity_key", flat=True).first()
        with transaction.atomic():
            SignalIdentity.objects.update_or_create(
                user=request.user,
                defaults={
                    "registration_id": data["registration_id"],
                    "identity_key": data["identity_key"],
                    "signed_prekey_id": data["signed_prekey"]["id"],
                    "signed_prekey": data["signed_prekey"]["public_key"],
                    "signed_prekey_signature": data["signed_prekey"]["signature"],
                    "kyber_prekey_id": data["kyber_prekey"]["id"],
                    "kyber_prekey": data["kyber_prekey"]["public_key"],
                    "kyber_prekey_signature": data["kyber_prekey"]["signature"],
                },
            )
            # The old one-time pre-keys belong to the previous identity. Their private halves are gone.
            OneTimePreKey.objects.filter(user=request.user).delete()
        # A new key: contacts drop the session built on the old one and send again what was waiting for keys.
        if previous != data["identity_key"]:
            if previous is not None:
                record_key_change(request.user)  # a registration already recorded a move to a new phone
            notify_identity_changed(request.user)
        # Senders asked to encrypt a message again could not do it without this key. Ask them now.
        waiting = MessageDelivery.objects.filter(recipient=request.user, needs_resend=True)
        for delivery in waiting.select_related("message", "recipient"):
            notify_resend(delivery)
        return Response({"uploaded": True}, status=status.HTTP_200_OK)


class SignedPreKeyRotateView(generics.GenericAPIView):
    """
    PUT replaces the signed pre-key and the last-resort Kyber pre-key. The phone does this about once a
    week. The id must be new, so an old signed key is never reused. One-time pre-keys are kept.
    """

    serializer_class = SignedPreKeyRotationSerializer
    permission_classes = [IsAuthenticated]

    def put(self, request, *args, **kwargs):
        identity = SignalIdentity.objects.filter(user=request.user).first()
        if identity is None:
            return Response(
                {"detail": "Upload your identity keys first."}, status=status.HTTP_404_NOT_FOUND
            )
        serializer = self.get_serializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        signed = serializer.validated_data["signed_prekey"]
        kyber = serializer.validated_data["kyber_prekey"]
        if signed["id"] == identity.signed_prekey_id:
            return Response(
                {"signed_prekey": ["Use a new id for the rotated signed pre-key."]},
                status=status.HTTP_400_BAD_REQUEST,
            )
        identity.signed_prekey_id = signed["id"]
        identity.signed_prekey = signed["public_key"]
        identity.signed_prekey_signature = signed["signature"]
        identity.kyber_prekey_id = kyber["id"]
        identity.kyber_prekey = kyber["public_key"]
        identity.kyber_prekey_signature = kyber["signature"]
        identity.save()  # updated_at moves forward; /keys/status/ reports it
        return Response(
            {"signed_prekey_id": identity.signed_prekey_id, "updated_at": identity.updated_at},
            status=status.HTTP_200_OK,
        )


class OneTimePreKeyUploadView(generics.GenericAPIView):
    """
    POST adds one-time pre-keys. Ids already stored are skipped, so a retry is safe. Refuses an upload
    that would take the account past MAX_ONE_TIME_PREKEYS.
    """

    serializer_class = OneTimePreKeyUploadSerializer
    permission_classes = [IsAuthenticated]

    def post(self, request, *args, **kwargs):
        serializer = self.get_serializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        items = serializer.validated_data["prekeys"]
        existing = OneTimePreKey.objects.filter(user=request.user).count()
        if existing + len(items) > MAX_ONE_TIME_PREKEYS:
            return Response(
                {"detail": f"At most {MAX_ONE_TIME_PREKEYS} one-time pre-keys can be stored."},
                status=status.HTTP_400_BAD_REQUEST,
            )
        OneTimePreKey.objects.bulk_create(
            [
                OneTimePreKey(user=request.user, key_id=item["key_id"], public_key=item["public_key"])
                for item in items
            ],
            ignore_conflicts=True,
        )
        remaining = OneTimePreKey.objects.filter(user=request.user).count()
        return Response({"remaining": remaining}, status=status.HTTP_201_CREATED)


class PreKeyStatusView(generics.GenericAPIView):
    """
    Tells the phone whether to upload more one-time pre-keys. `low` is true when fewer than
    LOW_WATER_MARK remain. The phone calls this on start and periodically, and uploads when `low` is true.
    """

    permission_classes = [IsAuthenticated]

    def get(self, request, *args, **kwargs):
        remaining = OneTimePreKey.objects.filter(user=request.user).count()
        identity = SignalIdentity.objects.filter(user=request.user).first()
        return Response(
            {
                "identity_uploaded": identity is not None,
                "signed_prekey_id": identity.signed_prekey_id if identity else None,
                "signed_prekey_updated_at": identity.updated_at if identity else None,
                "one_time_prekeys": remaining,
                "low": remaining < LOW_WATER_MARK,
                "low_water_mark": LOW_WATER_MARK,
                "max_one_time_prekeys": MAX_ONE_TIME_PREKEYS,
            }
        )


class PreKeyBundleView(generics.GenericAPIView):
    """
    GET /keys/bundle/<phone>/ returns what a sender needs to start a session with that number.
    It takes one one-time pre-key and deletes it, so each one is handed out once. If none are
    left, `one_time_prekey` is null and the session still works, with less forward secrecy.
    """

    permission_classes = [IsAuthenticated]

    def get(self, request, phone, *args, **kwargs):
        try:
            normalized = normalize_ng_phone(phone)
        except ValueError as exc:
            return Response({"detail": str(exc)}, status=status.HTTP_400_BAD_REQUEST)
        user = User.objects.filter(username=normalized).first()
        identity = SignalIdentity.objects.filter(user=user).first() if user else None
        if identity is None:
            return Response(
                {"detail": "This contact has no encryption keys yet, or no Relay account."},
                status=status.HTTP_404_NOT_FOUND,
            )
        with transaction.atomic():
            one_time = OneTimePreKey.objects.select_for_update().filter(user=user).first()
            if one_time is not None:
                one_time.delete()
                if OneTimePreKey.objects.filter(user=user).count() < LOW_WATER_MARK:
                    notify_keys_low(user.pk)
        return Response(
            {
                "device_id": BUNDLE_DEVICE_ID,
                "registration_id": identity.registration_id,
                "identity_key": identity.identity_key,
                "signed_prekey": {
                    "id": identity.signed_prekey_id,
                    "public_key": identity.signed_prekey,
                    "signature": identity.signed_prekey_signature,
                },
                "kyber_prekey": {
                    "id": identity.kyber_prekey_id,
                    "public_key": identity.kyber_prekey,
                    "signature": identity.kyber_prekey_signature,
                },
                "one_time_prekey": (
                    {"id": one_time.key_id, "public_key": one_time.public_key} if one_time else None
                ),
            }
        )


TYPING_WINDOW = timedelta(seconds=6)


class TypingView(generics.GenericAPIView):
    """
    Typing state for one conversation. POST says "I'm typing" (the phone sends it while the user is
    typing, at most every few seconds). DELETE clears it, for example when the message is sent. GET
    lists the other participants who typed in the last TYPING_WINDOW. Only participants can use it.
    """

    permission_classes = [IsAuthenticated]

    def get_conversation(self):
        return get_object_or_404(
            Conversation, pk=self.kwargs["conversation_id"], participants=self.request.user
        )

    def get(self, request, *args, **kwargs):
        conversation = self.get_conversation()
        cutoff = timezone.now() - TYPING_WINDOW
        typing = (
            TypingState.objects.filter(conversation=conversation, updated_at__gte=cutoff)
            .exclude(user=request.user)
            .select_related("user")
        )
        return Response(
            {"typing": [{"id": t.user_id, "name": t.user.first_name} for t in typing]}
        )

    def post(self, request, *args, **kwargs):
        conversation = self.get_conversation()
        state, _ =TypingState.objects.get_or_create(conversation=conversation, user=request.user)
        state.save(update_fields=["updated_at"])
        notify_typing(conversation, request.user, True)
        return Response(status=status.HTTP_204_NO_CONTENT)

    def delete(self, request, *args, **kwargs):
        conversation = self.get_conversation()
        TypingState.objects.filter(conversation=conversation, user=request.user).delete()
        notify_typing(conversation, request.user, False)
        return Response(status=status.HTTP_204_NO_CONTENT)
