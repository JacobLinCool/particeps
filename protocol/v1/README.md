# Particeps Protocol v1

This directory is the normative, language-neutral contract for Particeps Protocol v1. Kotlin,
TypeScript, Python, and future Swift implementations are conforming implementations; none of
them is the specification.

Protocol v1 is a destructive pre-1.0 replacement, and this document carries its second and final
identity. `schema_version` stays the JSON number `1`. Every identity string is new: the signed
configuration magic is `PTCCFG01`, the first encrypted export magic was `PTCEXP01`, the bundle format is
`particeps-research-bundle-v1`, the join scheme is `particeps://join/v1`, the upload media type is
`application/vnd.particeps.research-bundle`, and the routing headers are `X-Particeps-*`.

Two classes of input are therefore invalid rather than old. Artifacts made by the pre-v1
implementation are invalid, as they always were. Artifacts bearing the retired Android Data
Collector identity — `ADCCFG01`, `ADCEXP01`, `research-bundle-v1`, `adc://join/v1`,
`application/vnd.adc.research-bundle`, or any `X-ADC-*` header — are invalid too. Neither class is
an earlier dialect of this protocol. Readers MUST NOT retain a parser, migration path, dual
interpretation, alias, sniffing heuristic, or fallback for either. They MUST fail closed on both
exactly as on random bytes. The hostile corpus in this directory carries executable coverage for
both. [CHANGELOG.md](../../CHANGELOG.md) records which release retired which spelling, and what
that asks of someone who already installed one.

The companion [`event-source-registry.json`](event-source-registry.json) is the sole closed-world
registry for collector and system sources, event identities, fields, operators, clock semantics,
delivery, completeness, privacy, rate bounds, access, and collector profile schemas. Its exact
meta-schema is [`event-source-registry.schema.json`](event-source-registry.schema.json).
The generated language-neutral registry corpus under
[`conformance/event-source-registry/`](conformance/event-source-registry/) binds the exact current
JCS bytes/digest, semantic-projection digest artifact, and portable hostile mutations.
[`conformance-vectors.json`](conformance-vectors.json) and
[`join-link-vectors.json`](join-link-vectors.json) are the executable valid and hostile corpora.
Start with these files; platform code must not define a second contract.

The key words MUST, MUST NOT, REQUIRED, SHALL, SHALL NOT, SHOULD, SHOULD NOT, and MAY are to be
interpreted as described by RFC 2119 and RFC 8174.

## Common encoding rules

- All binary integers are unsigned, big-endian, and use the exact width stated below.
- JSON is UTF-8 RFC 8785 JSON Canonicalization Scheme (JCS). Duplicate object members,
  noncanonical bytes, malformed UTF-8, non-integral JSON numbers, and trailing bytes are invalid.
- JSON numbers are permitted only where the schema supplies bounded integral minimum and maximum
  values. Sequence numbers, byte counts, Unix times, monotonic times, and client build numbers are
  canonical decimal strings matching `0|[1-9][0-9]*`.
- UUIDs use lowercase RFC 4122 text in JSON and headers, and their 16 network-order bytes in binary
  framing. Producers generate cryptographically random version-4 bundle IDs.
- SHA-256 values use 64 lowercase hexadecimal characters in JSON and in `X-Particeps-*` headers.
- Ed25519 and X25519 keys are raw 32-byte values encoded as unpadded base64url. Signatures are raw
  64-byte Ed25519 signatures encoded the same way in JSON. Tink JSON, protobuf keysets, X.509,
  PKCS#8, padded base64, and standard-base64 wire keys are invalid.
- Every decoder is closed-world. An unknown member, enum, event source, schema version, event type,
  profile field, platform, key context, or framing byte fails the whole artifact.
- Implementations MUST reject values before allocating from a claimed length. A complete
  encrypted upload body is limited to 33,554,432 bytes (32 MiB).

## Signed configuration (`PTCCFG01`)

The configuration is an Android-targeted, closed-world JCS object with exactly
`assigned_participant_id`, `automations`, `collectors`, `configuration_id`, `consent`,
`duration_hours`, `expires_at`, `experiment_id`, `export`, `interventions`, `issued_at`,
`minimum_client_version`, `platform`, `purpose`, `researcher`, `schema_version`, `signer`,
`storage`, `surveys`, `title`, `traffic_shaping`, and `upload`. `schema_version` is the JSON number
`1`, `platform` is `"android"`, and `minimum_client_version` is a canonical positive decimal
string. Android and future iOS configurations may share `experiment_id`; they MUST use different
`configuration_id` values and signatures. The Android client rejects every other platform.

All configuration quantities are integral physical units. In particular,
`location.v1.minimum_displacement_millimeters` replaces the former floating-point metre value.
Collector profiles and event-source identities are defined only by
[`event-source-registry.json`](event-source-registry.json).
All signed human-readable text length bounds count UTF-16 code units, matching JVM and ECMAScript
`String.length`; an astral Unicode scalar therefore counts as two units.

`collectors` is a sorted array of exact `{id, profiles, required}` objects. `profiles` contains
1–64 exact `{config, id}` objects with unique IDs; `config` MUST match that collector source's
registry-defined closed-world profile schema. `interventions` is a sorted array of reusable exact
`{action, id, required}` one-shot notification or survey actions. An intervention never embeds a
trigger. `traffic_shaping` is either `{}` (disabled) or exact `{profiles, target_packages}`;
`target_packages` is either the exact string `"all"` (all apps in the current Android user, including apps installed later) or 1–64 sorted unique Android application IDs. Empty arrays and other strings are invalid. `profiles` contains 1–64
exact `{downlink_kbps, id, uplink_kbps}` objects. A directional cap is `null` or a JSON integer in
1–1,000,000 kbps. `1 kbps` means 1,000 aggregate Layer-3 bits per second admitted for forwarding
at the TUN boundary, including IP/transport headers and admitted retransmitted packets. The cap
applies to forwarding; packets dropped before admission are excluded from its accounting and
traffic counter snapshots. A configuration declares
at most 64 stateful resources in total, including the traffic-shaping actuator. `surveys` contains
at most 128 survey definitions.

`automations` is REQUIRED and may be empty only when the configuration declares no collector,
intervention, or traffic-shaping resource. It contains at most 128 sorted unique definitions:

- an occurrence automation is exact `{availability_seconds, cooldown, guard, id,
  intervention_id, maximum_activations, trigger, type}` with `type: "occurrence"`;
- a resource binding is exact `{cases, default_profile_id, id, resource, type}` with
  `type: "resource_binding"`, an exact `{id, kind}` resource key, 1–16 ordered cases, and first-true
  case semantics. `profile_id: null` means inactive. Every stateful resource has exactly one owner.

