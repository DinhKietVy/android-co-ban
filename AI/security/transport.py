"""HMAC authenticated internal transport; TLS still required off loopback."""
import hashlib
import hmac
import ipaddress
import os
import time
from collections import OrderedDict
from starlette.datastructures import URL
from starlette.responses import JSONResponse


_DOCS_PATHS = frozenset({
    "/docs", "/docs/", "/docs/oauth2-redirect",
    "/redoc", "/redoc/", "/openapi.json",
})


def is_local_docs_request(scope):
    """Allow reading API documentation directly on the AI host only."""
    if (
        scope.get("type") != "http"
        or scope.get("method") not in {"GET", "HEAD"}
        or scope.get("path") not in _DOCS_PATHS
    ):
        return False
    # A local reverse proxy must not make remote requests look like local access.
    if any(
        name.lower() == b"forwarded" or name.lower().startswith(b"x-forwarded-")
        for name, _ in scope.get("headers", [])
    ):
        return False
    client = scope.get("client")
    if not client:
        return False
    try:
        return (
            ipaddress.ip_address(client[0]).is_loopback
            and URL(scope=scope).hostname in {"localhost", "127.0.0.1", "::1"}
        )
    except ValueError:
        return False


class InternalAuthMiddleware:
    def __init__(self, app):
        self.app = app
        self.key = os.environ.get("AI_INTERNAL_SECRET", "")
        if len(self.key) < 32:
            raise RuntimeError(
                "AI_INTERNAL_SECRET phải có ít nhất 32 ký tự. "
                "Đặt cùng một khóa ngẫu nhiên trong AI/.env và BackEnd/.env.local, "
                "sau đó khởi động lại cả AI và backend."
            )
        self.seen = OrderedDict()

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http" or is_local_docs_request(scope):
            return await self.app(scope, receive, send)
        chunks = []
        size = 0
        while True:
            msg = await receive()
            if msg["type"] == "http.disconnect":
                return
            chunk = msg.get("body", b"")
            size += len(chunk)
            if size > 12 * 1024 * 1024:
                return await JSONResponse({"error": "Payload too large"}, 413)(scope, receive, send)
            chunks.append(chunk)
            if not msg.get("more_body", False):
                break
        body = b"".join(chunks)
        headers = dict(scope["headers"])
        def header(name):
            return headers.get(name.encode(), b"").decode("ascii", errors="replace")
        timestamp, nonce, user = (header(n) for n in ("x-ai-timestamp", "x-ai-nonce", "x-ai-user"))
        target = scope.get("raw_path", scope["path"].encode()).decode("ascii")
        if scope.get("query_string"):
            target += "?" + scope["query_string"].decode("ascii")
        canonical = "\n".join([scope["method"], target, timestamp, nonce, user, hashlib.sha256(body).hexdigest()])
        expected = hmac.new(self.key.encode(), canonical.encode(), hashlib.sha256).hexdigest()
        now = time.time()
        while self.seen and next(iter(self.seen.values())) < now - 60:
            self.seen.popitem(last=False)
        try:
            fresh = abs(now - int(timestamp)) <= 60
        except ValueError:
            fresh = False
        if not fresh or not nonce or not user or nonce in self.seen or not hmac.compare_digest(expected, header("x-ai-signature")):
            return await JSONResponse({"error": "Invalid internal authentication"}, 401)(scope, receive, send)
        if len(self.seen) >= 10000:
            return await JSONResponse({"error": "Service busy"}, 503)(scope, receive, send)
        self.seen[nonce] = now
        scope.setdefault("state", {})["ai_user"] = user
        sent = False
        async def replay():
            nonlocal sent
            if not sent:
                sent = True
                return {"type": "http.request", "body": body, "more_body": False}
            return await receive()
        await self.app(scope, replay, send)
