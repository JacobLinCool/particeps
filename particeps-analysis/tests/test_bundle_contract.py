from __future__ import annotations

import copy
import hashlib
import json
import os
import tempfile
import unittest
import zlib
from dataclasses import replace
from pathlib import Path
from unittest.mock import patch

from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from factories import (
    configuration,
    empty_commit_document,
)

from particeps_analysis.bundle import BundleVerifier, _CommitChecks, _read_commit
from particeps_analysis.commit_store import CommitSpool
from particeps_analysis.crypto import _extract_and_expand, _key_schedule
from particeps_analysis.encoding import base64url_decode
from particeps_analysis.engine import EngineCommitParser, EngineReplayVerifier
from particeps_analysis.errors import ValidationError
from particeps_analysis.jcs import canonicalize
from particeps_analysis.models import InventoryObject
from particeps_analysis.registry import EventSourceRegistry
from particeps_analysis.streaming_json import CanonicalJsonEvents


def experiment_document() -> dict:
    return {
        "assigned_participant_id": None,
        "commit_count": "1",
        "commits": (EngineCommitParser(EventSourceRegistry()).parse(empty_commit_document()),),
        "configuration_id": "config-one",
        "durable_through_commit": "1",
        "evaluated_through_commit": "1",
        "event_count": "0",
        "experiment_id": "study-one",
        "first_commit_sequence": "1",
        "last_commit_sequence": "1",
        "lifetime_data_event_count": "0",
        "next_commit_sequence": "2",
        "participant_instance_id": "95a484e3-2ba5-4d35-9b2f-03ae394235e7",
        "retained_from_commit": "1",
        "state": "READY",
        "uploaded_through_commit": "0",
    }