The closed trigger set is `event_match`, bounded `sequence`, bounded `window_threshold`,
`condition_rising_edge`, and `schedule`. Schedules are `one_time`, `interval`, `daily_local`, or
`random_window`. The closed state-condition set is `study_session_active`, `event_latch`,
`keyed_presence`, `held_for`, `elapsed_at_least`, bounded `window_threshold`, `all`, `any`, and
`not`. Event matchers identify exact `{source_id, schema_version, event_type}` registry entries and
carry only registry-authorized field predicates. `event_match`, sequence, and window evaluation
MUST select `OBSERVED_RESEARCH_TIME` or `PRIMARY_SOURCE_TIME`; absence of a matched field makes
every predicate false, including `ne`. Matcher arrays are OR, and reset/exit wins if the same event
matches both sides. `in.values` has 1–64 typed-canonical, sorted, unique values. Window sums are
exact integer arithmetic and only registry-authorized required integer fields may be summed.
`STUDY_STARTED`, `STUDY_RESUMED`, and `STUDY_RUNNING` are audit-only lifecycle outputs and MUST
NOT appear in an event matcher, sequence step, or window selector. Active-session behavior uses the
durable `study_session_active` state condition; lifecycle output events are never fed back into the
automation reducer.

Conditions are limited to depth 8 and 64 nodes; sequences to 16 steps; windows to seven days and
4,096 retained entries after applying the registry's enforced `E × ceil(W/P)` rate bound (and the
sequence step multiplier); lifetime occurrence activations to 512. A collector used by any other
automation MUST be required and remain non-inactive throughout the active study session.
Self-disabling trigger sources, multiple resource owners, dependency cycles, unbounded sequence or
window sources, unsupported feedback, arbitrary code, SQL, regular expressions, generic JSON
comparison, and remote triggers are invalid before signing.

Collector requiredness is independent of its collection schedule: a required collector MAY select
an inactive (`null`) profile when its binding requests no collection. A non-null selected profile
MUST be successfully applied and verified; failure remains fail-closed. Required access remains a
study-wide prerequisite. Required actuators MUST remain non-inactive during the active session.
This does not relax the continuous liveness requirement for collector event sources referenced by
automations. Export validation MUST compare each epoch's applied resource vector to the replayed
desired vector, so unscheduled inactivity of a required collector remains invalid.

The envelope is exactly:

```text
offset    size  value
0         8     ASCII "PTCCFG01"
8         2     signer_key_id_length (u16)
10        4     configuration_length (u32)
14        K     signer_key_id UTF-8
14+K      N     configuration_jcs
14+K+N    64    Ed25519 signature
```

`signer_key_id_length` is in `3..64`, and its strict UTF-8 value matches
`[a-z0-9][a-z0-9-]{2,63}`. `configuration_length` is in `2..1,048,576`. The envelope ends after the
signature. The signed message is exactly `configuration_jcs`, without a framing prefix. The key ID
must equal `configuration.signer.key_id`. The verifier obtains the raw Ed25519 public key from
`configuration.signer.public_key`, verifies the fixed 64-byte signature, then applies signer
pinning policy. A valid self-contained signature proves integrity, not publisher identity. What
that trust model is and is not worth — pinning, fingerprint comparison, and publisher
impersonation — is in the [threat model](../../docs/threat-model.md).

The configuration SHA-256 used everywhere below is SHA-256 over `configuration_jcs`, not over the
envelope.

## Immutable join link (`particeps://join/v1`)

A join link is a transport pointer to one immutable `PTCCFG01` artifact. Its exact ASCII form is:

```text
particeps://join/v1?artifact=<percent-encoded-url>&sha256=<64-lowercase-hex>&signer_fingerprint=<32-uppercase-hex>
```

The query order is fixed. RFC 3986 unreserved bytes are literal; every other artifact-URL byte is
percent encoded with uppercase hexadecimal. Duplicate, missing, reordered, or unknown query
members, lowercase escapes, decoded non-ASCII, and links longer than 4,096 bytes are invalid.
`signer_fingerprint` is the first 16 bytes of SHA-256 over the raw Ed25519 public key. It has no
spaces on the wire.

To prevent Java `URI` and WHATWG `URL` from silently accepting different text for one locator, the
decoded artifact URL uses this deliberately narrow canonical HTTPS profile:

- at most 2,048 ASCII bytes and exactly lowercase `https://`;
- a lowercase DNS-style host of labels in `[a-z0-9-]`, each 1–63 bytes, with at least one ASCII
  letter overall; no user information, IP literal, trailing dot, or internationalized host;
- no port, or a canonical decimal port in `1..65535` other than the redundant default `443`;
- one or more non-empty path segments containing only `[A-Za-z0-9._~-]`; `.` and `..` segments,
  repeated slashes, percent escapes, a trailing slash, query, and fragment are invalid.

This profile is intentionally sufficient for an immutable filename or opaque path token, not a
general browser URL. A personalized artifact MUST use at least 128 bits of random opaque path
material; the authoring tools require a final base64url segment of at least 22 characters. It MUST
NOT put an assigned participant ID in the URL or link.

The Android app rejects a join while any active study or pending deletion exists. It performs one
bounded GET with redirects and implicit retries disabled, and stages the response under no-backup
storage. It then checks the complete artifact SHA-256 and executes the ordinary Ed25519
verification and fingerprint / consent flow. The host cannot replace accepted bytes: digest
mismatch fails before signature verification. Staging is cleared on process startup, before each
attempt, and after success or failure. There is no polling, refresh, replacement, background
update, or assigned participant ID in the join URI.

## Encrypted bundle (`PTCEXP02`, `PTCEXP01`)

Writers emit `PTCEXP02`. Readers continue to open `PTCEXP01` files produced by running studies and
previously submitted archives, with the format selected by the eight-byte magic.

The only cryptographic suite is RFC 9180 base mode (`mode = 0x00`) with:

| Parameter | Value |
| --- | --- |
| KEM | DHKEM(X25519, HKDF-SHA256), `0x0020` |
| KDF | HKDF-SHA256, `0x0001` |
| AEAD | AES-256-GCM, `0x0002` |

Each bundle creates an independent random 32-byte AES-256-GCM content key and a fresh random
12-byte content nonce. HPKE seals the 32-byte content key to the configuration's researcher X25519
public key. With the fixed suite, `enc` is 32 bytes and the sealed content-key ciphertext is 48
bytes including its tag.

The fixed header and HPKE section are common to both formats:

```text
offset     size  value
0          8     ASCII "PTCEXP02" or "PTCEXP01"
8          16    bundle_id UUID bytes
24         32    configuration_sha256
56         2     researcher_key_id_length (u16)
58         12    AES-256-GCM content nonce
70         K     researcher_key_id UTF-8
70+K       80    HPKE wrapped content key: enc[32] || sealed_key[48]
150+K      C     encrypted body, through end of file
```

`researcher_key_id_length` is in `3..64`; the decoded value matches
`[a-z0-9][a-z0-9-]{2,63}`. An automatic-upload container is at most 32 MiB. Manual-export
readers stream the body and enforce a deployment resource limit.

### Cryptographic context

The following exact JCS bytes bind both cryptographic layers (`bundle_id` is lowercase UUID text):

```text
context = UTF8({"bundle_format":"particeps-research-bundle-v1","bundle_id":"<bundle-id>","configuration_sha256":"<lowercase-hex>","researcher_key_id":"<key-id>"})
```

