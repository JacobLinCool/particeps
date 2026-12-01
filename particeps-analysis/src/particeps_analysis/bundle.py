"""Whole-bundle decryption, authentication, and EngineCommit verification."""

from __future__ import annotations

import hashlib
import os
import tempfile
import uuid
import zlib
from collections.abc import Callable, Iterator, Mapping
from contextlib import closing
from pathlib import Path
from typing import Any

from cryptography.exceptions import InvalidSignature, InvalidTag
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from .commit_store import CommitSpool
from .configuration import validate_configuration
from .crypto import open_base, public_key
from .encoding import base64url_decode, protocol_id, uuid4_text, uuid_text
from .engine import EngineCommit, EngineCommitParser
from .errors import ValidationError
from .filesystem import private_directory
from .jcs import canonicalize, exact_object
from .limits import (
    AUTOMATIC_UPLOAD_MAX_BYTES,
    AUTOMATIC_UPLOAD_MAX_DECODED_BYTES,
    MANUAL_EXPORT_MAX_BYTES,
    MANUAL_EXPORT_MAX_DECODED_BYTES,
    SIGNED_CONFIGURATION_MAX_BYTES,
)
from .models import InventoryObject, VerifiedBundle
from .registry import EventSourceRegistry
from .streaming_json import (
    BoundedObjectBuilder,
    CanonicalJsonEvent,
    CanonicalJsonEvents,
)

SINGLE_MESSAGE_MAGIC = b"PTCEXP01"
COMPRESSED_FRAMES_MAGIC = b"PTCEXP02"
GCM_TAG_BYTES = 16
FRAME_HEADER_BYTES = 8
MAX_FRAME_PLAINTEXT_BYTES = 256 * 1024
MAX_FRAME_COMPRESSED_BYTES = MAX_FRAME_PLAINTEXT_BYTES + 1024
ROOT_KEYS = {
    "bundle_id", "bundle_kind", "configuration", "configuration_sha256",
    "configuration_signature", "event_source_registry_sha256", "experiment",
    "exported_at_utc_millis", "format", "producer",
}
EXPERIMENT_KEYS = {
    "assigned_participant_id", "commit_count", "commits", "configuration_id",
    "durable_through_commit", "evaluated_through_commit", "event_count",
    "experiment_id", "first_commit_sequence", "last_commit_sequence",
    "lifetime_data_event_count", "next_commit_sequence", "participant_instance_id",
    "retained_from_commit", "state", "uploaded_through_commit",
}
STATES = {
    "IMPORTED", "CONFIG_VERIFIED", "CONSENT_PENDING", "ACCESS_SETUP", "READY",
    "ACTIVATING", "RUNNING", "PAUSING", "PAUSED", "COMPLETED", "WITHDRAWN",
}