class BundleContractTest(unittest.TestCase):
    def setUp(self) -> None:
        self.verifier = object.__new__(BundleVerifier)
        self.verifier.registry = EventSourceRegistry()

    def verify_experiment(self, document: dict) -> dict:
        checks = _CommitChecks(self.verifier.registry)
        for commit in document["commits"]:
            checks.observe(commit)
        return self.verifier._experiment(document, configuration(), "manual_export", checks)

    def test_experiment_contains_only_commit_ranges_and_engine_commits(self) -> None:
        result = self.verify_experiment(experiment_document())
        self.assertEqual(1, result["commit_count"])
        self.assertEqual(0, result["event_count"])
        self.assertEqual(1, result["commits"][0].commit_sequence)

    def test_flat_event_and_old_sequence_documents_are_rejected(self) -> None:
        flat = copy.deepcopy(experiment_document())
        flat["events"] = []
        with self.assertRaises(ValidationError):
            self.verify_experiment(flat)

        old_range = copy.deepcopy(experiment_document())
        old_range["first_sequence_number"] = old_range.pop(
            "first_commit_sequence"
        )
        with self.assertRaises(ValidationError):
            self.verify_experiment(old_range)

    def test_commit_capture_uses_only_direct_event_objects(self) -> None:
        events = [{"fields": {"events": '["☃",{"x":"\\q"}]'}}, {"fields": {"x": 'é"\\漢'}}]
        value = {"a": {"events": [{"x": 0}]}, "events": events, "z": "終"}
        raw = canonicalize(value)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "document.json"
            path.write_bytes(b"[0," + raw + b",1]")
            full = path.read_bytes()
            stream = CanonicalJsonEvents(path, hashlib.sha256(full).hexdigest(), len(full))
            tokens = iter(stream)
            next(tokens)  # Parent array.
            next(tokens)  # Previous sibling.
            parser = EngineCommitParser(self.verifier.registry)
            with patch.object(parser, "parse_canonical") as captured:
                _read_commit(stream, tokens, next(tokens), parser)
                document, payload, ranges = captured.call_args.args
            self.assertEqual(value, document)
            self.assertEqual(raw, payload)
            self.assertEqual([canonicalize(event) for event in events], [payload[a:b] for a, b in ranges])
            self.assertEqual(["number", "end_array"], [token.kind for token in tokens])

    def test_spool_seal_rejects_another_valid_commit_at_the_same_ordinal(self) -> None:
        parser = EngineCommitParser(self.verifier.registry)
        first = parser.parse(empty_commit_document())
        second = parser.parse(empty_commit_document(2, first.commit_sha256))
        with tempfile.TemporaryDirectory() as directory:
            spool = CommitSpool(Path(directory), self.verifier.registry)
            try:
                spool.append(first)
                spool.connection.execute("UPDATE commits SET payload = ?", (second.canonical_bytes,))
                with self.assertRaisesRegex(ValidationError, "spool bytes changed"):
                    spool.seal()
            finally:
                spool.close()

    def test_shared_encrypted_bundle_decrypts_and_replays_through_python(self) -> None:
        corpus = json.loads(
            (
                Path(__file__).parents[2]
                / "protocol/v1/conformance-vectors.json"
            ).read_text()
        )
        fixture = corpus["valid"]["bundle"]
        encoded = bytes.fromhex(fixture["container_hex"])
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            ciphertext = root / "bundle.ptc"
            ciphertext.write_bytes(encoded)
            verifier = BundleVerifier(
                EventSourceRegistry(),
                {
                    "vector-hpke": base64url_decode(
                        fixture["researcher_private_key_base64url"],
                        32,
                        "fixture private key",
                    )
                },
                root / "staging",
            )
            # Bundle verification checks the chain during the first parse. The spool is
            # still reusable after verification finishes, for downstream replay below.
            with patch.object(CommitSpool, "__iter__", side_effect=AssertionError("unexpected second parse")):
                bundle = verifier.verify(InventoryObject(
                    ciphertext.as_uri(),
                    hashlib.sha256(encoded).hexdigest(),
                    len(encoded),
                    ciphertext,
                    None,
                ))
            events = EngineReplayVerifier(
                EventSourceRegistry(),
                bundle.configuration,
                bundle.configuration_sha256,
            ).replay(bundle.commits)
            self.assertEqual(5, len(events))
            self.assertEqual("battery_state.v1", events[-1].source_id)
            bundle.commits.close()

    def test_kotlin_exported_encrypted_bundle_decrypts_and_replays(self) -> None:
        fixture_directory = os.environ.get(
            "PARTICEPS_KOTLIN_EXPORT_INTEROP_DIR"
        )
        if fixture_directory is None:
            self.skipTest("Kotlin export interop fixture was not explicitly requested")
        root = Path(fixture_directory)
        expected = json.loads((root / "expected.json").read_text())
        self.assertEqual(
            {
                "bundle_sha256",
                "byte_count",
                "event_count",
                "last_source_id",
                "researcher_key_id",
            },
            set(expected),
        )
        encoded = (root / "kotlin-export.partexp").read_bytes()
        self.assertEqual(int(expected["byte_count"]), len(encoded))
        self.assertEqual(expected["bundle_sha256"], hashlib.sha256(encoded).hexdigest())
        private_key = base64url_decode(
            (root / "researcher-private-key.base64url").read_text(),
            32,
            "Kotlin interop researcher private key",
        )
        with tempfile.TemporaryDirectory() as directory:
            bundle = BundleVerifier(
                EventSourceRegistry(),
                {expected["researcher_key_id"]: private_key},
                Path(directory) / "staging",
            ).verify(
                InventoryObject(
                    (root / "kotlin-export.partexp").as_uri(),
                    expected["bundle_sha256"],
                    len(encoded),
                    root / "kotlin-export.partexp",
                    None,
                )
            )
            events = EngineReplayVerifier(
                EventSourceRegistry(),
                bundle.configuration,
                bundle.configuration_sha256,
            ).replay(bundle.commits)
            self.assertEqual(int(expected["event_count"]), len(events))
            self.assertEqual(expected["last_source_id"], events[-1].source_id)
            bundle.commits.close()

    def test_compressed_envelope_preserves_the_canonical_commit_chain(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            verifier, envelope, frames, final, _, plaintext_size = _compressed_fixture(root)
            self.assertLess(len(envelope) + sum(map(len, frames)) + len(final), plaintext_size)
            bundle = verifier.verify(_inventory(root, envelope + b"".join(frames) + final))
            try:
                events = EngineReplayVerifier(
                    verifier.registry, bundle.configuration, bundle.configuration_sha256
                ).replay(bundle.commits)
                self.assertEqual(5, len(events))
                self.assertEqual("battery_state.v1", events[-1].source_id)
            finally:
                bundle.commits.close()

    def test_captured_events_use_the_exact_encoded_size_limit(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            verifier, envelope, frames, final, _, _ = _compressed_fixture(root)
            source = _inventory(root, envelope + b"".join(frames) + final)
            wanted = ("battery_state.v1", 1, "BATTERY_STATE")
            initial = verifier.verify(source)
            try:
                maximum = max(
                    len(event.canonical_bytes) for commit in initial.commits
                    for event in commit.events if event.key == wanted
                )
            finally:
                initial.commits.close()
            previous_lookup = verifier.registry.event

            def schema(source_id, schema_version, event_type):
                original = previous_lookup(source_id, schema_version, event_type)
                if (source_id, schema_version, event_type) == wanted:
                    return replace(original, maximum_encoded_event_bytes=maximum)
                return original

            with patch.object(verifier.registry, "event", side_effect=schema):
                accepted = verifier.verify(source)
                accepted.commits.close()
                maximum -= 1
                with self.assertRaisesRegex(ValidationError, "event exceeds registry maximum_encoded_event_bytes"):
                    verifier.verify(source)
            self.assertEqual([], list(verifier.staging.iterdir()))

    def test_compressed_envelope_rejects_invalid_framing_and_cleans_staging(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            verifier, envelope, frames, final, seal, _ = _compressed_fixture(root)
            valid_data = b"".join(frames)
            changed_length = frames[0][:3] + bytes([frames[0][3] ^ 0x01]) + frames[0][4:]
            invalid_length = bytes([frames[0][0] ^ 0x01]) + frames[0][1:]
            remaining_frames = b"".join(frames[1:]) + final
            variants = {
                "reordered authenticated frames": (frames[1] + frames[0] + b"".join(frames[2:]) + final, "authentication failed"),
                "invalid data tag": (frames[0][:-1] + bytes([frames[0][-1] ^ 1]) + remaining_frames, "authentication failed"),
                "modified valid frame length": (changed_length + remaining_frames, "authentication failed"),
                "length beyond frame limit": (invalid_length + remaining_frames, "frame lengths are invalid"),
                "missing terminator": (valid_data, "truncated"),
                "bad terminator tag": (valid_data + final[:-1] + bytes([final[-1] ^ 1]), "authentication failed"),
                "extra ciphertext after terminator": (valid_data + final + b"x", "after its final frame"),
                "incorrect decoded length": (seal(0, 8, zlib.compress(b"longer than declared")) + final, "does not match"),
                "unfinished compression stream": (seal(0, 8, zlib.compress(b"abcdefgh")[:-1]) + final, "does not match"),
                "trailing compressed data": (seal(0, 8, zlib.compress(b"abcdefgh") + b"more") + final, "does not match"),
                "half-empty terminator": (seal(0, 0, zlib.compress(b"abcdefgh")) + final, "frame lengths are invalid"),
            }
            for shape, (content, reason) in variants.items():
                with self.subTest(shape=shape), self.assertRaisesRegex(ValidationError, reason):
                    verifier.verify(_inventory(root, envelope + content))
                self.assertEqual([], list(verifier.staging.iterdir()))

            with (
                patch("particeps_analysis.bundle.AUTOMATIC_UPLOAD_MAX_DECODED_BYTES", 1024),
                self.assertRaisesRegex(ValidationError, "decoded size exceeds"),
            ):
                verifier.verify(_inventory(root, envelope + valid_data + final, source_kind="receiver"))
            self.assertEqual([], list(verifier.staging.iterdir()))


def _compressed_fixture(root: Path):
    corpus = Path(__file__).parents[2] / "protocol/v1/conformance-vectors.json"
    fixture = json.loads(corpus.read_text())["valid"]["bundle"]
    original = bytes.fromhex(fixture["container_hex"])
    plaintext = bytes.fromhex(fixture["document_jcs_utf8_hex"])
    nonce = bytes.fromhex(fixture["content_nonce_hex"])
    key = bytes.fromhex(fixture["content_key_hex"])
    magic = b"PTCEXP02"
    context = magic + bytes.fromhex(fixture["context_jcs_utf8_hex"])
    private_key = base64url_decode(fixture["researcher_private_key_base64url"], 32, "fixture private key")
    ephemeral = X25519PrivateKey.from_private_bytes(base64url_decode(
        fixture["hpke_ephemeral_private_key_base64url"], 32, "fixture ephemeral private key"
    ))
    recipient_public = X25519PrivateKey.from_private_bytes(private_key).public_key()
    enc = ephemeral.public_key().public_bytes_raw()
    shared = _extract_and_expand(ephemeral.exchange(recipient_public), enc + recipient_public.public_bytes_raw())
    wrapping_key, wrapping_nonce = _key_schedule(shared, context)
    wrapped = enc + AESGCM(wrapping_key).encrypt(wrapping_nonce, key, b"")
    header_end = 70 + int.from_bytes(original[56:58], "big")
    envelope = magic + original[8:header_end] + wrapped

    def seal(sequence: int, decoded_length: int, compressed: bytes) -> bytes:
        sequence_bytes = sequence.to_bytes(8, "big")
        lengths = decoded_length.to_bytes(4, "big") + len(compressed).to_bytes(4, "big")
        frame_nonce = nonce[:4] + bytes(a ^ b for a, b in zip(nonce[4:], sequence_bytes, strict=True))
        return lengths + AESGCM(key).encrypt(frame_nonce, compressed, context + sequence_bytes + lengths)

    chunks = [plaintext[start:start + 1024] for start in range(0, len(plaintext), 1024)]
    frames = [seal(sequence, len(chunk), zlib.compress(chunk, level=1)) for sequence, chunk in enumerate(chunks)]
    final = seal(len(frames), 0, b"")
    verifier = BundleVerifier(EventSourceRegistry(), {"vector-hpke": private_key}, root / "staging")
    return verifier, envelope, frames, final, seal, len(plaintext)


def _inventory(root: Path, encoded: bytes, *, source_kind: str = "local") -> InventoryObject:
    path = root / "bundle.partexp"
    path.write_bytes(encoded)
    return InventoryObject(path.as_uri(), hashlib.sha256(encoded).hexdigest(), len(encoded), path, None, source_kind)


if __name__ == "__main__":
    unittest.main()