HPKE base-mode `aad` is empty for both formats.

### Framed body (`PTCEXP02`)

`info = ASCII("PTCEXP02") || context`. Split the UTF-8 document into nonempty chunks of at most
262,144 bytes (256 KiB). Compress each chunk as an independent RFC 1950 zlib stream with DEFLATE.
For each chunk, write two `u32` values, uncompressed length followed by zlib length, then the
AES-256-GCM ciphertext and its 16-byte tag. A data frame's zlib length is in `1..263168`.

Number frames from zero. The frame nonce is the header's 12-byte base nonce with its last eight
bytes XORed with the frame number encoded as `u64`. Frame associated data is
`info || u64(frame number) || u32(uncompressed length) || u32(zlib length)`. The one terminal
frame uses two zero lengths and the GCM tag over empty plaintext at the next frame number. It MUST
be followed immediately by EOF. Readers MUST reject invalid lengths, failed frame authentication,
missing or repeated terminal frames, trailing bytes, and zlib streams that fail to end exactly
after consuming the authenticated compressed bytes and producing the declared output size.
Decoded limits are 64 MiB for receiver analysis and 32 GiB for manual-export analysis. Browser
preview may impose a smaller decoded limit. No record becomes publishable until the final frame
and the full document checks succeed.

### Single-message body (`PTCEXP01`)

Use `context` directly as HPKE `info` and as document AES-256-GCM associated data. The body is
the encrypted JCS document followed by one 16-byte tag at EOF. The body length exceeds 16 bytes.

### Authenticated document

The decrypted bytes are one JCS `particeps-research-bundle-v1` object with exactly
`bundle_id`, `bundle_kind`, `configuration`, `configuration_sha256`, `configuration_signature`,
`event_source_registry_sha256`, `experiment`, `exported_at_utc_millis`, `format`, and `producer`.
`format` is exactly `"particeps-research-bundle-v1"`; `bundle_id` and
`configuration_sha256` repeat the authenticated outer identities; `bundle_kind` is
`"manual_export"` or `"automatic_upload"`; `configuration` is byte-for-byte equivalent after JCS
to the signed object; `configuration_signature` is exact `{signature, signer_key_id}`; and
`event_source_registry_sha256` is the lowercase SHA-256 published in
[`generated/event-source-registry.sha256`](generated/event-source-registry.sha256). `producer` is
exact `{client_version, platform}` with a positive decimal client version and the signed platform.

The `experiment` object has exactly `assigned_participant_id`, `commit_count`, `commits`,
`configuration_id`, `durable_through_commit`, `evaluated_through_commit`, `event_count`,
`experiment_id`, `first_commit_sequence`, `last_commit_sequence`, `lifetime_data_event_count`,
`next_commit_sequence`, `participant_instance_id`, `retained_from_commit`, `state`, and
`uploaded_through_commit`. All counts, watermarks, and sequences here are canonical decimal
strings. `commits` contains a non-empty complete range;
`commit_count = last_commit_sequence - first_commit_sequence + 1 = commits.length`, and the first
and last entries carry those sequence values. `event_count` is the sum of the events in those
commits; it may be zero. Export and retention MUST split only at commit boundaries.

`state` is exactly one of `IMPORTED`, `CONFIG_VERIFIED`, `CONSENT_PENDING`, `ACCESS_SETUP`,
`READY`, `ACTIVATING`, `RUNNING`, `PAUSING`, `PAUSED`, `COMPLETED`, or `WITHDRAWN`. Lifecycle
history is represented only by typed `study_runtime.v1` events in the commit chain. The scalar
state is a replay checkpoint, not a second history.

Each EngineCommit has exactly `commit_sequence`, `commit_sha256`, `committed_at`,
`consumed_pending_input_sha256`, `events`, `input_kind`, `mutations`, `previous_commit_sha256`,
`resulting_checkpoint_sha256`, `source_observations`, and `successor_projection`.
`commit_sequence` is positive and contiguous across the exported range; commit 1 uses 64 zeroes as
its predecessor, and every later commit names the preceding `commit_sha256`. `input_kind` is one of
`SOURCE_OBSERVATION`, `LIFECYCLE_COMMAND`, `TIMER_WAKE`, `RANDOM_SELECTION`, `ACTION_RESULT`,
`UPLOAD_ACKNOWLEDGEMENT`, `RESOURCE_RESULT`, `SAFETY_FAILURE`, or `RECOVERY`.

The reducer batch reconstructed from one SourceObservation or EngineCommit is an indivisible
semantic boundary. It first consumes every ordered input into condition state, then evaluates the
complete resource-binding vector and allocates desired generations exactly once. A transport or
analysis replay may partition a stream only between these boundaries; it MUST NOT split one
observation/commit or reconcile resources after an intermediate event. Consequently, a delayed
foreground-enter/exit pair that ends in the previously applied profile creates neither a resource
change nor an unapplied desired-generation increment.

Reducer order is `RecordedEvent.sequence_number`, not manifest order, producer ordinal, or source
time. In an ordinary commit, non-empty observation ranges follow `observation_sequence` order. In a
pending-consuming resource barrier, manifests preserve admission and producer continuity as the
eventful causal `NORMAL` observation first, followed by pre-drain `NORMAL` observations and then
`BARRIER_FLUSH` observations. Their event ranges use the one intentional rotation: every eventful
pre-drain/flush range first, in manifest order, and the causal range last. Zero-event coverage does
not enter the reducer order. A reader MUST reject every other range permutation and MUST reject
this rotation when `consumed_pending_input_sha256` is null.

Reducer-input reconstruction is closed by `input_kind` (runtime/audit events not listed here are
side-effect evidence, not implicit inputs):

`study_runtime.v1` lifecycle output events—including `STUDY_STARTED`, `STUDY_RESUMED`, and
`STUDY_RUNNING`—record the result of lifecycle reduction. They do not themselves reconstruct an
event input and cannot create a second transition or automation match.

A lifecycle event names the transition from its `previous_state` to its `current_state`. A
`STUDY_SAFETY_PAUSE_REQUESTED` whose `previous_state` and `current_state` are both `PAUSING` names
none. Only a `SAFETY_FAILURE` or `RECOVERY` commit of a study whose reducer lifecycle is already
`PAUSING` records it: a safety pause after the stop's resource release failed, or the recovery of a
process that died while `PAUSING`. That commit reduces only the `PAUSED` transition that follows.

- `SOURCE_OBSERVATION` carries an ordered collector-event batch, a single quality-gap input with
  no collector event, or an empty post-commit barrier/coverage batch;
- `LIFECYCLE_COMMAND` is side-effect-only and empty, or carries an optional collector-event prefix
  followed by exactly one lifecycle input;
- `TIMER_WAKE` is side-effect-only and empty, or carries an optional collector-event prefix
  followed by exactly one timer-due or clock-discontinuity input. The runtime-owned signed-duration
  deadline instead carries one or two lifecycle inputs; when the deadline is first observed across
  a wall-clock discontinuity, one clock-discontinuity input precedes the first lifecycle input;
