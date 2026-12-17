from django.urls import path

from . import views

urlpatterns = [
    path("otp/request/", views.OtpRequestView.as_view(), name="otp-request"),
    path("otp/verify/", views.OtpVerifyView.as_view(), name="otp-verify"),
    path("register/", views.RegisterView.as_view(), name="register"),
    path("me/", views.MeView.as_view(), name="me"),
    path("devices/", views.DeviceListView.as_view(), name="devices"),
    path("contacts/", views.ContactListCreateView.as_view(), name="contacts"),
    path("contacts/sync/", views.ContactSyncView.as_view(), name="contacts-sync"),
    path("conversations/", views.ConversationListView.as_view(), name="conversations"),
    path(
        "conversations/<int:conversation_id>/messages/",
        views.MessageListCreateView.as_view(),
        name="messages",
    ),
]
