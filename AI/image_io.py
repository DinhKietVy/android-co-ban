"""Validate uploaded image bytes before passing them to vision models."""
import json
from io import BytesIO

import cv2
import numpy as np
from PIL import Image, UnidentifiedImageError


MAX_IMAGE_BYTES = 10 * 1024 * 1024
MAX_IMAGE_PIXELS = 20_000_000


class ImageInputError(ValueError):
    def __init__(self, message, status_code=422):
        super().__init__(message)
        self.status_code = status_code


def decode_image(contents):
    if not contents:
        raise ImageInputError("File ảnh rỗng")
    if len(contents) > MAX_IMAGE_BYTES:
        raise ImageInputError("File ảnh vượt giới hạn 10 MB", status_code=413)
    if contents.startswith(b"E2EE"):
        raise ImageInputError(
            "Ảnh đang được mã hóa E2EE. Hãy cập nhật ứng dụng Android để giải mã "
            "ảnh trên thiết bị trước khi gửi phân tích AI."
        )
    try:
        with Image.open(BytesIO(contents)) as image:
            width, height = image.size
    except Image.DecompressionBombError as exc:
        raise ImageInputError("Ảnh vượt giới hạn 20 megapixel") from exc
    except (UnidentifiedImageError, OSError, ValueError) as exc:
        raise ImageInputError("File không phải ảnh hợp lệ hoặc định dạng ảnh chưa được hỗ trợ") from exc
    if width * height > MAX_IMAGE_PIXELS:
        raise ImageInputError("Ảnh vượt giới hạn 20 megapixel")
    try:
        image = cv2.imdecode(np.frombuffer(contents, np.uint8), cv2.IMREAD_COLOR)
    except cv2.error as exc:
        raise ImageInputError("Không thể đọc ảnh; file có thể bị hỏng") from exc
    if image is None:
        raise ImageInputError("Không thể đọc ảnh; file có thể bị hỏng")
    return image


def read_ocr_result(results):
    """Read PaddleOCR results in memory, including its wrapped JSON format."""
    combined = {"rec_texts": [], "rec_polys": []}
    for result in results:
        data = result.json
        if isinstance(data, str):
            data = json.loads(data)
        data = data.get("res", data)
        combined["rec_texts"].extend(data.get("rec_texts", []))
        combined["rec_polys"].extend(data.get("rec_polys", []))
    return combined
