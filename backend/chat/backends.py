from django.contrib.auth import get_user_model
from django.contrib.auth.backends import ModelBackend


class PhoneOrEmailBackend(ModelBackend):
    """
    Signs in with the account's phone number (the username) or its email address. Phone numbers never
    contain "@", so an "@" in the login field means an email address.
    """

    def authenticate(self, request, username=None, password=None, **kwargs):
        if username is None:
            username = kwargs.get(get_user_model().USERNAME_FIELD)
        if username and "@" in username:
            for candidate in get_user_model().objects.filter(email__iexact=username):
                if candidate.check_password(password) and self.user_can_authenticate(candidate):
                    return candidate
            return None
        return super().authenticate(request, username=username, password=password, **kwargs)
