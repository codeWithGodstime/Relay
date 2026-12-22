from django.contrib.auth import get_user_model
from django.contrib.auth.backends import ModelBackend
from django.core.cache import cache
from django.utils.crypto import salted_hmac

# How long a correct password stays remembered. Hashing is slow on purpose, and Basic auth repeats it on every request.
REMEMBER_SECONDS = 10 * 60


def password_cache_key(user, password) -> str:
    # The stored hash is part of the key, so changing the password makes every remembered check miss.
    # Only an HMAC of the password is used; the password itself is never stored.
    digest = salted_hmac("relay.auth", f"{user.pk}:{user.password}:{password}", algorithm="sha256")
    return "auth:" + digest.hexdigest()


def remember_password(user, password) -> None:
    cache.set(password_cache_key(user, password), True, REMEMBER_SECONDS)


class PhoneOrEmailBackend(ModelBackend):
    """
    Signs in with the account's phone number (the username) or its email address. Phone numbers never
    contain "@", so an "@" in the login field means an email address.

    A correct password is remembered for a few minutes, so repeated requests skip the slow hash. Wrong
    passwords always pay for the full hash. The account is read fresh each time, so a disabled or deleted
    account is refused at once.
    """

    def authenticate(self, request, username=None, password=None, **kwargs):
        users = get_user_model()
        if username is None:
            username = kwargs.get(users.USERNAME_FIELD)
        if username is None or password is None:
            return None
        if "@" in username:
            candidates = users._default_manager.filter(email__iexact=username)
        else:
            candidates = users._default_manager.filter(**{users.USERNAME_FIELD: username})
        found = False
        for candidate in candidates:
            found = True
            if cache.get(password_cache_key(candidate, password)):
                correct = True
            else:
                correct = candidate.check_password(password)
                if correct:
                    remember_password(candidate, password)
            if correct and self.user_can_authenticate(candidate):
                return candidate
        if not found:
            # Same cost as a real check, so response time does not reveal which accounts exist.
            users().set_password(password)
        return None
