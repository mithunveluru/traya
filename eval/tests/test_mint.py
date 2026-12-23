import base64
import hashlib
import hmac
import json
import time

import mint


def test_token_is_signed_for_the_tenant_and_outlives_a_run():
    header, claims, signature = mint.mint("s" * 40, "eval_a").split(".")
    signed = hmac.new(b"s" * 40, f"{header}.{claims}".encode(), hashlib.sha256).digest()
    assert base64.urlsafe_b64decode(signature + "=") == signed
    decoded = json.loads(base64.urlsafe_b64decode(claims + "=="))
    assert (decoded["tenant"], decoded["role"]) == ("eval_a", "responder")
    assert decoded["exp"] - time.time() > 11 * 3600
