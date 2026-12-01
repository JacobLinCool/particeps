"""Bounded streaming validation for Protocol v1 canonical JSON documents."""

from __future__ import annotations

import hashlib
from collections.abc import Iterator
from contextlib import contextmanager
from decimal import Decimal
from pathlib import Path
from typing import Any, BinaryIO, NamedTuple

import ijson
from ijson.common import JSONError, ObjectBuilder

from .errors import ValidationError
from .jcs import canonicalize
from .limits import JSON_INTEGER_MAX_DIGITS, JSON_MAX_DEPTH, JSON_STRING_TOKEN_MAX_BYTES


class CanonicalJsonEvent(NamedTuple):
    """A JSON token with byte offsets in the canonical encoding."""

    kind: str
    value: Any
    start: int
    end: int


class CanonicalJsonEvents:
    """Yield parser events and prove that the source bytes are exact integral JCS."""

    def __init__(self, path: Path, expected_sha256: str, expected_bytes: int):
        self.path = path
        self.expected_sha256 = expected_sha256
        self.expected_bytes = expected_bytes
        self._encoder: _CanonicalEncoder | None = None

    @contextmanager
    def capture_object(self, first: CanonicalJsonEvent) -> Iterator[bytearray]:
        """Retain the bytes emitted for the object the caller is about to consume."""
        encoder = self._encoder
        if encoder is None or encoder.capture is not None or first.kind != "start_map" or encoder.count != first.end:
            raise ValidationError("cannot capture JSON outside the current object")
        # The iterator has already emitted the opening brace, after any parent separator.
        payload = bytearray(b"{")
        encoder.capture = payload
        try:
            yield payload
        finally:
            encoder.capture = None

    def __iter__(self) -> Iterator[CanonicalJsonEvent]:
        if self._encoder is not None:
            raise ValidationError("canonical JSON stream is already being read")
        encoder = _CanonicalEncoder()
        self._encoder = encoder
        try:
            with self.path.open("rb") as source:
                reader = _BoundedJsonReader(source)
                for event, value in ijson.basic_parse(reader, use_float=False):
                    start = encoder.feed(event, value)
                    yield CanonicalJsonEvent(event, value, start, encoder.count)
        except ValidationError:
            raise
        except (JSONError, UnicodeError, ValueError, OverflowError) as error:
            raise ValidationError("malformed JSON") from error
        finally:
            self._encoder = None
        canonical_digest, canonical_count = encoder.finish()
        if reader.count != self.expected_bytes or reader.digest.hexdigest() != self.expected_sha256:
            raise ValidationError("plaintext changed while it was being parsed")
        if (
            canonical_count != reader.count
            or canonical_digest.hexdigest() != reader.digest.hexdigest()
        ):
            raise ValidationError("JSON is not canonical JCS")


class BoundedObjectBuilder:
    """Materialize one already-streamed subtree under an explicit byte bound."""

    def __init__(self, maximum_bytes: int):
        self.builder = ObjectBuilder()
        self.maximum_bytes = maximum_bytes
        self.start: int | None = None
        self.depth = 0
        self.complete = False

    def feed(self, token: CanonicalJsonEvent) -> None:
        if self.complete:
            raise ValidationError("JSON subtree has trailing values")
        if self.start is None:
            self.start = token.start
        if token.end - self.start > self.maximum_bytes:
            raise ValidationError("JSON subtree exceeds its protocol bound")
        event = token.kind
        self.builder.event(event, token.value)
        if event in {"start_map", "start_array"}:
            self.depth += 1
        elif event in {"end_map", "end_array"}:
            self.depth -= 1
            if self.depth == 0:
                self.complete = True
        elif self.depth == 0:
            self.complete = True

    @property
    def value(self) -> Any:
        if not self.complete:
            raise ValidationError("JSON subtree is incomplete")
        return self.builder.value


