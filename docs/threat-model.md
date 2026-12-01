# Threat model

This document describes the current Particeps Protocol v1 implementation, including the durable
event-driven runtime and optional per-App traffic shaping. It is suitable as an implementation
attachment to an ethics/security review, not as a generic claim about every Android device.

Normative implementation sources are [Protocol v1](../protocol/v1/README.md), the
[event-source registry](../protocol/v1/event-source-registry.json), [system design](system-design.md),
and the [Collector capability policy](../assurance/README.md).

## Security and privacy goals

Particeps aims to:

- accept only one exact, bounded, canonical, correctly signed study configuration;
- let the participant control start, pause, resume, completion, withdrawal, export, and deletion;
- admit collector data only while the complete required resource vector is verified;
- preserve observation, reducer, timer/action, resource, epoch, and lifecycle causality through
  process/power/storage failures;
- encrypt local study state with an Android Keystore key and exported bundles to the signed
  researcher X25519 key;
- reveal no participant identity in clear upload routing metadata;
- prevent one collector/actuator or researcher-authored rule from escaping its declared capability;
- avoid collecting VPN packet content, destination, DNS name, installed-app inventory, or per-App
  shaped-flow totals;
- avoid exposing derived treatment/control state in Particeps-generated participant UI.

It does not aim to provide device attestation, defend a rooted/compromised OS, prove the participant
read a notification, make Android usage history complete/realtime, make external side effects
exactly-once, anonymize research data after decryption, or hide the presence of Android’s VPN icon.

## Assets

- participant consent and control state;
- signed study configuration and publisher fingerprint;
- encrypted local collector/system events, source coverage, survey answers, and opaque participant
  identifiers;
- reducer checkpoint, timers, actions, desired/applied resource evidence, and condition epochs;
- traffic-shaping target-package declaration and aggregate counters;
- local Android Keystore key;
- researcher Ed25519 signing private key and X25519 export private key;
- immutable ciphertext uploads and canonical receipts;
- build provenance, dependency checksums, registry digest, and release-signing identity.

## Trust boundaries and actors

### Participant and Android device

The participant is trusted to make their own consent/control choices but is not assumed to validate
binary protocol details. Android is trusted to enforce app sandbox, Keystore, permissions,
`VpnService`, package ownership, UID, and network capabilities. The hardware/OS can still drop,
delay, redact, or approximate sensor/usage/network information.

A rooted device, malicious custom OS, instrumentation with equivalent privilege, or stolen unlocked
phone can bypass these assumptions. Particeps detects inconsistencies it can observe; it does not
attest the device to the researcher.

### Researcher/configuration author

A signer is allowed to request only registry-declared resources, fields, predicates, schedules, and
actions within fixed bounds. Signing establishes integrity and key possession, not ethics,
institutional identity, or appropriateness. A malicious authorized researcher can still write
coercive consent text, choose sensitive allowed sources, or disclose treatment in free text.

Mitigations are signer fingerprint comparison, closed-world capability/access/privacy metadata,
participant review/decline/withdraw, Web blinding acknowledgement, ethics review, and offline
analysis provenance. Runtime cannot semantically police the researcher-authored study title,
purpose, researcher name/contact, consent, notification, or survey wording that it renders
verbatim.

### Artifact host, network, and upload receiver

The configuration host and receiver are untrusted for plaintext. Immutable join links bind HTTPS
artifact URL, SHA-256, and signer fingerprint; Ed25519 binds exact configuration bytes. TLS remains
important for availability/metadata privacy but host substitution fails digest/signature checks.

Uploads are HPKE/AES-GCM ciphertext. The receiver learns request time, byte size, bundle UUID,
configuration digest, researcher key ID, complete commit range/count, and event count. It does not
receive participant ID or plaintext routing fields. A malicious receiver can drop, delay, reject,
replay, or retain ciphertext; it cannot forge a matching exact receipt without returning the
canonical metadata/digest Particeps verifies. Availability is not guaranteed.

### Analysis environment

The holder of the researcher X25519 private key can decrypt all fields authorized by the study,
including location, usage packages, survey answers, opaque participant code, and causal treatment
record. Encryption is not anonymization. Access control, retention, roster separation, and research
governance after decryption are outside the Android app and remain researcher obligations.

## Configuration and automation attacks