class BundleVerifier:
    def __init__(
        self,
        registry: EventSourceRegistry,
        researcher_private_keys: Mapping[str, bytes],
        staging_directory: Path,
    ):
        self.registry = registry
        self.keys = dict(researcher_private_keys)
        if not self.keys:
            raise ValidationError("at least one researcher key is required")
        for key_id, key in self.keys.items():
            protocol_id(key_id, "researcher key ID")
            if not isinstance(key, bytes) or len(key) != 32:
                raise ValidationError("researcher private keys must be raw 32-byte values")
        self.staging = private_directory(staging_directory)

    def verify(self, source: InventoryObject) -> VerifiedBundle:
        maximum = AUTOMATIC_UPLOAD_MAX_BYTES if source.source_kind == "receiver" else MANUAL_EXPORT_MAX_BYTES
        if not 1 <= source.byte_count <= maximum:
            raise ValidationError("ciphertext size is outside its source bound")
        fd, name = tempfile.mkstemp(prefix="particeps-plaintext-", suffix=".json", dir=self.staging)
        path = Path(name)
        commits = None
        try:
            with os.fdopen(fd, "wb", buffering=0) as plaintext, source.cache_path.open("rb", buffering=0) as encoded:
                os.fchmod(plaintext.fileno(), 0o600)
                outer, private_key, digest, byte_count = self._decrypt_to(encoded, plaintext, source)
                plaintext.flush()
                os.fsync(plaintext.fileno())
            if path.stat().st_mode & 0o077:
                raise ValidationError("plaintext staging permissions are not private")
            commits = CommitSpool(self.staging, self.registry)
            return self._validate_document(path, digest, byte_count, outer, source, private_key, commits)
        except BaseException:
            if commits is not None:
                commits.close()
            raise
        finally:
            path.unlink(missing_ok=True)

    def _decrypt_to(self, encoded, plaintext, source: InventoryObject):
        if os.fstat(encoded.fileno()).st_size != source.byte_count:
            raise ValidationError("ciphertext size does not match inventory")
        ciphertext_digest = hashlib.sha256()
        count = 0

        def read(length: int) -> bytes:
            nonlocal count
            chunk = encoded.read(length)
            count += len(chunk)
            ciphertext_digest.update(chunk)
            return chunk

        def read_exact(length: int) -> bytes:
            first = read(length)
            if len(first) == length:
                return first
            chunks = bytearray(first)
            while len(chunks) < length:
                chunk = read(length - len(chunks))
                if not chunk:
                    raise ValidationError("bundle container is truncated")
                chunks.extend(chunk)
            return bytes(chunks)

        fixed = read_exact(70)
        magic = fixed[:8]
        if magic not in (SINGLE_MESSAGE_MAGIC, COMPRESSED_FRAMES_MAGIC):
            raise ValidationError("unsupported bundle container format")
        bundle_id = uuid4_text(str(uuid.UUID(bytes=fixed[8:24])), "outer bundle ID")
        key_length = int.from_bytes(fixed[56:58], "big")
        minimum_body = (
            2 * (FRAME_HEADER_BYTES + GCM_TAG_BYTES)
            if magic == COMPRESSED_FRAMES_MAGIC else GCM_TAG_BYTES
        )
        if not 3 <= key_length <= 64 or source.byte_count <= 150 + key_length + minimum_body:
            raise ValidationError("bundle container size is invalid")
        key_and_wrapped = read_exact(key_length + 80)
        try:
            researcher_key_id = key_and_wrapped[:key_length].decode(errors="strict")
        except UnicodeDecodeError as error:
            raise ValidationError("researcher key ID is malformed UTF-8") from error
        protocol_id(researcher_key_id, "researcher key ID")
        try:
            private_key = self.keys[researcher_key_id]
        except KeyError as error:
            raise ValidationError("no private key for researcher key ID") from error
        outer = {
            "bundle_id": bundle_id,
            "configuration_sha256": fixed[24:56].hex(),
            "content_nonce": fixed[58:70],
            "magic": magic,
            "researcher_key_id": researcher_key_id,
            "wrapped_key": key_and_wrapped[key_length:],
        }
        context = _bundle_context(outer)
        if magic == COMPRESSED_FRAMES_MAGIC:
            context = magic + context
        content_key = open_base(private_key, outer["wrapped_key"], context)
        if len(content_key) != 32:
            raise ValidationError("HPKE content key length is invalid")
        plaintext_digest = hashlib.sha256()
        plaintext_count = 0

        def write_plaintext(decoded: bytes) -> None:
            nonlocal plaintext_count
            plaintext.write(decoded)
            plaintext_digest.update(decoded)
            plaintext_count += len(decoded)

        def check_inventory() -> None:
            if count != source.byte_count or ciphertext_digest.hexdigest() != source.sha256:
                raise ValidationError("ciphertext changed after inventory")

        if magic == COMPRESSED_FRAMES_MAGIC:
            maximum_decoded = (
                AUTOMATIC_UPLOAD_MAX_DECODED_BYTES if source.source_kind == "receiver"
                else MANUAL_EXPORT_MAX_DECODED_BYTES
            )
            for decoded in _decrypt_compressed_frames(
                read_exact, AESGCM(content_key), outer["content_nonce"], context, maximum_decoded
            ):
                write_plaintext(decoded)
            if read(1):
                raise ValidationError("bundle has data after its final frame")
            check_inventory()
        else:
            decryptor = Cipher(algorithms.AES(content_key), modes.GCM(outer["content_nonce"])).decryptor()
            decryptor.authenticate_additional_data(context)
            tail = b""
            while chunk := read(1024 * 1024):
                buffered = tail + chunk
                if len(buffered) <= GCM_TAG_BYTES:
                    tail = buffered
                    continue
                body, tail = buffered[:-GCM_TAG_BYTES], buffered[-GCM_TAG_BYTES:]
                write_plaintext(decryptor.update(body))
            check_inventory()
            if len(tail) != GCM_TAG_BYTES:
                raise ValidationError("bundle content authentication tag is missing")
            try:
                write_plaintext(decryptor.finalize_with_tag(tail))
            except (ValueError, InvalidTag) as error:
                raise ValidationError("bundle content authentication failed") from error
        return outer, private_key, plaintext_digest.hexdigest(), plaintext_count

    def _validate_document(
        self,
        path: Path,
        plaintext_sha256: str,
        plaintext_bytes: int,
        outer: Mapping[str, Any],
        source: InventoryObject,
        private_key: bytes,
        commits: CommitSpool,
    ) -> VerifiedBundle:
        root, commit_checks = self._stream_document(path, plaintext_sha256, plaintext_bytes, commits)
        if root["format"] != "particeps-research-bundle-v1":
            raise ValidationError("unsupported research bundle format")
        if uuid4_text(root["bundle_id"], "bundle ID") != outer["bundle_id"]:
            raise ValidationError("inner and outer bundle IDs differ")
        kind = root["bundle_kind"]
        if kind not in {"manual_export", "automatic_upload"}:
            raise ValidationError("unknown bundle kind")
        if (
            kind == "automatic_upload" and outer["magic"] == COMPRESSED_FRAMES_MAGIC
            and plaintext_bytes > AUTOMATIC_UPLOAD_MAX_DECODED_BYTES
        ):
            raise ValidationError("automatic upload decoded size exceeds its limit")
        configuration_bytes = canonicalize(root["configuration"])
        configuration_sha256 = hashlib.sha256(configuration_bytes).hexdigest()
        if configuration_sha256 != outer["configuration_sha256"] or root["configuration_sha256"] != configuration_sha256:
            raise ValidationError("configuration digest differs across bundle layers")
        configuration = validate_configuration(root["configuration"], self.registry)
        if configuration["export"]["researcher_key_id"] != outer["researcher_key_id"]:
            raise ValidationError("bundle researcher key differs from configuration")
        if public_key(private_key) != base64url_decode(configuration["export"]["hpke_public_key"], 32, "researcher public key"):
            raise ValidationError("researcher private key does not match configuration")
        signature = exact_object(root["configuration_signature"], {"signature", "signer_key_id"}, "configuration signature")
        if signature["signer_key_id"] != configuration["signer"]["key_id"]:
            raise ValidationError("configuration signer provenance mismatch")
        try:
            Ed25519PublicKey.from_public_bytes(
                base64url_decode(configuration["signer"]["public_key"], 32, "signer public key")
            ).verify(base64url_decode(signature["signature"], 64, "configuration signature"), configuration_bytes)
        except (ValueError, InvalidSignature) as error:
            raise ValidationError("configuration signature verification failed") from error
        if root["event_source_registry_sha256"] != self.registry.digest:
            raise ValidationError("event-source registry digest mismatch")
        producer = exact_object(root["producer"], {"client_version", "platform"}, "producer")
        if producer["platform"] != "android":
            raise ValidationError("unsupported bundle producer platform")
        client_version = _decimal(producer["client_version"], "client version")
        if client_version < int(configuration["minimum_client_version"]):
            raise ValidationError("producer client version is too old")
        exported = _decimal(root["exported_at_utc_millis"], "export time")
        experiment = self._experiment(root["experiment"], configuration, kind, commit_checks)
        self._validate_receiver_metadata(source, outer, experiment)
        return VerifiedBundle(
            outer["bundle_id"], kind, configuration_sha256, self.registry.digest,
            configuration, experiment["experiment_id"], experiment["configuration_id"],
            experiment["participant_instance_id"], experiment["assigned_participant_id"],
            exported, experiment["first_commit_sequence"], experiment["last_commit_sequence"],
            experiment["commit_count"], experiment["event_count"],
            experiment["retained_from_commit"], experiment["uploaded_through_commit"],
            experiment["evaluated_through_commit"], experiment["durable_through_commit"],
            experiment["next_commit_sequence"], experiment["lifetime_data_event_count"],
            experiment["state"], experiment["commits"], source,
        )

    def _stream_document(
        self, path: Path, digest: str, byte_count: int, commits: CommitSpool,
    ) -> tuple[dict[str, Any], _CommitChecks]:
        parser = EngineCommitParser(self.registry)
        commit_checks = _CommitChecks(self.registry)
        stream = CanonicalJsonEvents(path, digest, byte_count)
        with closing(iter(stream)) as events:
            _expect_event(events, "start_map")
            root: dict[str, Any] = {}
            while (token := _next_event(events)).kind != "end_map":
                if token.kind != "map_key" or token.value not in ROOT_KEYS or token.value in root:
                    raise ValidationError("research bundle keys mismatch")
                key = token.value
                if key != "experiment":
                    root[key] = _read_subtree(events, SIGNED_CONFIGURATION_MAX_BYTES)
                    continue
                _expect_event(events, "start_map")
                experiment: dict[str, Any] = {}
                while (member := _next_event(events)).kind != "end_map":
                    if member.kind != "map_key" or member.value not in EXPERIMENT_KEYS or member.value in experiment:
                        raise ValidationError("experiment snapshot keys mismatch")
                    field = member.value
                    if field != "commits":
                        experiment[field] = _read_subtree(events, SIGNED_CONFIGURATION_MAX_BYTES)
                        continue
                    _expect_event(events, "start_array")
                    while (item := _next_event(events)).kind != "end_array":
                        commit = _read_commit(stream, events, item, parser)
                        commit_checks.observe(commit)
                        commits.append(commit)
                    experiment[field] = commits
                root[key] = exact_object(experiment, EXPERIMENT_KEYS, "experiment snapshot")
            # Exhaustion proves the document digest and canonical bytes, including its suffix.
            if next(events, None) is not None:
                raise ValidationError("research bundle has trailing values")
        commits.seal()
        return exact_object(root, ROOT_KEYS, "research bundle"), commit_checks

    def _experiment(
        self, value: Any, configuration: Mapping[str, Any], kind: str, commit_checks: _CommitChecks,
    ) -> dict[str, Any]:
        root = exact_object(value, EXPERIMENT_KEYS, "experiment snapshot")
        if root["experiment_id"] != configuration["experiment_id"] or root["configuration_id"] != configuration["configuration_id"]:
            raise ValidationError("experiment identity differs from configuration")
        if root["assigned_participant_id"] != configuration["assigned_participant_id"]:
            raise ValidationError("assigned participant ID differs from configuration")
        participant = uuid_text(root["participant_instance_id"], "participant instance ID")
        state = root["state"]
        if state not in STATES:
            raise ValidationError("experiment state is invalid")
        first = _decimal(root["first_commit_sequence"], "first commit")
        last = _decimal(root["last_commit_sequence"], "last commit", minimum=0)
        count = _decimal(root["commit_count"], "commit count", minimum=0)
        event_count = _decimal(root["event_count"], "event count", minimum=0)
        durable = _decimal(root["durable_through_commit"], "durable commit", minimum=0)
        evaluated = _decimal(root["evaluated_through_commit"], "evaluated commit", minimum=0)
        uploaded = _decimal(root["uploaded_through_commit"], "uploaded commit", minimum=0)
        retained = _decimal(root["retained_from_commit"], "retained commit")
        next_commit = _decimal(root["next_commit_sequence"], "next commit")
        lifetime = _decimal(root["lifetime_data_event_count"], "lifetime event count", minimum=0)
        if durable != next_commit - 1 or evaluated > durable or uploaded > durable:
            raise ValidationError("experiment commit watermarks are inconsistent")
        if not 1 <= retained <= next_commit or retained > min(uploaded, evaluated) + 1:
            raise ValidationError("retained commit floor exceeds safe watermark")
        if not retained <= first <= next_commit or last > durable:
            raise ValidationError("bundle commit range is outside retained data")
        expected_last = first - 1 if count == 0 else first + count - 1
        if last != expected_last:
            raise ValidationError("bundle commit range/count mismatch")
        commits = root["commits"]
        if len(commits) != count:
            raise ValidationError("bundle commit array count mismatch")
        if commit_checks.first is not None and commit_checks.first != first:
            raise ValidationError("first exported commit does not match range")
        configured = {item["id"] for item in configuration["collectors"]}
        if not commit_checks.event_collectors <= configured:
            raise ValidationError("collector was not signed into study")
        if not commit_checks.observation_collectors <= configured:
            raise ValidationError("observation source was not signed into study")
        if commit_checks.has_traffic_audit and not configuration["traffic_shaping"]:
            raise ValidationError("traffic audit appears in unshaped study")
        if commit_checks.actual_events != event_count:
            raise ValidationError("bundle event count mismatch")
        if lifetime < commit_checks.collector_events:
            raise ValidationError("lifetime data count is smaller than exported collector data")
        projection = commit_checks.last_projection
        if projection is not None and commit_checks.last_sequence != last:
            raise ValidationError("last exported commit does not match range")
        if (
            last == durable and projection is not None and (
                projection["state"] != state
                or projection["next_commit_sequence"] != next_commit
                or projection["lifetime_data_event_count"] != lifetime
                or projection["uploaded_through_commit"] != uploaded
                or projection["evaluated_through_commit"] != evaluated
                or projection["retained_from_commit"] != retained
            )
        ):
            raise ValidationError("snapshot diverges from final exported projection")
        if kind == "automatic_upload" and (count == 0 or first != uploaded + 1):
            raise ValidationError("automatic upload range does not follow watermark")
        return {
            "experiment_id": root["experiment_id"], "configuration_id": root["configuration_id"],
            "participant_instance_id": participant, "assigned_participant_id": root["assigned_participant_id"],
            "state": state, "first_commit_sequence": first, "last_commit_sequence": last,
            "commit_count": count, "event_count": event_count, "durable_through_commit": durable,
            "evaluated_through_commit": evaluated, "uploaded_through_commit": uploaded,
            "retained_from_commit": retained, "next_commit_sequence": next_commit,
            "lifetime_data_event_count": lifetime, "commits": commits,
        }

    def _validate_receiver_metadata(self, source: InventoryObject, outer: Mapping[str, Any], experiment: Mapping[str, Any]) -> None:
        if source.source_kind != "receiver":
            return
        if source.metadata is None:
            raise ValidationError("receiver object has no authenticated receipt metadata")
        expected = {
            "configuration_sha256": outer["configuration_sha256"],
            "researcher_key_id": outer["researcher_key_id"],
            "first_commit_sequence": str(experiment["first_commit_sequence"]),
            "last_commit_sequence": str(experiment["last_commit_sequence"]),
            "commit_count": str(experiment["commit_count"]), "event_count": str(experiment["event_count"]),
            "sha256": source.sha256, "byte_count": str(source.byte_count),
        }
        for key, expected_value in expected.items():
            if source.metadata.get(key) != expected_value:
                raise ValidationError(f"receiver receipt metadata mismatch: {key}")


