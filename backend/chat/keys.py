"""
Shapes and limits for the libsignal public keys the server stores. The server only stores public
keys and signatures. It never sees a private key, a session, or a plaintext message.
"""

import base64
import binascii

# Sizes of the serialized libsignal values, in bytes, before base64.
EC_PUBLIC_KEY_LEN = 33  # 0x05 type byte + 32-byte Curve25519 key
SIGNATURE_LEN = 64  # XEdDSA signature
KYBER_PUBLIC_KEY_LEN = 1569  # Kyber-1024 public key, with its type byte

LOW_WATER_MARK = 20  # Client uploads more one-time pre-keys when the server has fewer than this.
MAX_ONE_TIME_PREKEYS = 200  # Storage cap per account.
MAX_UPLOAD_BATCH = 100
MAX_REGISTRATION_ID = 16380  # libsignal registration ids are 14-bit.
BUNDLE_DEVICE_ID = 1  # One device per account for now.


def decode_b64(value: str, expected_len: int | None = None) -> bytes:
    """Base64 to bytes. Raises ValueError when the input is not base64 or the wrong length."""
    try:
        raw = base64.b64decode(value, validate=True)
    except (binascii.Error, ValueError) as exc:
        raise ValueError("Not valid base64.") from exc
    if expected_len is not None and len(raw) != expected_len:
        raise ValueError(f"Expected {expected_len} bytes.")
    return raw