All JSON is strict UTF-8 RFC 8785 canonical form. Unknown/duplicate members, noncanonical numbers,
invalid strings, oversized lengths, wrong platform/version, expired configuration, invalid key,
signature mismatch, and hostile old shapes fail before import.

The event-source registry and generated codecs reject unknown source/event/profile fields and
physical bounds. Automation compilation rejects arbitrary code/regex/SQL/remote triggers, illegal
field/operator/clock combinations, unbounded memory, cycles, multiple resource owners,
self-disabling trigger sources, output-event feedback, and impossible liveness.

Residual risk: a valid bounded automation can still implement an ethically undesirable
intervention. Limits contain runtime capability and resource use; they do not replace study review.

The pure reducer cannot read clocks, randomness, Android, or storage. Coordinator observations,
random selections, and epoch UUIDs are durable inputs. Cross-language checkpoint digest equality
makes an implementation-specific interpretation detectable in conformance/analysis.

## Local confidentiality and integrity

Study data lives under Android `noBackupFilesDir`. A non-exportable Android Keystore AES key encrypts
the runtime snapshot and pending input, and wraps the random AES-256-GCM data key of each compressed
commit segment. The unwrapped data key is available to the app process while that segment is in use.
Older segments use the Keystore key directly. Each commit uses a fresh IV and authenticates its
sequence and current commit digest as associated data. Android backup rules exclude study material.

This protects against ordinary filesystem extraction without the device key. It does not protect
plaintext while the app process legitimately handles it, an unlocked compromised OS, screenshots
of researcher-authored UI, or forensic access with platform/Keystore compromise.

### Append-only commits

`EngineCommit` is the incremental truth. It binds previous/current commit digests, input kind,
observation manifest and event range, typed mutations, committed time, successor projection, and
resulting checkpoint digest. The encrypted footer and frame identity must agree with decrypted
content. Source-observation SHA-256 independently binds batch identity, generation, epoch, coverage,
and exact events.

Appending acknowledges the complete frame before the runtime snapshot cache advances. A torn final
uncommitted tail can be truncated; segment index gap, missing interior frame, AEAD failure, digest
divergence, noncontiguous commit/event/observation sequence, or invalid successor is hard failure.
No count, event, or resource state is guessed from a surviving neighbor.

The bounded encrypted pending-input slot protects a causal batch while admission is closed for a
resource barrier. A commit can consume it only by naming the exact digest. Recovery with a staged
cause commits a quality gap and safety pause if safe continuation cannot be proved.

### Recovery and live read snapshots

Cold open authenticates the runtime checkpoint and the complete retained commit chain, including
historical payloads at or before that checkpoint. It verifies the named boundary and replays only
the later complete commits. A current checkpoint does not conceal corruption in retained history;
missing or invalid recovery state fails closed without metadata reconstruction.

Live export/upload captures acknowledged runtime and fixed encrypted segment lengths through a
scoped read snapshot, without repeating cold recovery. Every selected frame is still decrypted and
authenticated as it is read. Pinned files cannot be reclaimed or cleared until the scope releases
them; appends remain permitted and cannot extend the captured export boundary. The reader does not
hold the store mutex during export processing or destination writes, and cancellation releases its
pin. The local quota remains enforced while reclamation is deferred.

A manual export streams the selected range once and counts events while writing. A size-limited
upload selects complete commits, stops reading when its budget is reached, then checks the selected
chain and counts again during output. Both validate the final range before returning a receipt.
Cancellation, output failure, or final-close failure produces no successful receipt. The Android
app attempts to remove incomplete destination files and explicitly reports unsuccessful removal;
partial ciphertext must never be treated as a completed research bundle.

Pre-layout-3 metadata, transaction and events paths are explicitly detected and rejected. The app
uses a participant-confirmed generic reset flow for those layouts. Already-collected layout-3
commit data remains readable in place.

## Lifecycle and crash safety

Lifecycle commands and results are ordered `study_runtime.v1` events. Start/Resume enters
`ACTIVATING`; data admission remains closed until every required resource applies/verifies and one
condition epoch plus full vector digest commits. Pause/Complete/Withdraw closes admission first,
flushes/drains, closes the epoch, releases resources, and only then finishes lifecycle.

Any process death/reboot from `ACTIVATING`, `RUNNING`, or `PAUSING` recovers to `PAUSED`. There is no
automatic resume and no backfill of UsageStats/network accounting for the unverified interval.
Participant and safety commands outrank automation.