class _CommitChecks:
    """Check one bundle's chain as each commit is decoded, retaining only its last projection."""

    def __init__(self, registry: EventSourceRegistry):
        self.registry = registry
        self.retrospective = registry.retrospective_collector_source_ids
        self.first: int | None = None
        self.last_sequence = 0
        self.last_sha256: str | None = None
        self.last_projection: Mapping[str, Any] | None = None
        self.actual_events = 0
        self.collector_events = 0
        self.event_collectors: set[str] = set()
        self.observation_collectors: set[str] = set()
        self.has_traffic_audit = False

    def observe(self, commit: EngineCommit) -> None:
        if self.last_projection is None:
            self.first = commit.commit_sequence
            if commit.commit_sequence == 1 and commit.previous_commit_sha256 != "0" * 64:
                raise ValidationError("genesis commit has a predecessor")
        else:
            if commit.commit_sequence != self.last_sequence + 1 or commit.previous_commit_sha256 != self.last_sha256:
                raise ValidationError("exported commit chain is broken")
            _verify_projection_continuity(self.last_projection, commit)
        if commit.successor_projection["evaluated_through_commit"] != commit.commit_sequence:
            raise ValidationError("commit was not durably reducer-evaluated")
        for event in commit.events:
            source = self.registry.source(event.source_id, event.schema_version)
            contract = next(item for item in source["events"] if item["event_type"] == event.event_type)
            if not contract["privacy"]["exported"]:
                raise ValidationError("non-exportable event appears in bundle")
            if source["source_kind"] == "COLLECTOR":
                self.event_collectors.add(event.source_id)
                self.collector_events += 1
            if event.source_id == "traffic_shaping.v1":
                self.has_traffic_audit = True
        for observation in commit.source_observations:
            self.observation_collectors.add(observation.source_id)
            if (observation.coverage is not None) != (observation.source_id in self.retrospective):
                raise ValidationError("observation coverage disagrees with delivery contract")
        self.actual_events += len(commit.events)
        self.last_sequence = commit.commit_sequence
        self.last_sha256 = commit.commit_sha256
        self.last_projection = commit.successor_projection


