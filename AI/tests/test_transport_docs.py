import os
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

from fastapi import FastAPI
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from security.transport import InternalAuthMiddleware


class LocalDocsTests(unittest.TestCase):
    def setUp(self):
        env = patch.dict(os.environ, {"AI_INTERNAL_SECRET": "test-only-secret-" * 4})
        env.start()
        self.addCleanup(env.stop)
        self.app = FastAPI()
        self.app.add_middleware(InternalAuthMiddleware)

    def client(self, address="127.0.0.1", base_url="http://127.0.0.1:8000"):
        client = TestClient(self.app, base_url=base_url, client=(address, 50000))
        self.addCleanup(client.close)
        return client

    def test_local_documentation_and_schema(self):
        for address, base_url in (
            ("127.0.0.1", "http://127.0.0.1:8000"),
            ("127.0.0.1", "http://localhost:8000"),
            ("::1", "http://localhost:8000"),
        ):
            client = self.client(address, base_url)
            for path in ("/docs", "/docs/", "/docs/oauth2-redirect", "/redoc", "/redoc/"):
                with self.subTest(address=address, path=path):
                    self.assertEqual(client.get(path).status_code, 200)
            schema = client.get("/openapi.json")
            self.assertEqual(schema.status_code, 200)
            self.assertIn("openapi", schema.json())
            self.assertEqual(client.head("/docs").status_code, 200)
        # This TestClient version cannot parse IPv6 URLs; supply the actual Host
        # header while keeping the transport URL compatible with the test client.
        self.assertEqual(
            self.client("::1").get("/docs", headers={"Host": "[::1]:8000"}).status_code,
            200,
        )

    def test_remote_or_unknown_client_requires_signature(self):
        for address in ("192.0.2.10", "2001:db8::1", "testclient"):
            client = self.client(address)
            for path in ("/docs", "/openapi.json", "/redoc"):
                with self.subTest(address=address, path=path):
                    self.assertEqual(client.get(path).status_code, 401)

    def test_public_host_requires_signature_even_with_local_peer(self):
        client = self.client(base_url="http://ai.example.com")
        self.assertEqual(client.get("/docs").status_code, 401)

    def test_forwarded_requests_require_signature(self):
        client = self.client()
        for name, value in (
            ("Forwarded", "for=192.0.2.10"),
            ("X-Forwarded-For", "192.0.2.10"),
            ("X-Forwarded-For", "127.0.0.1"),
            ("X-Forwarded-Host", "localhost"),
            ("X-Forwarded-Proto", "https"),
        ):
            with self.subTest(header=name, value=value):
                self.assertEqual(client.get("/docs", headers={name: value}).status_code, 401)

    def test_api_paths_and_documentation_subpaths_stay_protected(self):
        client = self.client()
        for path in ("/api/ai/chat", "/predict-image", "/api/ai/dlp/scan", "/docs/private"):
            for method in ("GET", "POST"):
                with self.subTest(path=path, method=method):
                    self.assertEqual(client.request(method, path).status_code, 401)

    def test_documentation_writes_require_signature(self):
        client = self.client()
        for method in ("POST", "PUT", "PATCH", "DELETE", "OPTIONS"):
            with self.subTest(method=method):
                self.assertEqual(client.request(method, "/docs").status_code, 401)

    def test_documentation_does_not_allow_missing_secret(self):
        with patch.dict(os.environ, {"AI_INTERNAL_SECRET": ""}):
            with self.assertRaisesRegex(RuntimeError, "AI_INTERNAL_SECRET"):
                self.client().get("/docs")