- `RANDOM_SELECTION` carries exactly one timer-materialized input;
- `ACTION_RESULT` and `UPLOAD_ACKNOWLEDGEMENT` carry no reducer input;
- `RESOURCE_RESULT` carries no reducer input or exactly one lifecycle input, without collector
  events;
- `SAFETY_FAILURE` carries one or two lifecycle inputs, without collector events; and
- `RECOVERY` carries an optional collector-event prefix, then exactly one quality-gap input,
  followed only by lifecycle inputs.

A reader MUST reject a commit whose authenticated kind and reconstructed input shape differ, even
when its supplied checkpoint and digest are mutually self-consistent.

An event has exactly `condition_epoch_id`, `event_type`, `fields`, `observed_time`,
`schema_version`, `sequence_number`, and `source_id`. `schema_version` is a JSON integer; sequence
is a positive decimal string; `condition_epoch_id` is an explicit UUIDv4 string or `null`; and
`fields` is a sorted string-to-string object. `observed_time` is exact
`{boot_session_id, elapsed_realtime_nanos, wall_time_utc_millis}`. The identity
`(source_id, schema_version, event_type)`, exact field set, valid typed wire values, encoded bound,
exportability, and emission authority MUST match the event-source registry. Integer and boolean
fields therefore remain strings on the event wire. Decimal floats MUST match
`[+-]?(?:(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?)`, parse as finite binary32 or
binary64 as declared, and obey registry bounds. Missing fields, extra fields, `NaN`, infinities,
hexadecimal values, and unknown events fail the bundle rather than becoming generic rows. A
`json_string` field accepts strict JSON without requiring JCS whitespace/member order, but duplicate
object member names at any nesting level are invalid.

Signed automation predicate literals are stricter than the float event wire: a float literal MUST
use the exact Java `Double.toString` spelling of its finite binary64 value. Reducers parse an
admitted event value with the decimal wire grammar above, parse the signed literal canonically,
and compare the resulting numeric values. This preserves a unique signed configuration without
rejecting another declared decimal spelling from an event producer.

Each collector submission has one SourceObservation with exactly `admission_kind`,
`condition_epoch_id`, `coverage`, `encoded_sha256`, `event_count`, `first_event_sequence`,
`last_event_sequence`, `observation_sequence`, `producer_ordinal`, `resource_generation`,
`schema_version`, and `source_id`. `event_count` is a JSON integer in 0–4,096; schema version is a
JSON integer; generation, ordinal, observation sequence, and nullable event-range endpoints are
decimal strings. A non-empty observation owns exactly one contiguous range of collector events in
the same commit, all with the observation's source, schema, and epoch, and no collector event may
be unowned or owned twice. A zero-event coverage advance has null endpoints and non-null exact
`{clock_basis, end_exclusive, start_inclusive}` half-open coverage. Retrospective sources always
carry coverage. Producer ordinals are contiguous within a resource generation; coverage is
contiguous within one generation and clock basis. Manifest sequence and owned event-range order
are identical except for the exact pending-barrier rotation defined above; contiguous ownership is
still complete and unique in either case.

`mutations` contains sorted exact `{canonical_value, component_id, component_kind, operation}`
objects. `operation` is `UPSERT` with a non-null canonical component value or `REMOVE` with null.
The closed component kinds, in canonical mutation order, are `AUTOMATION_CHECKPOINT`, `TIMER`,
`STUDY_DEADLINE_TIMER`, `RESOURCE_AUDIT_TIMER`, `ACTION_INVOCATION`,
`UPLOAD_ACKNOWLEDGEMENT`, `RESOURCE`, and `RESOURCE_CLEANUP`. `RANDOM_SELECTION` is an
`EngineInputKind`, never a component kind: its durable materialization updates the `TIMER` and
`AUTOMATION_CHECKPOINT` components in the same commit. `TIMER` contains only automation-reducer
timers and MUST equal the timer map in the automation checkpoint.
`STUDY_DEADLINE_TIMER` and `RESOURCE_AUDIT_TIMER` are distinct runtime-owned timer classes and
MUST NOT be inserted into that checkpoint map. The canonical values are durable reducer
inputs/state, not UI state; a reader that cannot decode the current component codec MUST reject
instead of skipping it.

Every commit upserts its complete `AUTOMATION_CHECKPOINT`. Its evaluated-through sequence counts
reducer inputs, not commits. A commit advances it by exactly the number of reducer inputs
reconstructed from that commit, so it never decreases, advances by at most the commit's event
count, and never exceeds `next_event_sequence - 1`. It is unrelated to the projection's
`evaluated_through_commit`, which equals the commit sequence. Commit 1 starts from 0. Commits
whose successor is a setup state (`IMPORTED` through `READY`) precede the first reducer input and
carry the empty checkpoint: evaluated-through 0, lifecycle `READY`, no study start, zero clocks,
and no latch, presence, held, prior, window, sequence, activation, cooldown, desired-resource,
timer, timer-generation, or materialization entry. Every other commit has a positive
evaluated-through sequence and exactly one desired-resource entry per signed stateful resource. A
reader that does not replay the reducer MUST still check these bounds, and that the sequence is 0
exactly in setup states.

`STUDY_DEADLINE_TIMER` has the single component ID `study-duration` and the
`durable-timer-v1:` codec. Its timer ID is the lowercase SHA-256 of the NUL-separated sequence
`particeps-study-deadline-timer-v1`, configuration SHA-256, `study-duration`, and
`study-deadline`. Its owner and producer are respectively `study-duration` and `study-deadline`;
it has a `SAME_BOOT_MONOTONIC` target, the signed-duration UTC deadline as logical wall evidence,
and no expiry. The initial generation is 1 and each trustworthy boot or wall-clock re-anchor
increments it. A started nonterminal study with remaining signed duration MUST retain exactly one
such component, with one exception. The commit that records `STUDY_COMPLETE_REQUESTED` or
`STUDY_WITHDRAW_REQUESTED` from `RUNNING` and enters `PAUSING` retires it: `LIFECYCLE_ENDED` for a
participant command, `FIRED` for the deadline. The study then holds none while it stays `PAUSING`
or `PAUSED`, until its terminal commit or the next commit that re-anchors the study clock: a
`RECOVERY`, a Start or Resume commit that enters `ACTIVATING`, or a commit that records a
`WALL_CLOCK_CHANGED` gap while paused. That commit re-arms it. A stop that does not finish, as
after a failed resource release, therefore leaves the study `PAUSED` without a deadline until such
a commit. With no deadline to replace, the re-armed timer has generation 1 under the same timer ID,
so its identity and generation can repeat those of the retired timer. A reader binds deadline
events to the durable component before and after each commit, never to generations seen earlier in
the chain. Terminal state MUST retain none.

The study-deadline timer events of a commit carry that commit's envelope epoch, like every other
event of the commit (see generic condition epochs below). Its `TIMER_RETIRED` reason is the first
of these that applies:

