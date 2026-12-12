import base64
import hashlib
import hmac
import importlib.util
import json
import os
import sys
import tempfile
import time
import unittest
import uuid
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

import cv2
import numpy as np
from fastapi.testclient import TestClient

AI_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(AI_DIR))


class PredictImageTests(unittest.TestCase):
    def setUp(self):
        self.secret = "prediction-test-secret-" * 3
        env = patch.dict(os.environ, {"AI_INTERNAL_SECRET": self.secret})
        env.start()
        self.addCleanup(env.stop)
        # Load the real routes/middleware without initializing GPU or network clients.
        spec = importlib.util.spec_from_file_location("prediction_test_app", AI_DIR / "app.py")
        self.module = importlib.util.module_from_spec(spec)
        with patch.dict(sys.modules, {
            "paddleocr": SimpleNamespace(PaddleOCR=Mock()),
            "ultralytics": SimpleNamespace(YOLO=Mock()),
            "openai_service": SimpleNamespace(
                chat_with_gemini=Mock(), semantic_search=Mock(), get_db_connection=Mock()
            ),
        }):
            spec.loader.exec_module(self.module)
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.module.__file__ = str(self.root / "AI" / "app.py")
        self.image = np.full((80, 160, 3), 255, dtype=np.uint8)
        self.ocr_data = {
            "rec_texts": ["alice@example.com"],
            "rec_polys": [[[2, 2], [130, 2], [130, 20], [2, 20]]],
        }
        self.module.ocr = Mock()
        self.module.ocr.predict.return_value = [SimpleNamespace(json={"res": self.ocr_data})]
        result = SimpleNamespace(
            boxes=[SimpleNamespace(cls=np.array([0]))],
            plot=lambda: self.image.copy(),
        )
        self.module.yolo_model = Mock()
        self.module.yolo_model.names = {0: "document"}
        self.module.yolo_model.predict.return_value = [result]
        self.client = TestClient(self.module.app)
        self.addCleanup(self.client.close)

    def post(self, contents, filename="photo.jpg", path="/predict-image"):
        request = self.client.build_request(
            "POST", path, data={"username": "test-user"},
            files={"file": (filename, contents, "application/octet-stream")},
        )
        stamp, nonce = str(int(time.time())), uuid.uuid4().hex
        canonical = "\n".join([
            "POST", path, stamp, nonce, "test-user", hashlib.sha256(request.read()).hexdigest(),
        ])
        signature = hmac.new(self.secret.encode(), canonical.encode(), hashlib.sha256).hexdigest()
        request.headers.update({
            "x-ai-timestamp": stamp, "x-ai-nonce": nonce,
            "x-ai-user": "test-user", "x-ai-signature": signature,
        })
        return self.client.send(request)

    def test_encrypted_and_invalid_uploads_are_rejected_before_models(self):
        for path in ("/predict-image", "/predict-yolo"):
            for contents in (b"E2EE" + b"ciphertext" * 20, b"", b"not an image"):
                with self.subTest(path=path, encrypted=contents.startswith(b"E2EE")):
                    response = self.post(contents, path=path)
                    self.assertEqual(response.status_code, 422)
                    self.assertTrue(response.json()["error"])
                    if contents.startswith(b"E2EE"):
                        self.assertIn("E2EE", response.json()["error"])
        self.module.ocr.predict.assert_not_called()
        self.module.yolo_model.predict.assert_not_called()
        self.assertFalse((self.root / "BackEnd").exists())

    def test_file_size_limit_is_enforced_before_models(self):
        from image_io import MAX_IMAGE_BYTES
        self.assertEqual(self.post(b"x" * (MAX_IMAGE_BYTES + 1)).status_code, 413)
        self.module.yolo_model.predict.assert_not_called()

    def test_pixel_limit_is_enforced_before_models(self):
        _, encoded = cv2.imencode(".png", self.image)
        with patch("image_io.MAX_IMAGE_PIXELS", 100):
            self.assertEqual(self.post(encoded.tobytes()).status_code, 422)
        self.module.yolo_model.predict.assert_not_called()

    def test_valid_image_uses_memory_ocr_and_preserves_response(self):
        _, encoded = cv2.imencode(".png", self.image)
        for data in (self.ocr_data, {"res": self.ocr_data}, json.dumps({"res": self.ocr_data})):
            with self.subTest(result_type=type(data).__name__):
                self.module.ocr.predict.return_value = [SimpleNamespace(json=data)]
                response = self.post(encoded.tobytes(), filename="ảnh.jpg (1)")
                self.assertEqual(response.status_code, 200)
                payload = response.json()
                self.assertEqual(payload["texts"], self.ocr_data["rec_texts"])
                self.assertEqual(payload["tags"], ["document"])
                self.assertTrue(payload["dlp"]["sensitive"])
                self.assertTrue(base64.b64decode(payload["image_base64"]).startswith(b"\xff\xd8"))
                np.testing.assert_array_equal(self.module.ocr.predict.call_args.kwargs["input"], self.image)
        output = self.root / "BackEnd" / "data" / "test-user" / ".AI" / "fixed_ảnh.jpg"
        self.assertTrue(output.read_bytes().startswith(b"\xff\xd8"))
        self.assertEqual(list(self.root.rglob("*.json")), [])

    def test_valid_image_with_no_recognized_text(self):
        self.module.ocr.predict.return_value = []
        _, encoded = cv2.imencode(".jpg", self.image)
        response = self.post(encoded.tobytes())
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json()["texts"], [])

    def test_yolo_returns_valid_jpeg_for_unusual_filename(self):
        _, encoded = cv2.imencode(".png", self.image)
        response = self.post(encoded.tobytes(), filename="ảnh.png (1)", path="/predict-yolo")
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.headers["content-type"], "image/jpeg")
        self.assertTrue(response.content.startswith(b"\xff\xd8"))
        np.testing.assert_array_equal(self.module.yolo_model.predict.call_args.kwargs["source"], self.image)
