from django.contrib.auth import get_user_model
from django.shortcuts import get_object_or_404
from rest_framework import generics, status
from rest_framework.permissions import AllowAny, IsAuthenticated
from rest_framework.response import Response

from .models import Contact, Conversation, Device, Message
from .otp import ResendTooSoon, check_code, issue_code, make_token
from .phone import normalize_ng_phone
from .serializers import (
    ContactCreateSerializer,
    ContactSerializer,
    ContactSyncSerializer,
    ConversationSerializer,
    DeviceSerializer,
    MessageSerializer,
    OtpRequestSerializer,
    OtpVerifySerializer,
    RegisterSerializer,
    StartConversationSerializer,
    UserSerializer,
)

User = get_user_model()


class RegisterView(generics.CreateAPIView):
    serializer_class = RegisterSerializer
    permission_classes = [AllowAny]
    authentication_classes = []

    def create(self, request, *args, **kwargs):
        serializer = self.get_serializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        user = serializer.save()
        return Response(UserSerializer(user).data, status=status.HTTP_201_CREATED)


class OtpRequestView(generics.GenericAPIView):
    """Sends a six-digit code to a new number. Refuses numbers that already have an account."""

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


class MeView(generics.RetrieveAPIView):
    serializer_class = UserSerializer

    def get_object(self):
        return self.request.user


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
    POST takes the numbers saved in the phone's address book. For each valid, unique number
    it says whether a Relay account exists (`on_relay`). Matches are saved as my contacts.
    Invalid numbers and my own number are left out of the results.
    """

    serializer_class = ContactSyncSerializer
    permission_classes = [IsAuthenticated]

    def post(self, request, *args, **kwargs):
        serializer = ContactSyncSerializer(data=request.data)
        serializer.is_valid(raise_exception=True)
        phones = set()
        for raw in serializer.validated_data["phones"]:
            try:
                phones.add(normalize_ng_phone(raw))
            except ValueError:
                continue
        phones.discard(request.user.username)
        matched = {u.username: u for u in User.objects.filter(username__in=phones)}
        for contact_user in matched.values():
            Contact.objects.get_or_create(owner=request.user, contact=contact_user)
        results = [
            {
                "phone": phone,
                "on_relay": phone in matched,
                "name": matched[phone].first_name if phone in matched else None,
            }
            for phone in sorted(phones)
        ]
        return Response({"results": results}, status=status.HTTP_200_OK)


class ConversationListView(generics.ListCreateAPIView):
    """GET lists my conversations. POST starts one with the given phone numbers."""

    def get_queryset(self):
        return Conversation.objects.filter(participants=self.request.user).prefetch_related("participants")

    def get_serializer_class(self):
        return StartConversationSerializer if self.request.method == "POST" else ConversationSerializer

    def create(self, request, *args, **kwargs):
        serializer = StartConversationSerializer(data=request.data, context={"request": request})
        serializer.is_valid(raise_exception=True)
        others = [u for u in serializer.validated_data["users"] if u.pk != request.user.pk]
        users = others + [request.user]
        is_group = len(users) > 2
        conversation = Conversation.objects.create(
            is_group=is_group,
            title=serializer.validated_data.get("title", ""),
            created_by=request.user,
        )
        conversation.participants.set(users)
        return Response(ConversationSerializer(conversation).data, status=status.HTTP_201_CREATED)


class MessageListCreateView(generics.ListCreateAPIView):
    """Messages in one conversation. Only participants can read or post."""

    serializer_class = MessageSerializer
    permission_classes = [IsAuthenticated]

    def _conversation(self):
        return get_object_or_404(
            Conversation, pk=self.kwargs["conversation_id"], participants=self.request.user
        )

    def get_queryset(self):
        return Message.objects.filter(conversation=self._conversation()).select_related("sender")

    def get_serializer_context(self):
        context = super().get_serializer_context()
        if self.request.method == "POST":
            context["conversation"] = self._conversation()
        return context

    def perform_create(self, serializer):
        serializer.save(conversation=self._conversation(), sender=self.request.user)