A reboot first observed from durable `PAUSED` also discards retrospective cursors and records a
quality gap. Resume is allowed only after trusted UTC establishes a new same-boot anchor and durable
deadline generation. If that proof is unavailable, the runtime remains fail-closed `PAUSED`;
Complete and Withdraw remain possible because they never open admission.

The signed study duration is not policed by collector traffic. A runtime-owned authenticated
deadline component binds the configuration digest, generation, same-boot target, and logical UTC
evidence. The admission gate treats that target as exclusive, so a late Android worker cannot admit
post-deadline events; its eventual verified wake retires the timer and completes the lifecycle.

The terminal callback from collector/VPN/native can only synchronously close admission and wake the
serialized coordinator. It cannot append unauthenticated system events or reopen resources. Stale
resource/timer/action generations are rejected.

Residual risks:

- Android can kill the process between a real-world side effect and recording its result. Durable
  idempotency keys/reconciliation prevent duplicate internal invocation but cannot prove an
  arbitrary notification or external component acted exactly once.
- Filesystem/flash hardware can violate documented durability below successful `fsync`. Particeps
  uses acknowledged file/directory sync and fail-closed reopen, but cannot repair dishonest storage.
- Forced process termination can delay the visible paused notification until Android restarts the
  app; no collector event gate survives the process to accept data during that gap.
- When no automation matches their events and the study has no sequence or window automation,
  gyroscope and accelerometer samples wait in process memory for up to 5 s of awake time before
  their batch commits; for the accelerometer, a CPU suspend extends the wait until after the next
  wake. Process death loses those samples. Recovery records the `PROCESS_RECOVERY` quality gap,
  whose interval for these sources begins at their last recorded sample, possibly before the
  chain's previous commit, and for the accelerometer possibly hours before it. A safety pause, a
  running wall-clock or time-zone change, and a clock change first seen after the deadline each
  close admission before suspending collectors and refuse an open batch, so up to 5 s of samples
  before them can be missing without a quality-gap event that names the sensor; the clock change
  records only its `timer.v1` `WALL_CLOCK_CHANGED` gap. Admission is unchanged: samples keep their
  capture-time token, so none is admitted after a force-close.

## Source completeness and time

The registry makes delivery/completeness/clock limits explicit. Sensor callbacks can drop under
load. `UsageStatsManager.queryEvents()` is retrospective and not promised complete or timely.
`NetworkStatsManager` totals are coarse and lag. Location is an estimate. Android bandwidth is a
capability estimate, not achieved throughput.

Polling sources commit coverage and durable cursor even for empty polls. Ordinary resource barriers
flush and split coverage at the shared boundary. A reboot or wall-clock discontinuity instead
closes admission, discards every retrospective cursor and crossed backlog without a flush, resets
latch/keyed-presence/window/sequence state, and requires a verified replacement epoch before new
data. If the gap crosses the signed deadline, the study completes without reopening admission. The
analysis pipeline refuses a retained cursor, retrospective observation in the discard commit,
orphan epoch, or mixed attribution instead of interpolating.

The opaque activity-component token prevents class-name persistence but is stable enough within the
study to balance observed activity resume/exit. It does not make Android usage history complete and
can still be linkable within that one dataset.

## Notifications and distribution

The current Android app excludes the cross-app notification collector and its
`NotificationListenerService` declaration. New study configurations cannot select
`notification_events.v1`. The published event contract remains in the registry for interpretation
of historical data; it does not grant runtime collection authority. The app retains
`POST_NOTIFICATIONS` to show its own study reminders and ongoing research notification. That
permission does not grant access to other apps' notifications.

Published RC9 included a listener protected by Android's
`android.permission.BIND_NOTIFICATION_LISTENER_SERVICE` and a separate participant Notification
access grant. Although Android could deliver the full notification object, the reviewed callback
read only the posting package, raw key, and post time. Persistence replaced the raw key with a
study-scoped HMAC-SHA256 token using the `notification-events.key.v1` domain. Active ownership
controlled event admission, and pause/stop removed that ownership. These metadata and runtime
restrictions did not remove the APK's declared capability or revoke the Android access grant.
Release-pinned implementation and test evidence remains in the [RC9 investigation](maintainers/play-protect-rc9-review.md).

