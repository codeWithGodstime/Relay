from django.urls import path

from . import views

urlpatterns = [
    path("otp/request/", views.OtpRequestView.as_view(), name="otp-request"),
    path("otp/verify/", views.OtpVerifyView.as_view(), name="otp-verify"),
    path("register/", views.RegisterView.as_view(), name="register"),
    path("me/", views.MeView.as_view(), name="me"),
    path("devices/", views.DeviceListView.as_view(), name="devices"),
    path("push-token/", views.PushTokenView.as_view(), name="push-token"),
    path("calls/ice/", views.IceServersView.as_view(), name="calls-ice"),
    path("contacts/", views.ContactListCreateView.as_view(), name="contacts"),
    path("contacts/sync/", views.ContactSyncView.as_view(), name="contacts-sync"),
    path("keys/identity/", views.SignalIdentityView.as_view(), name="keys-identity"),
    path("keys/signed-prekey/", views.SignedPreKeyRotateView.as_view(), name="keys-signed-prekey"),
    path("keys/prekeys/", views.OneTimePreKeyUploadView.as_view(), name="keys-prekeys"),
    path("keys/status/", views.PreKeyStatusView.as_view(), name="keys-status"),
    path("keys/bundle/<str:phone>/", views.PreKeyBundleView.as_view(), name="keys-bundle"),
    path("conversations/", views.ConversationListView.as_view(), name="conversations"),
    path(
        "conversations/<int:conversation_id>/typing/",
        views.TypingView.as_view(),
        name="typing",
    ),
    path(
        "conversations/<int:conversation_id>/messages/",
        views.MessageCreateView.as_view(),
        name="messages",
    ),
    path(
        "conversations/<int:conversation_id>/messages/<int:message_id>/reaction/",
        views.ReactionView.as_view(),
        name="reaction",
    ),
    path("deliveries/", views.DeliveryListView.as_view(), name="deliveries"),
    path("deliveries/ack/", views.DeliveryAckView.as_view(), name="deliveries-ack"),
]