def _verify_projection_continuity(before: Mapping[str, Any], current: EngineCommit) -> None:
    after = current.successor_projection
    if before["next_commit_sequence"] != current.commit_sequence:
        raise ValidationError("commit does not follow preceding projection")
    if current.events and current.events[0].sequence_number != before["next_event_sequence"]:
        raise ValidationError("event range does not follow preceding projection")
    if current.source_observations and current.source_observations[0].observation_sequence != before["next_observation_sequence"]:
        raise ValidationError("observation range does not follow preceding projection")
    if after["lifetime_data_event_count"] < before["lifetime_data_event_count"]:
        raise ValidationError("lifetime data count moved backwards")
    if after["uploaded_through_commit"] < before["uploaded_through_commit"] or after["retained_from_commit"] < before["retained_from_commit"]:
        raise ValidationError("runtime watermark moved backwards")


def _decimal(value: Any, name: str, minimum: int = 1) -> int:
    if not isinstance(value, str) or not value.isascii() or not value.isdecimal() or (len(value) > 1 and value.startswith("0")):
        raise ValidationError(f"{name} must be a canonical decimal string")
    number = int(value)
    if not minimum <= number <= 2**63 - 1:
        raise ValidationError(f"{name} is outside int64")
    return number


def _bundle_context(outer: Mapping[str, Any]) -> bytes:
    return (
        '{"bundle_format":"particeps-research-bundle-v1","bundle_id":"'
        + outer["bundle_id"] + '","configuration_sha256":"'
        + outer["configuration_sha256"] + '","researcher_key_id":"'
        + outer["researcher_key_id"] + '"}'
    ).encode()