The reported RC9 Play Protect block matches Google's documented sensitive-capability protection
for Internet-sideloaded APKs. Removing the listener eliminates this declared capability from a
new build; it does not establish Google's decision for that build. Keep the production signing
identity and test the exact release APK through the participant's browser installation path with
Play Protect enabled before distribution. A successful emulator/ADB installation is not evidence
that this path is accepted. This source change does not replace or unblock the published RC9 APK.

## Traffic-shaping security and privacy

### Scope

The local VPN is an Android packet-forwarding mechanism, not a confidentiality VPN and not a
Particeps gateway. Selected packages keep using their ordinary underlying network. Remote
destinations still see the device’s ordinary source path; ISP/network observers retain their normal
visibility. Particeps does not add transport encryption.

With an explicit signed package list, only those packages enter the VPN allowlist and unselected
control apps bypass it. The signed `target_packages: "all"` scope instead covers all apps in the
current Android user, including subsequently installed apps and Particeps itself; protected
forwarding sockets bypass the tunnel to prevent recursion. Apps in the selected scope share
aggregate uplink/downlink token buckets; throughput is bounded but latency, jitter, and packet loss
are not controlled claims.

### Permission and package visibility

Arbitrary signed package names cannot be declared statically in `<queries>`. Reliable installed and
shared-UID proof therefore uses `QUERY_ALL_PACKAGES`, but explicit-list validation queries only
signed names and their UID peers. All-app scope uses the VPN's default routing scope without
enumerating an installed-app allowlist. Particeps never saves/uploads inventory. This permission and VpnService require
Google Play declarations if distributed there.

On Android 17+, protected direct-proxy sockets that reach the LAN require local-network runtime
permission. Particeps uses it only for connections selected apps initiate and does not perform
discovery. Denial/revocation is safety failure, not silent LAN bypass.

Residual privacy risk: package installation checks occur locally and Android permission/system UI
can reveal that the app requested broad visibility/VPN/LAN access. A compromised app process/OS
could misuse granted privilege; source review and Android sandbox are the protection boundary.

### VPN ownership and recursion

Proof requires a fresh generation-scoped owned `Network`, `ownerUid == Process.myUid()`, open native
TUN, healthy forwarder/limiter, unchanged package/UID snapshot, successful socket protection, and
exact profile receipt digest. `VpnService.prepare()`, default VPN transport, TUN alone, or always-on
state is insufficient. Android may redact another VPN’s owner, so Particeps reports only ours/not
ours.

Particeps itself is excluded from the allowlist and every forwarder TCP/UDP socket calls
`VpnService.protect(fd)` before use. Protect failure is terminal. This prevents ordinary routing
recursion but cannot defend against OS-level misrouting.

Android permits one VPN per user/profile. Another VPN can revoke/replace Particeps; `onRevoke`,
unexpected VPN-service destruction, or loss of all owned networks closes admission and pauses.
Intentional release is distinguished before cleanup; an unexpected `onDestroy` signals the runtime
before discarding TUN/native proof. Particeps cannot safely identify a replacement VPN and does not
guess.

### Native supply chain and logging

The forwarder is built from pinned Go/tun2socks/gVisor/x-mobile source through Go proxy/checksum
database with no direct fallback. No opaque AAR/`.so` is checked in. Release verification checks
four ABIs, 16 KiB alignment, sums/provenance, SBOM/licenses, and tracked artifacts.

Upstream logging is disabled before network activity. The Kotlin/native API returns typed bounded
status/counters and never raw socket/tunnel errors containing addresses. Tests scan release logs
under traffic/failure. Residual risk is a defect in gVisor/tun2socks/Go runtime or future dependency;
pinning/reproducible source build makes review possible but is not a formal verification.

### Traffic data minimization

Only aggregate Layer-3 bytes, packets, and union of throttled wait duration by direction are kept,
with profile/resource/VPN generation and epoch evidence. No payload, packet sample, source/destination
address, port, hostname, DNS name, per-package flow, or installed-app list is recorded.

These aggregate counters can still reveal coarse activity volume/timing and are research data.
Sixty-second cadence and epoch-boundary snapshots are visible after decryption. Consent and data
governance must cover that inference.

## Condition epochs and treatment integrity

An epoch is active only after all required resource receipts verify and the canonical full vector
digest commits. Every collector observation/event carries its UUID. Resource change closes the old
epoch before admitting data under the new vector. Traffic audit binds to the generic epoch and does
not create a parallel assignment truth.