class _BoundedJsonReader:
    def __init__(self, source: BinaryIO):
        self.source = source
        self.in_string = False
        self.escaped = False
        self.string_bytes = 0
        self.in_number = False
        self.number_digits = 0
        self.digest = hashlib.sha256()
        self.count = 0

    def read(self, size: int = -1) -> bytes:
        data = self.source.read(size)
        self.digest.update(data)
        self.count += len(data)
        self._scan(data)
        return data

    def _scan(self, data: bytes) -> None:
        for byte in data:
            if not self.in_string:
                if self.in_number:
                    if 0x30 <= byte <= 0x39:
                        self.number_digits += 1
                        if self.number_digits > JSON_INTEGER_MAX_DIGITS:
                            raise ValidationError("JSON integer exceeds the protocol digit bound")
                        continue
                    if byte in {0x2E, 0x45, 0x65, 0x2B, 0x2D}:
                        raise ValidationError("Protocol JSON numbers must be integral decimal tokens")
                    self.in_number = False
                if byte == 0x22:
                    self.in_string = True
                    self.escaped = False
                    self.string_bytes = 0
                elif byte == 0x2D or 0x30 <= byte <= 0x39:
                    self.in_number = True
                    self.number_digits = 0 if byte == 0x2D else 1
                continue
            if self.escaped:
                self.escaped = False
            elif byte == 0x5C:
                self.escaped = True
            elif byte == 0x22:
                self.in_string = False
                continue
            self.string_bytes += 1
            if self.string_bytes > JSON_STRING_TOKEN_MAX_BYTES:
                raise ValidationError("JSON string exceeds the protocol bound")


class _CanonicalEncoder:
    def __init__(self):
        self.digest = hashlib.sha256()
        self.count = 0
        self.stack: list[dict[str, Any]] = []
        self.root_seen = False
        self.capture: bytearray | None = None
        self.keys: dict[str, tuple[bytes, bytes]] = {}

    def feed(self, event: str, value: Any) -> int:
        start = self.count
        if event == "map_key":
            self._map_key(value)
            return start
        if event in {"start_map", "start_array"}:
            self._before_value()
            # A separator between siblings belongs to their parent, outside either subtree.
            start = self.count
            self._write(b"{" if event == "start_map" else b"[")
            self.stack.append(
                {
                    "kind": "map" if event == "start_map" else "array",
                    "count": 0,
                    "awaiting": False,
                    "last_key": None,
                }
            )
            if len(self.stack) > JSON_MAX_DEPTH:
                raise ValidationError("JSON nesting exceeds the protocol bound")
            return start
        if event in {"end_map", "end_array"}:
            expected = "map" if event == "end_map" else "array"
            if not self.stack or self.stack[-1]["kind"] != expected:
                raise ValidationError("malformed JSON container")
            context = self.stack.pop()
            if context["awaiting"]:
                raise ValidationError("JSON object member has no value")
            self._write(b"}" if event == "end_map" else b"]")
            return start
        if event not in {"null", "boolean", "integer", "number", "string"}:
            raise ValidationError(f"unsupported JSON token: {event}")
        if event == "number" and (isinstance(value, Decimal) or not isinstance(value, int)):
            raise ValidationError("floating-point JSON numbers are forbidden")
        self._before_value()
        start = self.count
        self._write(canonicalize(value))
        return start

    def finish(self):
        if self.stack or not self.root_seen:
            raise ValidationError("JSON document is incomplete")
        return self.digest, self.count

    def _before_value(self) -> None:
        if not self.stack:
            if self.root_seen:
                raise ValidationError("JSON document has multiple root values")
            self.root_seen = True
            return
        context = self.stack[-1]
        if context["kind"] == "array":
            if context["count"]:
                self._write(b",")
            context["count"] += 1
            return
        if not context["awaiting"]:
            raise ValidationError("JSON object value has no member name")
        context["awaiting"] = False

    def _map_key(self, value: Any) -> None:
        if not self.stack or self.stack[-1]["kind"] != "map":
            raise ValidationError("JSON member name is outside an object")
        if not isinstance(value, str):
            raise ValidationError("JSON member name must be a string")
        context = self.stack[-1]
        if context["awaiting"]:
            raise ValidationError("JSON object member has no value")
        cached = self.keys.get(value)
        if cached is None:
            cached = value.encode("utf-16-be", errors="strict"), canonicalize(value)
            if len(value) <= 128 and len(self.keys) < 512:
                self.keys[value] = cached
        encoded_key, quoted_key = cached
        if context["last_key"] is not None and encoded_key <= context["last_key"]:
            raise ValidationError("JSON object members are duplicate or not JCS-sorted")
        if context["count"]:
            self._write(b",")
        self._write(quoted_key)
        self._write(b":")
        context["count"] += 1
        context["awaiting"] = True
        context["last_key"] = encoded_key

    def _write(self, data: bytes) -> None:
        self.digest.update(data)
        self.count += len(data)
        if self.capture is not None:
            self.capture.extend(data)