def _decrypt_compressed_frames(
    read_exact: Callable[[int], bytes],
    aes: AESGCM,
    base_nonce: bytes,
    context: bytes,
    maximum_decoded: int,
) -> Iterator[bytes]:
    nonce_prefix = int.from_bytes(base_nonce, "big")
    remaining = maximum_decoded
    sequence = 0
    while True:
        lengths = read_exact(FRAME_HEADER_BYTES)
        decoded_length = int.from_bytes(lengths[:4], "big")
        compressed_length = int.from_bytes(lengths[4:], "big")
        if (
            (decoded_length == 0) != (compressed_length == 0)
            or decoded_length > MAX_FRAME_PLAINTEXT_BYTES
            or compressed_length > MAX_FRAME_COMPRESSED_BYTES
        ):
            raise ValidationError("bundle frame lengths are invalid")
        if decoded_length > remaining:
            raise ValidationError("bundle decoded size exceeds its limit")
        nonce = (nonce_prefix ^ sequence).to_bytes(12, "big")
        aad = context + sequence.to_bytes(8, "big") + lengths
        try:
            compressed = aes.decrypt(nonce, read_exact(compressed_length + GCM_TAG_BYTES), aad)
        except InvalidTag as error:
            raise ValidationError("bundle frame authentication failed") from error
        if decoded_length == 0:
            return
        inflater = zlib.decompressobj()
        try:
            decoded = inflater.decompress(compressed, decoded_length + 1)
        except zlib.error as error:
            raise ValidationError("bundle frame compression is invalid") from error
        if (
            len(decoded) != decoded_length or not inflater.eof
            or inflater.unused_data or inflater.unconsumed_tail
        ):
            raise ValidationError("bundle frame compression does not match its declared size")
        yield decoded
        remaining -= decoded_length
        sequence += 1