Analysis checks no overlap, exact activation/deactivation, source coverage, applied digests,
resource generations, and causal reducer replay. Missing epoch, orphan event, mixed coverage, or
digest mismatch prevents dataset publication.

This proves internal Particeps assignment/admission consistency under the trusted-device model. It
does not prove an external app consumed the network exactly as expected, a server response time was
caused only by the cap, or the participant was attending to the app.

## Debug information (PostHog)

Separate from research data, the App can send debug events to PostHog (`us.i.posthog.com`) after
the participant opts in on first launch; `DebugTelemetry` drops every event while the choice is
undecided or declined. Events carry fixed step names, outcome categories, durations, export phase
durations, 50 MB size buckets, order-of-magnitude event counts, and for errors the exception class
names and stack frames, plus PostHog's own device and app-version properties and a random distinct
ID. They carry no study data, survey answers, configuration content, experiment or configuration
ID, installation code, or exception messages, so debug events cannot be joined to a research bundle
by any field Particeps controls. PostHog still receives the phone's IP address with each request
and can see timing; a study whose participants must not contact third-party services should tell
them to decline. Session replay, screen views and deep links are not captured.

## Participant UI and blinding

What a participant is told is a researcher decision, and the default is blinding. The model has
three layers:

- **Platform floor, always shown.** Study identity, purpose, researcher contact, consent text and
  version, the enabled data categories and what each records, Android access, upload terms, the
  fixed intervention-existence disclosure, and participant rights. These can be restated on any
  participant screen.
- **Policy-gated.** A schema 2 configuration signs `participant_disclosure` with two explicit
  switches and no default: `approximate_frequency` (a cadence phrase per category, derived from all
  of its signed profiles, so it shows a range rather than the profile in force) and
  `collection_timeline` (an hour-resolution timeline of when each category collected data, and the
  paused spans). Both reveal schedule-dependent patterns, so the Web tool asks the researcher to
  confirm them when the configuration has occurrence automation or a collector that is not always
  active. Schema 1 configurations carry no policy and show neither. Intervention targets, timing,
  strength, assignment and any debrief are not shown by the App; a debrief happens outside it.
- **Never shown.** Automation and profile identifiers, timer state, condition epochs, vector
  digests, owner UID, typed internal failure reasons, and participant-specific random instants.

Compose receives a whitelist participant projection rather than the full signed/runtime model.
The *Study and my data* screen restates only floor information and participation facts (study
day, deadline, a progress bar over the signed duration, active and paused time, the size and event count of an export made since Particeps
last started, and local storage measured when the screen opens, both sizes in 50 MB steps); its
entry is identical in every study arm so its presence cannot reveal assignment. Its two sizes are
not arm-independent; see the residual side channels below.
It does not show the signed `configuration_id`, which differs between arms and, when the Web tool
derives it, ends in a 30-bit tag of the canonical configuration: two participants comparing it
could tell their arms apart, and someone holding a template could test a guessed cap or window
against it offline. The installation code is the identifier a participant gives the research team.
It is a Compose state inside `MainActivity`, not another Activity, so opening it adds nothing to
`app_lifecycle.v1`. The fixed shaping disclosure it repeats is worded to be true for both
explicit-package and all-app targets, so its text does not reveal which applies. Shaping adds one fixed high-level disclosure in the existing
Access step plus Android’s mandatory permission/VPN system surfaces; it adds no second ongoing
notification.

Reflection tests pin the exact field names of each participant projection type, reject field
names that contain prohibited identifiers, and require every type reachable from the projection to
be one of the pinned types. A Compose semantics sentinel test decodes a configuration fixture with
sentinel values in these hidden fields: the experiment and configuration IDs, target package,
traffic profile identifiers and caps, collector profile identifiers and their numeric sampling and
polling parameters, automation, survey, and intervention identifiers, schedule times,
availability, survey and notification text, signer and export keys, upload path, and storage
quota. It passes the fixture through the real participant projection and asserts that the
semantics tree of neither the running screen nor *Study and my data* contains any of them while the
floor information is present. Hidden fields with ordinary values in the fixture, such as the
window's study days, the activation cap, issue and expiry times, the minimum client version, and
boolean profile settings, are not checked by it. Notification sentinel tests assert that sensitive fixture
values never reach the shared foreground notification and that an intervention notification's
lock-screen version carries none of its researcher text.
A second sentinel test signs a frequency-only policy and asserts that the cadence phrase and a
researcher rationale appear while the timeline does not.
These protect against accidental derived UI leakage, not malicious researcher-authored text: study
title, purpose, researcher name/contact, consent, collector rationales, notifications, and surveys
are rendered verbatim.
Those signed free-text fields are the explicit blinding exception, and they can disclose a
schedule or condition the policy keeps hidden. Neither the runtime nor Web checks that text. For a
configuration with an occurrence automation or a treatment-changing resource binding, Web blocks
signing until the researcher confirms that Particeps-generated participant UI does not reveal
treatment, trigger conditions, or adjustment timing; that confirmation covers the generated UI, not
the free text, lives only in the browser session, and is not recorded. Ethics review remains
responsible for the content.