- `FIRED` in the commit that records its `TIMER_DUE`, including the `TIMER_WAKE` commit in which the
  deadline is first seen across a wall-clock change and that therefore also records a
  `SOURCE_QUALITY_GAP`;
- `QUALITY_GAP_RESET` in a `RECOVERY` commit or in any other commit that records a
  `SOURCE_QUALITY_GAP`;
- `LIFECYCLE_ENDED` in a `LIFECYCLE_COMMAND`.

It retires in no other commit.

`RESOURCE_CLEANUP` is the bounded ledger for an applied or attempted resource state that the
runtime could not yet prove inactive during fail-closed containment. Its component ID is the
lowercase `<kind>:<source_id>` resource key. Its canonical `resource-cleanup-v1:` payload is the
version-1 binary sequence `int(1)`, uppercase resource kind, source ID, canonical unsigned-decimal
desired generation, signed profile ID, and signed expected-profile SHA-256, with every string
encoded by the Protocol length-prefixed UTF-8 primitive. It is attempted identity, not an applied
receipt: the same key MUST retain a `RESOURCE` component as the last trusted state.

A cleanup component exists only while the successor is `PAUSED` with no active condition epoch.
The first containment commit is `SAFETY_FAILURE` or `RECOVERY`; it preserves any pre-existing
same-key `RESOURCE` bytes exactly. Initial activation failure may instead first materialize that
key as `INACTIVE`. Pending cleanup entries and their trusted resources remain immutable across
ancillary paused commits. Cleanup success is one `RESOURCE_RESULT` commit that removes every
pending `RESOURCE_CLEANUP` and upserts every signed resource key as `INACTIVE`, using the reducer's
current desired generation. It cannot open admission, activate an epoch, or transition to
`ACTIVATING`, `RUNNING`, or a terminal state. A complete replay ending in `PAUSED`, `COMPLETED`, or
`WITHDRAWN` is publishable only when no cleanup entry remains and the complete signed resource
vector is inactive.

`successor_projection` has exactly `active_condition_epoch`, `clock_checkpoint`,
`evaluated_through_commit`, `lifetime_data_event_count`, `next_commit_sequence`,
`next_event_sequence`, `next_observation_sequence`, `retained_from_commit`, `revision`,
`source_checkpoints`, `state`, and `uploaded_through_commit`. `revision` equals the containing
commit sequence, `next_commit_sequence = revision + 1`, and the next event/observation sequences
cover the commit's complete ranges. `source_checkpoints` is an object keyed by source ID; each
value is exact `{coverage, cursor, next_producer_ordinal, resource_generation, source_id}` and the
key MUST equal the embedded source ID. A non-null `clock_checkpoint` is exact
`{active_running_elapsed_nanos, anchor, calendar_elapsed_nanos, deadline_utc_millis,
deadline_utc_trusted, zone_id}`. `zone_id` is the canonical IANA `ZoneId` authenticated at that
commit; a system time-zone change is represented by a durable clock-discontinuity reducer input,
never inferred from a timer selection. A non-null `active_condition_epoch` is exact
`{activated_at, applied_resource_vector_sha256, configuration_sha256, id}`.

Within a commit, a source checkpoint's `resource_generation` is that of the source's last
observation, and its `next_producer_ordinal` is one more than that observation's
`producer_ordinal`. Its `coverage` is that observation's coverage, or the prior coverage when the
observation has none. A source with no observation carries its checkpoint unchanged. `cursor` is
the retrospective collector's opaque resume token, `null` or at most 4,096 characters, which
readers MUST NOT interpret. It changes only in a commit that carries that source's
`BARRIER_FLUSH` observation, where it is the value the completed flush returned; otherwise it
carries over. A `BARRIER_FLUSH` observation belongs to a retrospective source
(a collector with at least one `POLL`-delivered event), carries coverage, occurs at most once per
source in a commit, follows every `NORMAL` observation in ascending source-ID order, and occurs
only in a commit that records `CONDITION_EPOCH_DEACTIVATED` for its epoch.

A `RECOVERY` commit records exactly one `SOURCE_QUALITY_GAP`, whose reason is `PROCESS_RECOVERY`,
and no other commit kind records that reason. A commit that records a gap with reason
`PROCESS_RECOVERY` or `WALL_CLOCK_CHANGED` removes every retrospective source's checkpoint from its
successor projection, restarting that source's coverage and cursor. It carries no retrospective
observation, except the observations of a staged pending input that a `RECOVERY` commit consumes.

`TIMER_SCHEDULED`, `TIMER_DUE`, and `TIMER_RETIRED` all repeat the timer's immutable clock-domain
target, not the time at which a worker happened to run. `CALENDAR_TIME` is encoded as
`ResearchTime(target_utc_millis, 0, "calendar-time")`; `ACTIVE_RUNNING_TIME` as
`ResearchTime(0, target_active_elapsed_nanos, "active-running-time")`; and
`SAME_BOOT_MONOTONIC` as the recorded logical wall deadline, target elapsed-realtime nanos, and
target boot-session ID. WorkManager carries only timer ID and generation; after waking, the runtime
resolves and verifies the durable timer target before producing `TIMER_DUE`.

`TIMER_RETIRED.retirement_reason` is fixed by the commit. For an automation-reducer timer it is the
first of these that applies:

- `QUALITY_GAP_RESET` in a `RECOVERY` commit;
- `LIFECYCLE_ENDED` in a `SAFETY_FAILURE` commit, or in any commit whose reducer inputs include the
  `PAUSING` lifecycle transition, that is, a commit with a `study_runtime.v1` lifecycle event whose
  `current_state` is `PAUSING` and whose `previous_state` is not (a stop from `RUNNING`, the
  deadline stop, or the deadline first seen across a wall-clock change);
- `QUALITY_GAP_RESET` in any other commit that records a `SOURCE_QUALITY_GAP`;
- `FIRED` in a `TIMER_WAKE` commit that carries an automation `TIMER_DUE` and closes no epoch;
- `CANCELLED` otherwise. This includes the commit that opens a resource barrier, whose due timer
  therefore retires `CANCELLED`, as well as activation, a terminal command from `PAUSED`, a random
  selection, and a source observation.

The study-deadline reasons are defined with its component above.

The automation-timer `TIMER_SCHEDULED` and `TIMER_RETIRED` events of a commit render the timer
intents of its reducer batch. The reducer removes duplicate intents and orders them by timer ID,
retirements before schedules, otherwise in the order produced. A commit records exactly one of two
renderings, in that order:

- **Complete:** every intent. A retirement is written as the prior durable timer under its ID, and
  omitted when the prior map holds none. A schedule is written as its timer.
- **Net:** only a retirement of the prior durable timer at that generation that the resulting map
  no longer holds unchanged, and a schedule of a timer that the resulting map holds and the prior
  map did not.

The two coincide for a single-input batch. A `TIMER_DUE` or `TIMER_RETIRED` names the prior
durable timer under its ID, and a `TIMER_SCHEDULED` generation exceeds the prior generation under
its ID. A commit without reducer input records no automation-timer schedule or retirement. A
reader that replays the reducer MUST reject any other rendering, including a mixture of the two.
The `TIMER` components still equal the resulting checkpoint map.