def _next_event(events: Iterator[CanonicalJsonEvent]) -> CanonicalJsonEvent:
    try:
        return next(events)
    except StopIteration as error:
        raise ValidationError("JSON document is incomplete") from error


def _expect_event(events: Iterator[CanonicalJsonEvent], kind: str) -> None:
    if _next_event(events).kind != kind:
        raise ValidationError(f"JSON requires {kind}")


def _read_subtree(
    events: Iterator[CanonicalJsonEvent], maximum_bytes: int,
    *, first: CanonicalJsonEvent | None = None,
) -> Any:
    builder = BoundedObjectBuilder(maximum_bytes)
    token = _next_event(events) if first is None else first
    while True:
        builder.feed(token)
        if builder.complete:
            return builder.value
        token = _next_event(events)


def _read_commit(
    stream: CanonicalJsonEvents, events: Iterator[CanonicalJsonEvent],
    first: CanonicalJsonEvent, parser: EngineCommitParser,
) -> EngineCommit:
    # Android's authenticated EngineCommit frame is bounded to 32 MiB.
    builder = BoundedObjectBuilder(32 * 1024 * 1024)
    builder.feed(first)
    event_ranges: list[tuple[int, int]] = []
    next_is_events = False
    inside_events = False
    event_start = 0
    with stream.capture_object(first) as payload:
        while not builder.complete:
            token = _next_event(events)
            if builder.depth == 1 and token.kind == "map_key":
                next_is_events = token.value == "events"
            elif builder.depth == 1 and next_is_events:
                if token.kind != "start_array":
                    raise ValidationError("events must be an array")
                next_is_events = False
                inside_events = True
            elif inside_events and builder.depth == 2:
                if token.kind == "end_array":
                    inside_events = False
                elif token.kind == "start_map":
                    event_start = token.start - first.start
                else:
                    raise ValidationError("recorded event must be an object")
            elif inside_events and builder.depth == 3 and token.kind == "end_map":
                event_ranges.append((event_start, token.end - first.start))
            builder.feed(token)
    return parser.parse_canonical(builder.value, bytes(payload), event_ranges)