Blinding controls what Particeps presents, not what a participant can obtain. A `.partcfg` is the
signed plaintext canonical configuration, so anyone holding the file or its join link can read
every traffic profile, target, and automation window. A blinded study should distribute only the
`.partcfg` through its recruitment channel and not publish the readable `study.json` beside it.

The running screen's live event count is a residual side channel: when a collector runs only in a
scheduled window, the count's rate of increase can reveal that window. The local-storage and
last-export sizes on *Study and my data* are residual side channels too, and are shown only in
50 MB steps. The steps do not hide collection windows: the live event count and the last export's
exact event count already give the rate of collection between two readings. What they limit is the
bytes stored per event, which a step resolves only to a 50 MB difference. Every commit
carries fixed overhead (several SHA-256 digests, the successor projection, the commit time, and
AEAD framing), and how many commits a study makes depends on its automation: a gyroscope or
accelerometer commits through a 5 s window only when no automation matches it and the program keeps
no sequence or window state, and otherwise commits without waiting, merging only callbacks that
are already queued. Two arms with the same collectors
can therefore store very different bytes per event, and a participant who compares phones, or who
knows the expected ratio, can learn whether their arm's automation reads motion or keeps sequence or
window state once the difference spans a 50 MB step. For the same reason the participant UI never
shows a commit ("data batch") count: upload progress and export progress appear only as
whole-percent shares, and the projection's
commit fields are used only for those shares, for whether any sent data has been removed, and for
whether an earlier release already delivered setup records before Start (which changes the decline
confirmation). Lock-screen observers can
learn that Particeps is running and Android can show a VPN icon. Neutral notification copy omits
study/treatment identity but cannot hide app/VPN presence from the OS or a person inspecting device
settings.

Intervention notifications are the one Particeps notification that carries researcher-authored
text, so each is posted with `VISIBILITY_PRIVATE` and a fixed public version (the app name and
"A research activity is available. Unlock your phone to see it."), identical for every action,
survey, and arm. Android shows that public version only when the participant's lock-screen setting
hides sensitive notification content. Android's default setting shows all content, and then anyone
holding the locked phone can read the researcher's notification title and message; researcher
text that must stay off lock screens therefore has to be neutral in the signed configuration
itself. An app cannot force redaction: Android replaces the lock-screen visibility an app sets on
its own notification channel with the no-override default, so Particeps sets visibility on each
notification rather than on its channels. The same applies to the recovery notification, which is
hidden from secure lock screens by its own `VISIBILITY_SECRET`, not by its channel. Posting only
neutral copy and showing the researcher's text after the tap would change what an intervention
delivers, so it is not done.

## Export cryptography and metadata

Each bundle uses a fresh random 32-byte AES-256-GCM content key and 12-byte nonce. Fixed-suite RFC
9180 base-mode HPKE wraps the key to the signed raw X25519 public key. Cryptographic context binds
format, bundle UUID, configuration digest, and researcher key ID. Canonical decrypted document
repeats configuration/signature/registry and complete commit chain.

Wrong key/context, ciphertext modification, appended/truncated bytes, noncanonical document,
signature mismatch, registry mismatch, commit/observation/checkpoint/epoch inconsistency, or partial
range fails before plaintext-derived output is published.

HPKE here provides confidentiality to the configured key and integrity of the bundle, not sender
authentication or forward secrecy after researcher private-key compromise. Configuration signature
authenticates the researcher-authored definition, not the phone. A malicious device can fabricate
plausible inputs within its OS trust boundary; there is no attestation.

Clear request metadata and traffic analysis can reveal study configuration, approximate data
volume, and upload timing. Use a receiver policy and study design appropriate to that leakage.