The admission gate independently enforces the `STUDY_DEADLINE_TIMER` target as an exclusive
same-boot boundary: an observation at or after that elapsed-realtime nanosecond is rejected even
when WorkManager runs late. A due wake atomically retires the deadline and drives
`STUDY_COMPLETE_REQUESTED` / `STUDY_COMPLETED` with `STUDY_DURATION_ELAPSED`; no later collector
event is needed. If a wall-clock discontinuity crosses the deadline, the runtime closes admission,
discards all retrospective cursors and backlog, resets session condition state, closes the epoch,
and completes without a retrospective flush. A paused reboot may replace the timer only after a
trusted UTC re-anchor and records a quality gap; without trusted UTC it stays fail-closed `PAUSED`.

### Commit and observation digests

Both digests use a language-neutral binary preimage. `int` is four-byte big-endian, `long` is
eight-byte big-endian, `boolean` is one byte (`00` or `01`), and `string` is an `int` UTF-8 byte
length followed by those bytes. `nullable(x)` is a presence boolean then `x` when present;
`list(x)` is an `int` count followed by each entry. Enums are their uppercase names as strings.
Maps are sorted by key.

`commit_sha256` is SHA-256 over the following values, excluding `commit_sha256` itself:

```text
string("particeps-engine-commit-v1")
long(commit_sequence)
string(previous_commit_sha256)
string(input_kind)
nullable(string(consumed_pending_input_sha256))
list(source_observations, observation)
list(events, event)
list(mutations, mutation)
time(committed_at)
projection(successor_projection)
string(resulting_checkpoint_sha256)
```

The nested encodings are exact and ordered:

- `observation`: long observation sequence, string source ID, int schema version, long generation,
  string admission kind, long producer ordinal, string epoch UUID, int event count, nullable long
  first/last event sequences, nullable coverage, string encoded digest;
- `event`: long event sequence, string source ID, int schema version, string event type, time,
  nullable string epoch UUID, sorted fields count followed by each string key/value;
- `mutation`: string component kind, string component ID, string operation, nullable canonical value;
- `time`: long wall UTC millis, long elapsed-realtime nanos, string boot-session ID;
- `coverage`: string clock basis, string inclusive start, string exclusive end;
- `projection`: string state; long revision and next commit/observation/event sequences; sorted source
  checkpoint map count, each string map key then string embedded source ID, long generation, long
  next ordinal, nullable coverage and cursor; nullable clock checkpoint; nullable condition epoch;
  then long lifetime-data count, uploaded watermark, evaluated watermark, and retained floor;
- `clock checkpoint`: long calendar elapsed, long active-running elapsed, time anchor, long UTC
  deadline, boolean trust flag, then canonical IANA zone-ID string;
- `condition epoch`: string UUID, string configuration digest, string applied-resource-vector digest,
  then activation time.

`SourceObservation.encoded_sha256` independently binds the producer submission before sequence
assignment. It is SHA-256 over:

```text
string("particeps-source-observation-v1")
string(source_id)
int(schema_version)
long(resource_generation)
long(producer_ordinal)
string(condition_epoch_id)
boolean(coverage_present)
[coverage when present]
int(event_count)
for each event in order:
  string(event_type)
  long(wall_time_utc_millis)
  long(elapsed_realtime_nanos)
  string(boot_session_id)
  int(sorted_field_count)
  each string(field_name), string(field_value)
```

Generic condition epochs are opened and closed only by `study_condition.v1` activation and
deactivation events. Both event envelopes carry the same UUID as their `condition_epoch_id` field.
A commit records at most one of the two events. All of its events carry one envelope epoch: the
epoch it activates when it records `CONDITION_EPOCH_ACTIVATED`, and otherwise the epoch active in
its predecessor's projection, or `null` when there is none. Every event of the commit that closes
an epoch therefore carries that epoch, including lifecycle, timer, and study-deadline events
recorded after `CONDITION_EPOCH_DEACTIVATED`, while its successor projection has no active epoch.
Epochs MUST NOT overlap. Every collector event and SourceObservation belongs to the currently
active epoch; its projection ID, signed-configuration digest, and complete applied-resource-vector
digest MUST agree with the audit events. Missing, orphan, overlapping, or digest-divergent epochs
fail closed.

An epoch event's `boundary_research_time` equals its `observed_time`. A deactivation boundary lies
in the activation's boot session, except that a `RECOVERY` commit that closes an epoch with
`PROCESS_RECOVERY_UNPROVEN` closes it at the recovery instant: the observed time of that commit's
`PROCESS_RECOVERY` gap, which may lie in a later boot session. The commit's `committed_at` is the
reducer clock's anchor and can differ from the recovery instant: when the study clock cannot be
advanced across a reboot, as when no trusted UTC reading is available, it keeps the prior boot's
anchor. An epoch closed by recovery in a later boot has no monotonic upper bound, and its
wall-clock upper bound is the recovery instant, which is not before the activation.

An epoch's source interval runs from its preparation bound to its deactivation boundary. The
preparation bound is the later of the preceding epoch's deactivation boundary and the
`committed_at` of the latest commit that entered `ACTIVATING`, and it is never after `activated_at`.
Collectors start, or resume across a resource barrier, before the activation commit. Retrospective
coverage attributed to an epoch may therefore begin at the preparation bound, never earlier, and
never ends after the deactivation boundary. Coverage never runs backwards, and it is empty only in
one shape: a zero-event `BARRIER_FLUSH` whose `SOURCE_WALL_TIME` coverage is `[t, t)`, where `t` is
the wall time of the commit's deactivation boundary. A retrospective collector writes it when the
barrier falls on its query start, as when a pause lands in the same millisecond as its last poll;
the flush still stores the collector's cursor.

An `interventions.v1` event names its occurrence by `occurrence_id`, the invocation ID of an
`ACTION_REQUESTED`. It repeats that request's automation (`trigger_id`), intervention, and
logical-time wall (`scheduled_for_utc_millis`). It belongs to the epoch in whose envelope that
`ACTION_REQUESTED` was recorded, even when it is admitted under a later epoch or under none; an
`ACTION_REQUESTED` always has a non-null envelope. Its scheduled time is the occurrence's logical
time and need not lie inside that epoch: a timer that falls due during a pause and fires after
Resume keeps its logical deadline.

For the Protocol v1 traffic actuator, the runtime maintains exactly one
`RESOURCE_AUDIT_TIMER` while `actuator:traffic-shaping.v1` is applied in an active epoch. Its
canonical timer value uses the `durable-timer-v1:` codec, a `SAME_BOOT_MONOTONIC` target exactly 60
seconds after its committed schedule observation, a matching wall deadline, no expiry, and the
producer key `resource-audit:actuator:traffic-shaping.v1`. Its lowercase SHA-256 identity is the
NUL-separated digest of, in order:

