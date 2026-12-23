"""Prints a 12 hour HS256 token for one tenant, signed with TRAYA_AUTH_SECRET."""

import base64
import hashlib
import hmac
import json
import os
import sys
import time


def mint(secret: str, tenant: str) -> str:
    def encode(data: bytes) -> str:
        return base64.urlsafe_b64encode(data).rstrip(b"=").decode()

    claims = {"sub": "eval", "tenant": tenant, "role": "responder", "exp": int(time.time()) + 12 * 3600}
    body = ".".join(encode(json.dumps(part).encode()) for part in ({"alg": "HS256"}, claims))
    return f"{body}.{encode(hmac.new(secret.encode(), body.encode(), hashlib.sha256).digest())}"


if __name__ == "__main__":
    print(mint(os.environ["TRAYA_AUTH_SECRET"], sys.argv[1]))