Automatic upload is neither scheduled nor staged before Start. Setup commits carry the participant
instance ID, any assigned participant ID, and the wall time of each setup step, so a receiver that
got them before consent would hold a record of someone who never agreed to take part. They reach
the receiver only in the first bundle after Start. A participant who declines during setup has
sent nothing, and the decline copy says so.

## Analysis and publication boundary

Python analysis has an independent strict parser/reducer. It inventories ciphertext by content
digest, verifies whole bundles, reassembles complete chains, rejects conflicts/gaps, checks
observation coverage, timer/action causality, resource/epoch/vector receipts, and matches canonical
checkpoint digest after every input. Only then does it atomically publish Parquet/provenance/quality
artifacts.

One invalid bundle in the selected dataset prevents publication; there is no “skip bad row,” schema
inference, averaging across epochs, or proportional allocation of unknown coverage. This makes data
loss visible but can create an availability attack: one malicious/corrupt object can block that
dataset until it is quarantined by an explicit operator decision. Inventory records the failure so
the decision is auditable.

## Denial of service and resource exhaustion

Protocol lengths, collector rates, batch size, event fields, automations, windows/state, timers,
actions, profiles/packages, pending input, commit frame, local quota, and upload body are bounded
before allocation. Native queues/backpressure are bounded. A new desired resource generation
supersedes an unexecuted older one.

An authorized high-rate study can still consume meaningful battery, CPU, storage, mobile data, and
VPN capacity within those bounds. Web estimates and participant disclosure help; Android may throttle
work. The participant can pause/withdraw and revoke access. Required failures pause rather than
silently degrade.

## Logging, diagnostics, and deletion

Release logs use generic lifecycle/health information and exclude event fields, survey answers,
package targets, packet/tunnel address text, destinations, DNS, and payloads. Debug diagnostics are
bounded to development builds and should still avoid collected values. Participant UI receives
generic messages, not internal reason codes.

Completion/withdrawal permits participant-confirmed deletion of snapshot, pending input, commit
segments, staged upload/export metadata, and Keystore alias. Before Start the same deletion is the
participant's way to decline: Withdraw is a runtime command only for a running or paused study, so
setup screens offer "Decline and remove this study" instead. The confirmed recovery reset deletes
the whole experiment storage directory and every engine key alias
(`particeps-engine-<SHA-256 of the experiment ID>`); the active-study record's key is deleted by
that store's own clear in the same reset, while the reset-witness key (`particeps-reset-v1`) is
kept so an interrupted reset stays readable and repeatable. File/directory operations are
acknowledged; failure remains visible and retried rather than reporting deletion early. Flash
wear-leveling means ordinary file deletion is not guaranteed forensic secure erasure; loss of the
non-exportable encryption key is the practical confidentiality boundary.

No app backup or server-side recovery exists. Researchers must document receiver-side retention and
deletion separately.

## Verification evidence

The repository gates:

- registry generation/digest and hostile/current conformance across Kotlin, TypeScript, Python;
- reducer/property/fake-clock and storage fault-injection tests;
- a complete blocking API 34 lane for host-orchestrated kill/reboot/VPN/package and traffic
  scenarios, plus a blocking API 37 revision 5+ 16-KiB compatibility lane for install, manifest,
  native-load, and non-snapshot instrumentation checks;
- Go vet/race, token-bucket throughput, TCP/UDP/DNS/IPv4/IPv6/protect/silent-log tests;
- Web validation/simulation/participant preview, the participant-projection field and reachable-type
  allowlist, the Compose semantics leakage sentinel for the running screen and *Study and my data*,
  and the foreground- and intervention-notification leakage sentinels;
- Python encrypted-bundle replay/materialization failures;
- release manifest/ABI/alignment/sums/SBOM/licenses/registry/no-binary/no-sensitive-log checks.

Passing these gates is evidence about the checked source and environment, not a proof against every
OEM modification, future Android change, dependency vulnerability, or malicious rooted device.
Security/privacy claims must remain no broader than the trusted boundaries and residual risks above.
The complete API 37 host harness is temporarily quarantined only for an exact known preview-emulator
`mapper.ranchu.so` / `SurfaceFlinger` assertion; all product assertions remain blocking. This is
tracked in [#33](https://github.com/JacobLinCool/particeps/issues/33) and is not claimed as a complete
API 37 host-harness pass.