```text
"particeps-resource-audit-timer-v1"
configuration_sha256
"traffic_shaping.v1"
"ACTUATOR"
"traffic-shaping.v1"
resource_generation
profile_id
applied_profile_sha256
condition_epoch_id
causal_sequence
boot_session_id
target_elapsed_realtime_nanos
```

Activation ordering is `CONDITION_EPOCH_ACTIVATED`,
`TRAFFIC_SHAPING_PROFILE_APPLIED`, `TIMER_SCHEDULED`. A due commit orders `TIMER_DUE`, one
`TRAFFIC_SHAPING_SNAPSHOT` with reason `PERIODIC`, `TIMER_RETIRED` with reason `FIRED`, then the
successor `TIMER_SCHEDULED`. An epoch boundary orders the exact counter snapshot with reason
`EPOCH_BOUNDARY`, `TRAFFIC_SHAPING_PROFILE_REMOVED`, `TIMER_RETIRED`, then
`CONDITION_EPOCH_DEACTIVATED`. The snapshot and removal carry the same resource generation,
profile, VPN generation, counters, and epoch evidence.

Two containment closes are the exceptions to this ordering. Each records no `traffic_shaping.v1`
event, retires the resource-audit timer before `CONDITION_EPOCH_DEACTIVATED`, upserts the
`APPLIED` traffic `RESOURCE` receipt unchanged as cleanup-pending truth, and ends `PAUSED` with no
active epoch. A later cleanup-finalization `RESOURCE_RESULT` commit records every signed resource
`INACTIVE`.

- A `RECOVERY` commit that closes an epoch deactivates it with `PROCESS_RECOVERY_UNPROVEN` and
  retires the timer with `QUALITY_GAP_RESET`, because the recovering process cannot audit a
  profile applied by the process that died. It upserts every `RESOURCE` receipt unchanged. No
  `RECOVERY` commit records a `traffic_shaping.v1` event.
- A `SAFETY_FAILURE` commit whose boundary audit could not read verified counters, as after the
  VPN was revoked or replaced while `RUNNING`, deactivates the epoch with `SAFETY_PAUSED` and
  retires the timer with `LIFECYCLE_ENDED`. A `SAFETY_FAILURE` whose audit succeeds follows the
  epoch-boundary ordering above.

Recovery MUST NOT recreate a resource-audit timer or open an epoch; a participant must resume
explicitly.

The reader checks framing and bounds, opens the HPKE key, and authenticates the complete content
before processing the document. It can check commit digests, predecessors, and projection continuity
while parsing the canonical JSON. Acceptance requires exact JCS bytes, repeated outer identities,
the embedded configuration digest and Ed25519 signature, the registry digest, platform and client
requirements, and a complete commit range. It also requires every commit, event, observation,
mutation, checkpoint, automation, and condition epoch check defined above. The reader publishes
no plaintext-derived record before every check succeeds.

## Automatic upload request

The receiver exposes one endpoint chosen at deployment. The request is `POST`; redirects are
forbidden. It has a fixed `Content-Length`, no `Transfer-Encoding`, and an immutable encrypted
body staged before HTTP starts. Receivers accept `PTCEXP02` and existing `PTCEXP01` uploads. The
exact request headers are:

| Header | Value |
| --- | --- |
| `Content-Type` | `application/vnd.particeps.research-bundle` |
| `Content-Length` | canonical decimal body byte count, at most 33,554,432 |
| `Content-Digest` | RFC 9530 `sha-256=:<padded standard-base64 digest>:` |
| `X-Particeps-Bundle-Format` | `particeps-research-bundle-v1` |
| `X-Particeps-Bundle-Id` | lowercase bundle UUID |
| `X-Particeps-Commit-Count` | canonical positive decimal count |
| `X-Particeps-Commit-From` | canonical decimal exact first commit |
| `X-Particeps-Commit-To` | canonical decimal exact last commit |
| `X-Particeps-Configuration-SHA256` | 64 lowercase hex characters |
| `X-Particeps-Event-Count` | canonical decimal count |
| `X-Particeps-Researcher-Key-Id` | researcher key ID |

This vocabulary is the media type, the bundle format, and the eight routing header names. It is
the one part of Protocol v1 whose producer is in one language and whose only reader is in another.
It is therefore also in `conformance-vectors.json` as `valid.upload_request`, and both sides assert
against that fixture rather than against their own constants. Asserting against your own constant
proves only that you are self-consistent, which is exactly what a half-applied rename is.

The routing headers are untrusted claims. The receiver checks their syntax, internal range/count
arithmetic, body length/digest, and equality to the parseable outer bundle ID, configuration
digest, and researcher key ID. It cannot authenticate the encrypted participant or commit claims
and MUST NOT describe them as authenticated.

The body and every header are fixed for all attempts of one staged bundle. Clients disable
automatic redirects and transport-library request replay. Only I/O failure, 408, 425, 429, and 5xx
are retryable. `202 Accepted`, redirects, every other 4xx, malformed receipts, and receipt mismatch
are terminal delivery failures; they do not stop collection.

## Receiver write and receipt

The receiver streams the bounded body directly into a new R2 object whose key is the lowercase
bundle UUID. It verifies SHA-256 during the write, uses a create-only conditional write, and returns
success only after R2 durability is confirmed.

- New immutable object: `201 Created`.
- Existing object with identical byte count, content digest, configuration digest, key ID, and
  claimed range/count metadata: `200 OK`, with the original receipt bytes.
- Existing bundle ID with any mismatch: `409 Conflict`; it is never overwritten.

A success body is JCS JSON with `Content-Type: application/json` and exactly the following members
(shown expanded for readability; response bytes are compact JCS):

```json
{
  "bundle_id": "550e8400-e29b-41d4-a716-446655440000",
  "byte_count": "1234",
  "commit_count": "1",
  "configuration_sha256": "64 lowercase hex characters",
  "event_count": "1",
  "first_commit_sequence": "1",
  "last_commit_sequence": "1",
  "sha256": "64 lowercase hex characters"
}
```

Both `201 Created` and exact-replay `200 OK` return this same canonical eight-member receipt:
`bundle_id`, `byte_count`, `commit_count`, `configuration_sha256`, `event_count`,
`first_commit_sequence`, `last_commit_sequence`, and `sha256`. There are no other members.

Those two responses are also the only ones that may advance the client's uploaded-through
watermark, and only when every receipt value matches its durable outbox manifest exactly. `202
Accepted`, any other `2xx`, a redirect, `409 Conflict`, any other `4xx`, a malformed receipt, and a
receipt that mismatches the manifest never advance it. The watermark never moves backwards.

Receive time, researcher key ID, and claimed commit range may additionally be retained as untrusted R2
custom metadata; they are not added to the receipt JSON.

The receiver has no list, download, delete, administration, decryption, private-key, D1, Queue, KV,
Durable Object, dashboard, or runtime-configuration path. Deployment-time allowlists, WAF/rate
limits, R2 lifecycle rules, and minimal S3 read credentials are operational controls, not protocol
extensions.

## Conformance

