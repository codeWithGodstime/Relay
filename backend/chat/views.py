from django.contrib.auth import get_user_model
from django.shortcuts import get_object_or_404
from rest_framework import generics, status
from rest_framework.permissions import AllowAny, IsAuthenticated
from rest_framework.response import Response

from .models import Conversation, Message
from .serializers import (
    ConversationSerializer,
    MessageSerializer,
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


class MeView(generics.RetrieveAPIView):
    serializer_class = UserSerializer

    def get_object(self):
        return self.request.user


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