Every implementation must consume the shared valid and hostile corpus in this directory. The
corpus must cover Unicode JCS ordering, integral bounds, raw-key encodings, signature input, HPKE
labels and wrong contexts, malformed lengths, wrong outer/inner identities, body tampering,
registry binding, complete commit ranges, commit/checkpoint/predecessor digests, event contracts,
SourceObservation ranges/digests/ordinals, generic condition epochs, and trailing bytes. It must
also cover the valid causal-first-manifest/barrier-event rotation, rejection of arbitrary range
permutations, rejection of flat-event documents, pre-v1 encodings, and the retired Android Data
Collector identity: the `ADCCFG01` and `ADCEXP01` magics, the `research-bundle-v1` bundle format,
and the `adc://join/v1` scheme. The two legacy classes are named separately because an
implementation can reject one while accepting the other. Absence of a vector is not permission to
accept an unspecified encoding.

Real runtime output is part of the valid corpus.
[`particeps-analysis/tests/fixtures/runtime-bundles/`](../../particeps-analysis/tests/fixtures/runtime-bundles/)
holds byte-for-byte `PTCEXP01` exports written by the v1.0.0-rc.13 pilot build (4010b55) and by
the current runtime, encrypted to the public INSECURE demonstration HPKE key. Some come from the
RC13 app on an emulator; the others come from the RC13 runtime on the JVM with scripted platform
doubles, including runs that inject the platform failures RC13 contains: a revoked VPN whose
counters cannot be read, a failed resource release, process death while `PAUSING`, and a reboot
without trusted UTC. Its `manifest.json` pins each file's digest and expected contents, and
`PROVENANCE.md` records how each was produced. Every reader MUST accept all of them.

The Kotlin `ResearchBundleVerifier` and the TypeScript browser reader do not replay the reducer.
They enforce the rules above that need no replay: the reducer cursor's bounds and the setup
checkpoint; the complete `AUTOMATION_CHECKPOINT` upsert; one envelope epoch and at most one epoch
transition per commit; an epoch event's boundary at its observed time, the recovery close as
unproven `PAUSED` containment at the recovery instant, and only that close in another boot; no
traffic event in a `RECOVERY` commit; the barrier-flush shape and the opaque cursor; the single
`PROCESS_RECOVERY` gap and the retrospective checkpoints it removes; and coverage that never runs
backwards and is empty only as the barrier flush at the close. `particeps-analysis` enforces every
rule in this document, including those that need reducer replay or whole-chain state: the
reducer's checkpoint, timer renderings, and retirement reasons; the study-deadline component and
its re-arm; lifecycle transitions such as the `PAUSING` safety request; epoch source intervals from
the preparation bound; intervention binding to its request; and traffic audit ordering with its
containment exceptions. A bundle that a non-replaying reader verifies can therefore still be
quarantined by the analyzer, which names the failing rule.

The Python analyzer inventories and materializes each fixture to Parquet in
`test_runtime_bundle_fixtures.py`, and `test_runtime_bundle_mutations.py` requires one-shape
mutations of them to fail with the message of the rule that owns the mutated shape. The Kotlin
`ResearchBundleVerifier` verifies each one in `researcher-tools`' `RuntimeBundleFixtureTest`,
together with each retained range that starts at a recovery or a condition-epoch boundary, and
`ResearchBundleVerifierRulesTest` in `core/export` rejects one shape at a time for each rule it
enforces. The TypeScript browser reader opens the same bundles and retained ranges in
[`runtime-bundles.spec.ts`](../../tools/conformance/typescript/runtime-bundles.spec.ts), which also
requires one-shape mutations of the cursor, barrier-flush, recovery-gap, envelope-epoch,
epoch-boundary, recovery-close, checkpoint-part, and empty-coverage shapes to fail. CI also runs
the current runtime through a pilot-shaped week (`RealRuntimeBundleInteropTest` in
`core/study-application`) and requires both the Kotlin verifier and the Python analyzer to accept
every export it writes. The rules those fixtures exercise are verification rules, not wire rules;
they change no conformance-vector bytes and need no regeneration of the deterministic corpus.

The join-link corpus is consumed by Kotlin and TypeScript, the two implementations that create or
open join links. Python analysis has no join-link entrypoint and never parses a join link.
`tools/validate_protocol_vectors.py` does read the corpus, but only to check the fixtures
themselves: closed-world shape, corpus identity, digest and fingerprint spelling, ASCII, and the
4,096-byte limit. That is not an implementation of the join-link grammar, and it proves nothing
about the profile rules above.

Validate the checked-in sources with:

```sh
python3 tools/event_source_registry.py check
python3 -m unittest tools.tests.test_event_source_registry
python3 tools/validate_protocol_vectors.py
python3 tools/retired_identity_audit.py
```

The last of those is what keeps the retirement above from decaying into a convention. It searches
every tracked file for the retired spellings and fails on any that is not in its reviewed
allow-list. A hostile fixture therefore cannot quietly become a live constant, and a new one cannot
be added without saying in writing why it must carry an old name. It also pins the Android
`applicationId`, the single value that decides whether an install is the same application.
[CHANGELOG.md](../../CHANGELOG.md) records the moves of that value, and what each one asks of
someone who already installed a release.

After deliberately changing a wire rule, regenerate the deterministic corpus with
`node tools/generate_protocol_vectors.mjs` and make every language consumer pass the new bytes in
the same change.

## Implementation map

For the join path, Web authoring is in `web/src/lib/particeps/join.ts` and
`web/src/routes/researcher/JoinLinkPanel.svelte`; the shared parser is
`core/protocol/.../JoinLink.kt`; Android staging is
`app/.../platform/JoinArtifactDownloader.kt`; the `particeps://join/v1` intent enters through
`app/.../MainActivity.kt`; and digest → signature → fingerprint binding is enforced by
`core/study-application/.../StudyApplication.kt`. The adjacent tests and shared
`join-link-vectors.json` are the executable map. Automatic upload instead follows the outbox and
HTTP adapter named in the repository README; receiver and offline analysis each have their own
README code map.

### Participant-relative study windows

`study_local_window` is a state condition with exactly `type`, `first_day`, `last_day`,
`start_local_time`, and `end_local_time`. Days are integers in 1–366 with first <= last;
times are zero-padded HH:mm, start < end, with no overnight window. Day 1 is the study-start
instant interpreted in the reducer input's observed device zone. Each eligible date resolves a
half-open [start, end) interval; nonexistent DST boundaries skip that date and overlaps use the
first instant. Reinterpret both dates on a zone change. Schedule the next opening/closing boundary
through the existing condition timer and retire it when exhausted. Pauses do not extend dates or
override participant lifecycle. This condition does not change the study's `duration_hours` deadline.

For all-app shaping, the VPN builder installs no per-app allowlist or denylist; native forwarding sockets remain protected against routing loops. `target_package_list_sha256` is the SHA-256 of the canonical signed `target_packages` value, including the JSON string quotes for `"all"`. This scope does not cover other Android users, work profiles, or tethered clients. The caps are aggregate per direction across the selected scope.
