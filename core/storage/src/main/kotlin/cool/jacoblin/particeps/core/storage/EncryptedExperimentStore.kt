package cool.jacoblin.particeps.core.storage

import android.content.Context
import cool.jacoblin.particeps.core.model.EngineCommit
import cool.jacoblin.particeps.core.model.EngineCommitIntegrity
import cool.jacoblin.particeps.core.model.EngineInputKind
import cool.jacoblin.particeps.core.model.PendingEngineInput
import cool.jacoblin.particeps.core.model.RuntimeDocument
import cool.jacoblin.particeps.core.model.StorageRecoveryProgress
import cool.jacoblin.particeps.core.model.StorageUsage
import cool.jacoblin.particeps.core.model.StudyReadSnapshot
import cool.jacoblin.particeps.core.model.StudyStore
import cool.jacoblin.particeps.core.model.StudyStoreRecoveryException
import cool.jacoblin.particeps.core.model.StudyStoreRecoveryFailure
import cool.jacoblin.particeps.core.model.toLowerHex
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The Android Keystore alias family of [EncryptedExperimentStore]: one AES key per experiment,
 * named by the SHA-256 of its experiment ID. A full storage reset deletes every alias in it.
 */
internal const val ENGINE_KEY_ALIAS_PREFIX = "particeps-engine-"

/**
 * Complete [EngineCommit] frames are the incremental truth. New segments compress each commit
 * before encryption and use one Keystore-wrapped data key per segment.
 */
class EncryptedExperimentStore internal constructor(
    private val rootDirectory: File,
    private val experimentId: String,
    private val maximumLocalBytes: Long,
    private val keyAccess: ExperimentKeyAccess,
    private val deleteSegment: (File) -> Boolean = File::delete,
    private val fileSystem: AcknowledgedFileSystem = AndroidAcknowledgedFileSystem,
    private val appendFrame: (File, ByteArray) -> Unit = ::appendFrameDurably,
    private val snapshotPolicy: SnapshotCheckpointPolicy = SnapshotCheckpointPolicy(),
    private val maximumSegmentBytes: Long = MAXIMUM_SEGMENT_BYTES,
) : StudyStore {
    internal constructor(
        context: Context,
        experimentId: String,
        maximumLocalBytes: Long,
        deleteSegment: (File) -> Boolean,
        fileSystem: AcknowledgedFileSystem = AndroidAcknowledgedFileSystem,
        appendFrame: (File, ByteArray) -> Unit = ::appendFrameDurably,
        snapshotPolicy: SnapshotCheckpointPolicy = SnapshotCheckpointPolicy(),
        maximumSegmentBytes: Long = MAXIMUM_SEGMENT_BYTES,
    ) : this(
        context.noBackupFilesDir.resolve(STORAGE_DIRECTORY),
        experimentId,
        maximumLocalBytes,
        AndroidExperimentKeyAccess("$ENGINE_KEY_ALIAS_PREFIX${sha256(experimentId.toByteArray()).toLowerHex()}"),
        deleteSegment,
        fileSystem,
        appendFrame,
        snapshotPolicy,
        maximumSegmentBytes,
    )

    constructor(
        context: Context,
        experimentId: String,
        maximumLocalBytes: Long,
    ) : this(
        context = context,
        experimentId = experimentId,
        maximumLocalBytes = maximumLocalBytes,
        deleteSegment = File::delete,
    )

    private val mutex = Mutex()
    private val opaqueId = sha256(experimentId.toByteArray()).toLowerHex()
    private val opaqueIdBytes = opaqueId.toByteArray(Charsets.US_ASCII)
    private val snapshotFile = AcknowledgedAtomicFile(
        rootDirectory.resolve("$opaqueId.runtime3.ptc"),
        fileSystem,
    )
    private val pendingFile = AcknowledgedAtomicFile(
        rootDirectory.resolve("$opaqueId.pending3.ptc"),
        fileSystem,
    )
    private val commitDirectory = rootDirectory.resolve("$opaqueId.commits3")
    private var runtime: RuntimeDocument? = null
    private var pending: PendingEngineInput? = null
    private var activeReadSnapshots = 0

    // Open-store caches, used only under [mutex]. Every open looks the Keystore handle up again and
    // clear drops it. The byte total and writable segment are reconciled from disk on first use and
    // then advanced only by this store's own acknowledged appends; any other mutation, failure or
    // recovery forgets them, so the next quota decision scans the directory again.
    private var engineKey: SecretKey? = null
    private var snapshotBytes: Long? = null
    private var pendingBytes: Long? = null
    private var commitLogBytes: Long? = null
    private var writable: WritableSegment? = null
    private var commitEncryptor: Cipher? = null

    init {
        require(maximumLocalBytes in MINIMUM_LOCAL_BYTES..MAXIMUM_LOCAL_BYTES) {
            "Invalid storage quota"
        }
        require(maximumSegmentBytes in COMPRESSED_SEGMENT_HEADER_BYTES + 1..MAXIMUM_SEGMENT_BYTES) {
            "Invalid commit segment bound"
        }
    }

    override suspend fun loadRuntime(
        observeRetained: (EngineCommit) -> Unit,
        onProgress: (StorageRecoveryProgress) -> Unit,
    ): RuntimeDocument? = withContext(Dispatchers.IO) {
        val recoveryContext = currentCoroutineContext()
        mutex.withLock {
            engineKey = null
            forgetStorageLayout()
            if (!snapshotFile.exists()) {
                if (legacyStorageExists()) {
                    throw StudyStoreRecoveryException(StudyStoreRecoveryFailure.UNSUPPORTED_LAYOUT)
                }
                require(segmentEntries().isEmpty()) { "Commit segments exist without a runtime snapshot" }
                require(!pendingFile.exists()) { "Pending input exists without a runtime snapshot" }
                runtime = null
                pending = null
                return@withLock null
            }
            val key = existingKey()
                ?: throw StudyStoreRecoveryException(StudyStoreRecoveryFailure.KEY_UNAVAILABLE)
            val snapshot = recoverSnapshot(key)
            // A staged input is resolved by the same authentication pass: replay notes every retained
            // commit that consumed a pending input, so the log is not read a second time for it.
            // Only containment commits consume one, so the list stays short without probing the slot.
            val pendingConsumers = mutableListOf<PendingConsumer>()
            val recovered = try {
                replayAfter(snapshot, key, recoveryContext::ensureActive, onProgress) { commit ->
                    commit.consumedPendingInputSha256?.let { digest ->
                        pendingConsumers += PendingConsumer(commit.commitSequence, digest)
                    }
                    observeRetained(commit)
                }
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                if (failure is StudyStoreRecoveryException) throw failure
                throw StudyStoreRecoveryException(StudyStoreRecoveryFailure.COMMIT_LOG_INVALID, failure)
            }
            // Replay observed every commit from the snapshot floor to the tail. That covers the
            // recovered retained range unless a commit lowered the floor, which reads the log again.
            val recoveredPending = recoverPending(
                key,
                recovered,
                replayedConsumers = pendingConsumers.takeIf {
                    recovered.retainedFromCommit >= snapshot.retainedFromCommit
                },
            )
            if (recovered != snapshot || snapshotFile.hasUnresolvedWrite()) {
                writeSnapshot(recovered, key)
            }
            snapshotPolicy.checkpointAcknowledged()
            runtime = recovered
            pending = recoveredPending
            recovered
        }
    }

    override suspend fun initialize(runtime: RuntimeDocument) = withContext(Dispatchers.IO) {
        mutex.withLock {
            engineKey = null
            forgetStorageLayout()
            require(runtime.revision == 0L) { "Initial runtime must be at the genesis revision" }
            require(runtime.experimentId == experimentId) { "Experiment ID mismatch" }
            require(!snapshotFile.exists() && !pendingFile.exists() && segmentEntries().isEmpty()) {
                "Study storage is already initialized"
            }
            require(!legacyStorageExists()) { "A retired study storage layout is present" }
            val key = getOrCreateKey()
            writeSnapshot(runtime, key)
            this@EncryptedExperimentStore.runtime = runtime
            pending = null
        }
    }

    override suspend fun appendCommit(
        commit: EngineCommit,
        successor: RuntimeDocument,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            require(commit.consumedPendingInputSha256 == null) {
                "A normal append cannot consume the pending-input slot"
            }
            appendValidated(commit, successor, consumePending = false)
        }
    }

    override suspend fun stagePendingInput(input: PendingEngineInput) = withContext(Dispatchers.IO) {
        mutex.withLock {
            requireNotNull(runtime) { "Study storage is not initialized" }
            require(pending == null && !pendingFile.exists()) { "The pending-input slot is occupied" }
            EngineCommitIntegrity.verify(input)
            val encoded = EngineDataJsonCodec.encodePending(input)
            require(encoded.size <= MAXIMUM_PENDING_BYTES) { "Pending input exceeds its bounded slot" }
            val key = existingKey() ?: error("Encrypted experiment key is unavailable")
            pendingBytes = null
            pendingFile.write(encryptDocument(encoded, key, PENDING_HEADER))
            pending = input
        }
    }

    override suspend fun replacePendingInput(
        expectedSha256: String,
        input: PendingEngineInput,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            requireNotNull(runtime) { "Study storage is not initialized" }
            val current = pending ?: error("The pending-input slot is empty")
            require(current.encodedSha256 == expectedSha256) { "The pending-input generation is stale" }
            require(pendingFile.exists()) { "The pending-input file is missing" }
            require(input.conditionEpochId == current.conditionEpochId && input.stagedAt == current.stagedAt) {
                "A pending-input replacement changed its barrier identity"
            }
            require(
                input.submissions.size == current.submissions.size + 1 &&
                    input.submissions.take(current.submissions.size) == current.submissions,
            ) { "A pending-input replacement must append exactly one submission" }
            EngineCommitIntegrity.verify(input)
            val encoded = EngineDataJsonCodec.encodePending(input)
            require(encoded.size <= MAXIMUM_PENDING_BYTES) { "Pending input exceeds its bounded slot" }
            val key = existingKey() ?: error("Encrypted experiment key is unavailable")
            pendingBytes = null
            pendingFile.write(encryptDocument(encoded, key, PENDING_HEADER))
            pending = input
        }
    }

    override suspend fun loadPendingInput(): PendingEngineInput? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = requireNotNull(runtime) { "Study storage is not initialized" }
            pending ?: run {
                val key = existingKey() ?: error("Encrypted experiment key is unavailable")
                recoverPending(key, current).also { pending = it }
            }
        }
    }

    override suspend fun appendCommitConsumingPending(
        commit: EngineCommit,
        successor: RuntimeDocument,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock { appendValidated(commit, successor, consumePending = true) }
    }

    override suspend fun <T> withReadSnapshot(block: suspend (StudyReadSnapshot) -> T): T =
        withContext(Dispatchers.IO) {
            val snapshot = mutex.withLock {
                val current = requireNotNull(runtime) { "Study storage is not initialized" }
                val key = existingKey() ?: error("Encrypted experiment key is unavailable")
                val capturedSegments = segments().map { CapturedSegment(it, it.file.length()) }
                val capturedRuntime = current.copy(
                    sourceCheckpoints = Collections.unmodifiableMap(current.sourceCheckpoints.toMap()),
                    components = Collections.unmodifiableMap(current.components.toMap()),
                )
                PinnedReadSnapshot(capturedRuntime, key, capturedSegments).also { activeReadSnapshots++ }
            }
            try {
                block(snapshot)
            } finally {
                withContext(NonCancellable) { snapshot.release() }
            }
        }

    private inner class PinnedReadSnapshot(
        override val runtime: RuntimeDocument,
        private val key: SecretKey,
        private val capturedSegments: List<CapturedSegment>,
    ) : StudyReadSnapshot {
        private val readerMutex = Mutex()
        private var active = true

        override suspend fun readCommits(
            fromCommitInclusive: Long,
            throughCommitInclusive: Long,
            consume: (EngineCommit) -> Boolean,
        ) = withContext(Dispatchers.IO) {
            readerMutex.withLock {
                check(active) { "Study read snapshot is closed" }
                require(throughCommitInclusive in 0..runtime.revision) { "Invalid commit snapshot boundary" }
                require(fromCommitInclusive in runtime.retainedFromCommit..(throughCommitInclusive + 1)) {
                    "Requested commits were reclaimed"
                }
                if (fromCommitInclusive > throughCommitInclusive) return@withLock
                val context = currentCoroutineContext()
                readCommitRange(
                    fromCommitInclusive,
                    throughCommitInclusive,
                    key,
                    capturedSegments,
                    context::ensureActive,
                    consume,
                )
            }
        }

        suspend fun release() = readerMutex.withLock {
            check(active) { "Study read snapshot is already closed" }
            active = false
            mutex.withLock {
                check(activeReadSnapshots > 0) { "Study read snapshot pin is missing" }
                activeReadSnapshots--
            }
        }
    }

    override suspend fun storageUsage(): StorageUsage = withContext(Dispatchers.IO) {
        mutex.withLock { StorageUsage(storageBytes(), maximumLocalBytes) }
    }

    override suspend fun evictThrough(
        runtime: RuntimeDocument,
        targetBytes: Long,
    ): RuntimeDocument = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = requireNotNull(this@EncryptedExperimentStore.runtime) {
                "Study storage is not initialized"
            }
            require(runtime == current) { "Runtime changed before eviction" }
            require(pending == null && !pendingFile.exists()) { "Cannot evict while input is staged" }
            require(targetBytes >= 0) { "Target size must be non-negative" }
            // Active snapshots retain their immutable encrypted prefixes while writers append.
            if (activeReadSnapshots > 0) return@withLock runtime
            val safeThrough = minOf(runtime.uploadedThroughCommit, runtime.evaluatedThroughCommit)
            if (safeThrough < runtime.retainedFromCommit || storageBytes() <= targetBytes) {
                return@withLock runtime
            }
            val summaries = segmentSummaries()
            var projectedBytes = storageBytes()
            val removable = mutableListOf<SegmentSummary>()
            for (summary in summaries) {
                if (summary.lastCommit > safeThrough || projectedBytes <= targetBytes) break
                removable += summary
                projectedBytes -= summary.bytes
            }
            if (removable.isEmpty()) return@withLock runtime

            val retainedFrom = removable.last().lastCommit + 1
            val updated = runtime.copy(retainedFromCommit = retainedFrom)
            val key = existingKeyOrThrow()
            // Publish the safe logical floor before unlinking. A crash can leave harmless delivered
            // prefix frames, never a floor that references missing unacknowledged data.
            writeSnapshot(updated, key)
            this@EncryptedExperimentStore.runtime = updated
            forgetCommitLogLayout()
            for (summary in removable) {
                try {
                    if (summary.segment.file.exists() &&
                        (!deleteSegment(summary.segment.file) || summary.segment.file.exists())
                    ) {
                        break
                    }
                    fileSystem.syncDirectory(commitDirectory)
                } catch (_: Exception) {
                    break
                }
            }
            updated
        }
    }

    override suspend fun clear() = withContext(Dispatchers.IO) {
        mutex.withLock {
            check(activeReadSnapshots == 0) { "Cannot clear storage while a read snapshot is open" }
            engineKey = null
            forgetStorageLayout()
            snapshotFile.delete()
            pendingFile.delete()
            segmentEntries().forEach { entry ->
                fileSystem.deleteIfExists(entry)
                check(!fileSystem.exists(entry)) { "Cannot delete commit storage entry" }
            }
            if (fileSystem.exists(commitDirectory)) {
                fileSystem.syncDirectory(commitDirectory)
                fileSystem.deleteIfExists(commitDirectory)
                check(!fileSystem.exists(commitDirectory)) { "Cannot delete commit directory" }
                fileSystem.syncDirectory(rootDirectory)
            }
            keyAccess.deleteKey()
            runtime = null
            pending = null
            snapshotPolicy.checkpointAcknowledged()
        }
    }

    private fun appendValidated(
        commit: EngineCommit,
        successor: RuntimeDocument,
        consumePending: Boolean,
    ) {
        val current = requireNotNull(runtime) { "Study storage is not initialized" }
        val staged = pending
        if (consumePending) {
            val input = requireNotNull(staged) { "No pending input is staged" }
            require(commit.consumedPendingInputSha256 == input.encodedSha256) {
                "Commit does not consume the staged input"
            }
        } else {
            require(staged == null && !pendingFile.exists()) {
                "Only the containment path may append while input is staged"
            }
        }
        validateSuccessor(current, commit, successor)
        val encoded = CompressedCommitPayload.encode(EngineDataJsonCodec.encodeCommit(commit))
        val key = existingKeyOrThrow()
        val commitDigest = commit.commitSha256.hexToBytes()
        val segment = writableSegment(FRAME_FIXED_BYTES + encoded.size + GCM_TAG_BYTES, key)
        val encrypted = encryptCommit(encoded, commit.commitSequence, commitDigest, segment)
        val frame = encodeFrame(commit.commitSequence, encrypted, commitDigest)
        var appendedExactly = true
        try {
            appendFrame(segment.segment.file, frame)
        } catch (failure: Throwable) {
            // A failed append can leave a torn tail or complete but unsynced bytes. Recovery
            // authenticates the frame AND syncs its segment before it can acknowledge readback.
            appendedExactly = false
            forgetCommitLogLayout()
            var acknowledged = false
            runCatching {
                scanFrames(
                    key = key,
                    recoverTail = true,
                    decryptFromSequence = commit.commitSequence,
                    throughSequenceInclusive = commit.commitSequence,
                ) { scanned ->
                    acknowledged = scanned.sequence == commit.commitSequence && scanned.commit == commit
                    true
                }
            }.onFailure { acknowledged = false }
            if (!acknowledged) throw failure
        }
        if (appendedExactly) recordAppended(segment, frame.size)

        // The frame is now acknowledged. A cache write or pending-slot cleanup may not turn that
        // durable fact into a reported append failure that invites a duplicate reducer input.
        runtime = successor
        val forceCheckpoint = consumePending || current.state != successor.state ||
            current.activeConditionEpoch != successor.activeConditionEpoch ||
            when (commit.inputKind) {
                EngineInputKind.LIFECYCLE_COMMAND, EngineInputKind.SAFETY_FAILURE, EngineInputKind.PARTICIPANT_CHOICE,
                EngineInputKind.RECOVERY -> true
                else -> false
            }
        if (snapshotPolicy.recordAppend(frame.size, forceCheckpoint)) {
            runCatching { writeSnapshot(successor, key) }
        }
        if (consumePending) {
            pendingBytes = null
            runCatching { pendingFile.delete() }
            pending = null
        }
    }

    private fun validateSuccessor(
        current: RuntimeDocument,
        commit: EngineCommit,
        successor: RuntimeDocument,
    ) {
        EngineCommitIntegrity.verify(commit)
        require(commit.commitSequence == current.nextCommitSequence) { "Non-contiguous commit append" }
        require(commit.previousCommitSha256 == current.lastCommitSha256) { "Commit chain mismatch" }
        require(current.advancesTo(commit, successor)) { "Runtime is not the exact commit successor" }
        require(successor.projection() == commit.successorProjection) { "Successor projection mismatch" }
        require(successor.experimentId == experimentId) { "Experiment ID mismatch" }
        validateCommitRanges(current, commit, successor)
    }

    private fun validateCommitRanges(
        current: RuntimeDocument,
        commit: EngineCommit,
        successor: RuntimeDocument,
    ) {
        if (commit.events.isEmpty()) {
            require(successor.nextEventSequence == current.nextEventSequence) {
                "Empty commit advanced the event sequence"
            }
        } else {
            require(commit.events.first().sequenceNumber == current.nextEventSequence) {
                "Commit does not start at the next event sequence"
            }
            require(successor.nextEventSequence == commit.events.last().sequenceNumber + 1) {
                "Successor event sequence does not follow the commit"
            }
        }
        if (commit.sourceObservations.isEmpty()) {
            require(successor.nextObservationSequence == current.nextObservationSequence) {
                "Commit without observations advanced the observation sequence"
            }
        } else {
            require(commit.sourceObservations.first().observationSequence == current.nextObservationSequence) {
                "Commit does not start at the next observation sequence"
            }
            require(successor.nextObservationSequence ==
                commit.sourceObservations.last().observationSequence + 1
            ) { "Successor observation sequence does not follow the commit" }
        }
        val eventsBySequence = commit.events.associateBy { it.sequenceNumber }
        commit.sourceObservations.forEach { observation ->
            if (observation.eventCount == 0) return@forEach
            val first = requireNotNull(observation.firstEventSequence)
            val last = requireNotNull(observation.lastEventSequence)
            (first..last).forEach { sequence ->
                val event = requireNotNull(eventsBySequence[sequence]) {
                    "Observation references an event outside the commit"
                }
                require(event.type.sourceId == observation.sourceId &&
                    event.type.schemaVersion == observation.schemaVersion &&
                    event.conditionEpochId == observation.conditionEpochId
                ) { "Observation event contract mismatch" }
            }
        }
    }

    private fun recoverSnapshot(key: SecretKey): RuntimeDocument {
        val candidates = try {
            val encoded = snapshotFile.candidates()
            // A checkpoint is only a cache of authenticated commit frames. A writer may die
            // while filling a staging file, leaving its acknowledged base intact. Authenticate
            // that base first; only then can an unsealed staging file be excluded as an anchor.
            // Never discard an invalid base or an authenticated but inconsistent document.
            val base = encoded.singleOrNull { it.role == AcknowledgedFileCandidateRole.BASE }?.let {
                decodeSnapshot(decryptDocument(it.bytes, key, RUNTIME_HEADER, MAXIMUM_SNAPSHOT_BYTES))
            }
            encoded.mapNotNull { candidate ->
                if (candidate.role == AcknowledgedFileCandidateRole.BASE) return@mapNotNull base
                val plaintext = try {
                    decryptDocument(candidate.bytes, key, RUNTIME_HEADER, MAXIMUM_SNAPSHOT_BYTES)
                } catch (failure: GeneralSecurityException) {
                    if (base == null) throw failure
                    return@mapNotNull null
                } catch (failure: IllegalArgumentException) {
                    if (base == null) throw failure
                    return@mapNotNull null
                }
                decodeSnapshot(plaintext)
            }
        } catch (failure: Throwable) {
            throw StudyStoreRecoveryException(StudyStoreRecoveryFailure.SNAPSHOT_INVALID, failure)
        }
        if (candidates.isEmpty()) {
            throw StudyStoreRecoveryException(StudyStoreRecoveryFailure.SNAPSHOT_INVALID)
        }
        val revision = candidates.maxOf(RuntimeDocument::revision)
        val newest = candidates.filter { it.revision == revision }.distinct()
        if (newest.size != 1) {
            throw StudyStoreRecoveryException(StudyStoreRecoveryFailure.SNAPSHOT_INVALID)
        }
        return newest.single()
    }

    private fun decodeSnapshot(plaintext: ByteArray): RuntimeDocument =
        EngineDataJsonCodec.decodeRuntime(plaintext).also {
            require(it.experimentId == experimentId) { "Encrypted experiment ID mismatch" }
        }

    private fun recoverPending(
        key: SecretKey,
        current: RuntimeDocument,
        replayedConsumers: List<PendingConsumer>? = null,
    ): PendingEngineInput? {
        if (!pendingFile.exists()) return null
        val candidates = try {
            pendingFile.candidates().map { candidate ->
                EngineDataJsonCodec.decodePending(
                    decryptDocument(candidate.bytes, key, PENDING_HEADER, MAXIMUM_PENDING_BYTES),
                ).also(EngineCommitIntegrity::verify)
            }.distinct()
        } catch (failure: Throwable) {
            throw StudyStoreRecoveryException(StudyStoreRecoveryFailure.PENDING_INPUT_INVALID, failure)
        }
        val newest = candidates.filter { candidate ->
            candidates.all { prior -> prior.isPendingPrefixOf(candidate) }
        }
        if (newest.size != 1) {
            throw StudyStoreRecoveryException(StudyStoreRecoveryFailure.PENDING_INPUT_INVALID)
        }
        val input = newest.single()
        val consumed = if (replayedConsumers != null) {
            replayedConsumers.any { consumer ->
                consumer.digest == input.encodedSha256 &&
                    consumer.sequence in current.retainedFromCommit..current.revision
            }
        } else {
            findCommitByConsumedPendingDigest(input.encodedSha256, current, key)
        }
        if (consumed) {
            pendingBytes = null
            runCatching { pendingFile.delete() }
            return null
        }
        return input
    }

    private fun PendingEngineInput.isPendingPrefixOf(other: PendingEngineInput): Boolean =
        conditionEpochId == other.conditionEpochId &&
            stagedAt == other.stagedAt &&
            submissions.size <= other.submissions.size &&
            other.submissions.take(submissions.size) == submissions

    private fun findCommitByConsumedPendingDigest(
        digest: String,
        current: RuntimeDocument,
        key: SecretKey,
    ): Boolean {
        if (current.revision == 0L || current.retainedFromCommit > current.revision) return false
        var found = false
        readCommitRange(current.retainedFromCommit, current.revision, key) { commit ->
            if (commit.consumedPendingInputSha256 == digest) found = true
            true
        }
        return found
    }

    private fun replayAfter(
        snapshot: RuntimeDocument,
        key: SecretKey,
        checkCancellation: () -> Unit,
        onProgress: (StorageRecoveryProgress) -> Unit,
        observeRetained: (EngineCommit) -> Unit,
    ): RuntimeDocument {
        var recovered = snapshot
        var expectedRetainedSequence = snapshot.retainedFromCommit
        var previousRetainedDigest: String? = null
        var snapshotBoundarySeen = snapshot.revision < snapshot.retainedFromCommit
        var lastProgress: StorageRecoveryProgress? = null
        scanFrames(
            key = key,
            recoverTail = true,
            decryptFromSequence = snapshot.retainedFromCommit,
            checkCancellation = checkCancellation,
            onProgress = { progress ->
                lastProgress = progress
                // Completion also requires the named snapshot boundary, checked below.
                if (progress.processedBytes < progress.totalBytes) onProgress(progress)
            },
        ) { frame ->
            if (frame.sequence < snapshot.retainedFromCommit) return@scanFrames true
            require(frame.sequence == expectedRetainedSequence) { "Retained commit sequence gap" }
            val commit = requireNotNull(frame.commit) { "Retained commit was not authenticated" }
            previousRetainedDigest?.let { previous ->
                require(commit.previousCommitSha256 == previous) { "Retained commit chain mismatch" }
            }
            previousRetainedDigest = commit.commitSha256
            expectedRetainedSequence = Math.addExact(expectedRetainedSequence, 1L)
            if (commit.commitSequence == snapshot.revision) {
                require(commit.commitSha256 == snapshot.lastCommitSha256) {
                    "Snapshot does not name the durable commit boundary"
                }
                snapshotBoundarySeen = true
            } else if (commit.commitSequence > snapshot.revision) {
                require(snapshotBoundarySeen) { "Durable suffix precedes the snapshot boundary" }
                require(commit.commitSequence == recovered.nextCommitSequence) { "Commit sequence gap" }
                require(commit.previousCommitSha256 == recovered.lastCommitSha256) { "Commit chain mismatch" }
                recovered = recovered.advance(commit)
            }
            observeRetained(commit)
            true
        }
        require(snapshotBoundarySeen) { "Retained log does not reach the snapshot boundary" }
        checkCancellation()
        lastProgress?.let(onProgress)
        return recovered
    }

    private fun readCommitRange(
        from: Long,
        through: Long,
        key: SecretKey,
        capturedSegments: List<CapturedSegment>? = null,
        checkCancellation: () -> Unit = {},
        consume: (EngineCommit) -> Boolean,
    ) {
        var expectedSequence = from
        var consumed = 0L
        var previousDigest: String? = null
        var stopped = false
        scanFrames(
            key = key,
            recoverTail = false,
            decryptFromSequence = from,
            throughSequenceInclusive = through,
            capturedSegments = capturedSegments,
            checkCancellation = checkCancellation,
        ) { frame ->
            if (frame.sequence < from) return@scanFrames true
            require(frame.sequence == expectedSequence) { "Commit range is unavailable" }
            val commit = requireNotNull(frame.commit) { "Commit range was not authenticated" }
            previousDigest?.let { previous ->
                require(commit.previousCommitSha256 == previous) {
                    "Commit range is not one authenticated chain"
                }
            }
            stopped = !consume(commit)
            previousDigest = commit.commitSha256
            consumed = Math.addExact(consumed, 1L)
            if (frame.sequence < through) expectedSequence = Math.addExact(expectedSequence, 1L)
            !stopped
        }
        require(stopped || consumed == Math.addExact(Math.subtractExact(through, from), 1L)) {
            "Commit range is unavailable"
        }
    }

    private fun scanFrames(
        key: SecretKey,
        recoverTail: Boolean,
        decryptFromSequence: Long,
        throughSequenceInclusive: Long? = null,
        capturedSegments: List<CapturedSegment>? = null,
        checkCancellation: () -> Unit = {},
        onProgress: ((StorageRecoveryProgress) -> Unit)? = null,
        consume: (FrameResult) -> Boolean,
    ) {
        val selectedSegments = capturedSegments ?: run {
            // Residue repair and tail truncation change the directory beneath the cached layout.
            forgetCommitLogLayout()
            repairSegmentResidue()
            segments().map { CapturedSegment(it, it.file.length()) }
        }
        selectedSegments.zipWithNext().forEach { (left, right) ->
            require(right.segment.index == left.segment.index + 1) { "Commit segment index gap" }
        }
        // File lengths are already captured for recovery. Progress needs no counting/decryption pass.
        val progress = onProgress?.let { RecoveryScanProgress(selectedSegments.sumOf { it.length }, it) }
        progress?.update(0)
        // Keep separate provider contexts for the Keystore and software keys within each scan.
        val legacyDecryptor by lazy { Cipher.getInstance(CIPHER_TRANSFORMATION) }
        val compressedDecryptor by lazy { Cipher.getInstance(CIPHER_TRANSFORMATION) }
        var precedingBytes = 0L
        var previousSequence: Long? = null
        var reachedUpperBound = false
        // Every selected segment is walked from its first frame, including those wholly before
        // [decryptFromSequence]: their headers are only read and skipped, never decrypted, but each
        // still has to be whole and contiguous, so damage anywhere in the retained log fails closed.
        selectedSegments.forEachIndexed { segmentPosition, captured ->
            if (reachedUpperBound) return@forEachIndexed
            checkCancellation()
            val segment = captured.segment
            val isLastSegment = segmentPosition == selectedSegments.lastIndex
            var truncateAt: Long? = null
            DataInputStream(BufferedInputStream(FileInputStream(segment.file), SCAN_BUFFER_BYTES)).use { input ->
                val header = readSegmentHeader(input, segment.index)
                // Also authenticate an empty segment's key during recovery before accepting it.
                val dataKey = lazy { header.wrappedKey?.let { unwrapSegmentKey(it, segment.index, key) } }
                if (recoverTail && header.wrappedKey != null) checkNotNull(dataKey.value)
                var offset = header.size
                val length = captured.length
                require(offset <= length) { "Commit segment header is truncated" }
                while (offset < length) {
                    checkCancellation()
                    val frameStart = offset
                    if (length - offset < FRAME_FIXED_BYTES) {
                        if (recoverTail && isLastSegment) {
                            truncateAt = frameStart
                            break
                        }
                        throw EOFException("Commit frame header is torn")
                    }
                    val sequence = input.readLong()
                    val ciphertextBytes = input.readInt()
                    offset += Long.SIZE_BYTES + Int.SIZE_BYTES
                    require(ciphertextBytes in MINIMUM_COMMIT_CIPHERTEXT_BYTES..header.maximumCiphertextBytes) {
                        "Invalid encrypted commit size"
                    }
                    val remainingBytes = IV_BYTES.toLong() + ciphertextBytes + COMMIT_DIGEST_BYTES
                    if (length - offset < remainingBytes) {
                        if (recoverTail && isLastSegment) {
                            truncateAt = frameStart
                            break
                        }
                        throw EOFException("Commit frame is torn")
                    }
                    val shouldDecrypt = sequence >= decryptFromSequence &&
                        (throughSequenceInclusive == null || sequence <= throughSequenceInclusive)
                    val sealed = if (shouldDecrypt) {
                        SealedFrame(
                            iv = ByteArray(IV_BYTES).also(input::readFully),
                            ciphertext = ByteArray(ciphertextBytes).also(input::readFully),
                            digest = ByteArray(COMMIT_DIGEST_BYTES).also(input::readFully),
                        )
                    } else {
                        input.skipFully(IV_BYTES + ciphertextBytes + COMMIT_DIGEST_BYTES)
                        null
                    }
                    offset += remainingBytes
                    previousSequence?.let { previous ->
                        require(sequence == previous + 1) { "Commit sequence is not contiguous" }
                    }
                    previousSequence = sequence
                    val commit = sealed?.let { frame ->
                        val digestHex = frame.digest.toLowerHex()
                        val segmentKey = dataKey.value
                        val plaintext = if (segmentKey == null) {
                            decryptCommit(legacyDecryptor, frame, commitAad(sequence, frame.digest), key)
                        } else {
                            val aad = commitAad(sequence, frame.digest, segment.index)
                            CompressedCommitPayload.decode(decryptCommit(compressedDecryptor, frame, aad, segmentKey))
                        }
                        EngineDataJsonCodec.decodeCommit(plaintext).also { decoded ->
                            require(decoded.commitSequence == sequence && decoded.commitSha256 == digestHex) {
                                "Encrypted commit frame identity mismatch"
                            }
                            EngineCommitIntegrity.verify(decoded)
                        }
                    }
                    val continueReading = consume(FrameResult(sequence, commit))
                    checkCancellation()
                    progress?.update(precedingBytes + offset)
                    if (!continueReading ||
                        (throughSequenceInclusive != null && sequence >= throughSequenceInclusive)
                    ) {
                        reachedUpperBound = true
                        break
                    }
                }
            }
            truncateAt?.let { length ->
                RandomAccessFile(segment.file, "rw").use { it.setLength(length) }
            }
            if (recoverTail) {
                // Authentication establishes identity, not durability. After process death or a
                // failed append, even a complete frame may exist only in the kernel page cache.
                // Sync once per recovered segment before accepting readback/publishing a snapshot.
                // This also persists a repaired tail; ordinary live reads never perform this sync.
                fileSystem.syncFile(segment.file)
            }
            precedingBytes += captured.length
            // A torn final uncommitted tail has been inspected and durably removed.
            if (!reachedUpperBound) progress?.update(precedingBytes)
        }
    }

    private fun writableSegment(frameBytes: Int, key: SecretKey): WritableSegment {
        val cached = writable
        if (cached != null && cached.fits(frameBytes)) {
            requireQuota(frameBytes.toLong())
            return cached
        }
        val last = cached?.segment ?: segments().lastOrNull()
        val length = cached?.bytes ?: last?.file?.length() ?: 0L
        if (cached == null && last != null) {
            val header = DataInputStream(FileInputStream(last.file)).use { readSegmentHeader(it, last.index) }
            val wrappedKey = header.wrappedKey
            if (wrappedKey != null) {
                val reopened = WritableSegment(last, length, unwrapSegmentKey(wrappedKey, last.index, key))
                if (reopened.fits(frameBytes)) {
                    requireQuota(frameBytes.toLong())
                    return reopened
                }
            } else if (length == header.size) {
                // An interrupted old writer may have published a segment header without a commit.
                // Reuse its index so it cannot become an empty interior segment after upgrading.
                requireQuota(frameBytes.toLong() + COMPRESSED_SEGMENT_HEADER_BYTES - length)
                forgetCommitLogLayout()
                fileSystem.deleteIfExists(last.file)
                check(!fileSystem.exists(last.file)) { "Cannot remove the empty legacy segment" }
                fileSystem.syncDirectory(commitDirectory)
                return createSegment(last.index, key)
            }
        }
        requireQuota(frameBytes.toLong() + COMPRESSED_SEGMENT_HEADER_BYTES)
        fileSystem.ensureDirectory(commitDirectory)
        return createSegment((last?.index ?: 0) + 1, key)
    }

    private fun WritableSegment.fits(frameBytes: Int): Boolean =
        bytes == COMPRESSED_SEGMENT_HEADER_BYTES || bytes + frameBytes <= maximumSegmentBytes

    private fun requireQuota(additionalBytes: Long) {
        require(storageBytes() + additionalBytes <= maximumLocalBytes - SNAPSHOT_RESERVE_BYTES) {
            "Study commit quota exceeded"
        }
    }

    /** Advances the cached layout by one exactly acknowledged append; a forgotten one stays forgotten. */
    private fun recordAppended(segment: WritableSegment, frameBytes: Int) {
        val bytes = commitLogBytes
        if (bytes == null) {
            forgetCommitLogLayout()
            return
        }
        commitLogBytes = Math.addExact(bytes, frameBytes.toLong())
        writable = segment.copy(bytes = Math.addExact(segment.bytes, frameBytes.toLong()))
    }

    /**
     * A new segment may leave an atomic-write witness beside it, which the next append's directory
     * listing must still refuse, so creating one forgets the cached layout.
     */
    private fun createSegment(index: Int, key: SecretKey): WritableSegment {
        forgetCommitLogLayout()
        require(index in 1..MAXIMUM_SEGMENT_INDEX) { "Commit segment index exhausted" }
        val file = commitDirectory.resolve("commits-${index.toString().padStart(8, '0')}.ptcs")
        require(!file.exists()) { "Commit segment already exists" }
        val dataKey = ByteArray(SEGMENT_KEY_BYTES).also(RANDOM::nextBytes)
        val segmentKey = SecretKeySpec(dataKey, "AES")
        val wrappedKey = try {
            encryptDocument(dataKey, key, compressedSegmentIdentity(index))
        } finally {
            dataKey.fill(0)
        }
        check(wrappedKey.size.toLong() == COMPRESSED_SEGMENT_HEADER_BYTES)
        AcknowledgedAtomicFile(file, fileSystem).write(wrappedKey)
        return WritableSegment(Segment(index, file), wrappedKey.size.toLong(), segmentKey)
    }

    private fun segmentSummaries(): List<SegmentSummary> {
        val segments = segments()
        return segments.mapIndexedNotNull { position, segment ->
            val range = segmentCommitHeaderRange(segment)
            if (range.isEmpty()) {
                require(position == segments.lastIndex) { "Empty interior commit segment" }
                return@mapIndexedNotNull null
            }
            SegmentSummary(segment, range.first, range.last, segment.file.length())
        }
    }

    private fun segmentCommitHeaderRange(segment: Segment): LongRange {
        var first: Long? = null
        var last: Long? = null
        DataInputStream(BufferedInputStream(FileInputStream(segment.file))).use { input ->
            val header = readSegmentHeader(input, segment.index)
            val length = segment.file.length()
            var offset = header.size
            while (offset < length) {
                val sequence = input.readLong()
                val ciphertextBytes = input.readInt()
                require(ciphertextBytes in MINIMUM_COMMIT_CIPHERTEXT_BYTES..header.maximumCiphertextBytes)
                input.skipFully(IV_BYTES + ciphertextBytes + COMMIT_DIGEST_BYTES)
                offset += FRAME_FIXED_BYTES + ciphertextBytes
                if (first == null) first = sequence
                last = sequence
            }
        }
        return first?.let { it..requireNotNull(last) } ?: LongRange.EMPTY
    }

    private fun repairSegmentResidue() {
        val entries = segmentEntries()
        val residueIndices = entries.mapNotNull { file ->
            (SEGMENT_PENDING_PATTERN.matchEntire(file.name)
                ?: SEGMENT_REPLACEMENT_PATTERN.matchEntire(file.name))
                ?.groupValues?.get(1)?.toInt()
        }.toSet()
        if (residueIndices.isEmpty()) return
        val finalIndex = maxOf(
            residueIndices.max(),
            entries.mapNotNull { SEGMENT_PATTERN.matchEntire(it.name)?.groupValues?.get(1)?.toInt() }.maxOrNull() ?: 0,
        )
        residueIndices.forEach { index ->
            val base = commitDirectory.resolve("commits-${index.toString().padStart(8, '0')}.ptcs")
            val atomic = AcknowledgedAtomicFile(base, fileSystem)
            val candidates = atomic.candidates()
            require(candidates.isNotEmpty()) { "Commit segment residue has no candidate" }
            val authoritative = candidates.maxBy { it.bytes.size }
            require(candidates.all { authoritative.bytes.hasPrefix(it.bytes) }) {
                "Commit segment candidates do not share one append-only history"
            }
            val acknowledged = candidates.singleOrNull { it.role == AcknowledgedFileCandidateRole.BASE }
            if (acknowledged == null && index == finalIndex && isIncompleteSegmentHeader(authoritative.bytes, index)) {
                // Segment creation publishes the header before appending anything. A crash writing
                // the final header can leave prefix witnesses and no base. They contain no commit.
                atomic.delete()
                return@forEach
            }
            if (acknowledged != null && acknowledged != authoritative) {
                DataInputStream(ByteArrayInputStream(acknowledged.bytes)).use { readSegmentHeader(it, index) }
            }
            DataInputStream(ByteArrayInputStream(authoritative.bytes)).use { readSegmentHeader(it, index) }
            atomic.write(authoritative.bytes)
        }
    }

    private fun isIncompleteSegmentHeader(bytes: ByteArray, index: Int): Boolean =
        isIncompleteHeader(bytes, segmentIdentity(LEGACY_SEGMENT_MAGIC, index), SEGMENT_IDENTITY_BYTES.toLong()) ||
            isIncompleteHeader(bytes, compressedSegmentIdentity(index), COMPRESSED_SEGMENT_HEADER_BYTES)

    private fun isIncompleteHeader(bytes: ByteArray, identity: ByteArray, headerBytes: Long): Boolean =
        bytes.size < headerBytes && (0 until minOf(bytes.size, identity.size)).all { bytes[it] == identity[it] }

    private fun segments(): List<Segment> = segmentEntries().map { file ->
        val residue = SEGMENT_PENDING_PATTERN.matchEntire(file.name)
            ?: SEGMENT_REPLACEMENT_PATTERN.matchEntire(file.name)
        residue?.let { throw IncompleteAtomicWrite(commitDirectory.resolve("commits-${it.groupValues[1]}.ptcs")) }
        val match = requireNotNull(SEGMENT_PATTERN.matchEntire(file.name)) {
            "Unexpected entry in commit storage: ${file.name}"
        }
        require(file.isFile) { "Commit segment is not a regular file" }
        Segment(match.groupValues[1].toInt(), file)
    }.sortedBy(Segment::index)

    private fun segmentEntries(): List<File> {
        if (!fileSystem.exists(commitDirectory)) return emptyList()
        require(fileSystem.isDirectory(commitDirectory)) { "Commit storage is not a directory" }
        return checkNotNull(fileSystem.listFiles(commitDirectory)) { "Cannot enumerate commit storage" }.toList()
    }

    private fun encodeFrame(sequence: Long, encrypted: EncryptedCommit, commitDigest: ByteArray): ByteArray =
        ByteBuffer.allocate(FRAME_FIXED_BYTES + encrypted.ciphertext.size)
            .putLong(sequence)
            .putInt(encrypted.ciphertext.size)
            .put(encrypted.iv)
            .put(encrypted.ciphertext)
            .put(commitDigest)
            .array()

    private fun encryptCommit(
        plaintext: ByteArray,
        sequence: Long,
        commitDigest: ByteArray,
        segment: WritableSegment,
    ): EncryptedCommit = (commitEncryptor ?: Cipher.getInstance(CIPHER_TRANSFORMATION).also {
        commitEncryptor = it
    }).run {
        init(Cipher.ENCRYPT_MODE, segment.dataKey)
        updateAAD(commitAad(sequence, commitDigest, segment.segment.index))
        check(iv.size == IV_BYTES) { "Invalid commit GCM IV" }
        EncryptedCommit(iv, doFinal(plaintext))
    }

    private fun decryptCommit(
        cipher: Cipher,
        frame: SealedFrame,
        aad: ByteArray,
        key: SecretKey,
    ): ByteArray = cipher.run {
        init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, frame.iv))
        updateAAD(aad)
        doFinal(frame.ciphertext)
    }

    private fun commitAad(sequence: Long, commitDigest: ByteArray, segmentIndex: Int? = null): ByteArray {
        val identity = if (segmentIndex == null) LEGACY_SEGMENT_MAGIC else compressedSegmentIdentity(segmentIndex)
        return ByteBuffer.allocate(identity.size + opaqueIdBytes.size + Long.SIZE_BYTES + COMMIT_DIGEST_BYTES)
            .put(identity)
            .put(opaqueIdBytes)
            .putLong(sequence)
            .put(commitDigest)
            .array()
    }

    private fun encryptDocument(
        plaintext: ByteArray,
        key: SecretKey,
        header: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key)
            updateAAD(documentAad(header))
        }
        check(cipher.iv.size == IV_BYTES) { "Android Keystore returned an invalid GCM IV" }
        return ByteBuffer.allocate(header.size + IV_BYTES + cipher.getOutputSize(plaintext.size))
            .put(header)
            .put(cipher.iv)
            .put(cipher.doFinal(plaintext))
            .array()
    }

    private fun decryptDocument(
        encoded: ByteArray,
        key: SecretKey,
        header: ByteArray,
        maximumPlaintextBytes: Int,
    ): ByteArray {
        require(encoded.size in header.size + IV_BYTES + GCM_TAG_BYTES + 2..
            header.size + IV_BYTES + GCM_TAG_BYTES + maximumPlaintextBytes
        ) { "Encrypted document has an invalid size" }
        val buffer = ByteBuffer.wrap(encoded)
        val actualHeader = ByteArray(header.size).also(buffer::get)
        require(actualHeader.contentEquals(header)) { "Unsupported encrypted storage document" }
        val iv = ByteArray(IV_BYTES).also(buffer::get)
        val ciphertext = ByteArray(buffer.remaining()).also(buffer::get)
        return Cipher.getInstance(CIPHER_TRANSFORMATION).run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            updateAAD(documentAad(header))
            doFinal(ciphertext)
        }.also { require(it.size <= maximumPlaintextBytes) { "Decrypted document is too large" } }
    }

    private fun documentAad(header: ByteArray): ByteArray = header + opaqueIdBytes

    private fun writeSnapshot(value: RuntimeDocument, key: SecretKey) {
        val encoded = EngineDataJsonCodec.encodeRuntime(value)
        require(encoded.size <= MAXIMUM_SNAPSHOT_BYTES) { "Runtime snapshot exceeds its bound" }
        val document = encryptDocument(encoded, key, RUNTIME_HEADER)
        snapshotBytes = null
        snapshotFile.write(document)
        snapshotPolicy.checkpointAcknowledged()
    }

    /** Exactly what a fresh scan of every candidate and commit entry would count, from the ledger. */
    private fun storageBytes(): Long {
        val snapshot = snapshotBytes ?: snapshotFile.storageBytes().also { snapshotBytes = it }
        val staged = pendingBytes ?: pendingFile.storageBytes().also { pendingBytes = it }
        val commits = commitLogBytes
            ?: segmentEntries().sumOf(fileSystem::regularFileSize).also { commitLogBytes = it }
        return snapshot + staged + commits
    }

    private fun forgetStorageLayout() {
        snapshotBytes = null
        pendingBytes = null
        forgetCommitLogLayout()
    }

    private fun forgetCommitLogLayout() {
        commitLogBytes = null
        writable = null
        commitEncryptor = null
    }

    private fun legacyStorageExists(): Boolean =
        rootDirectory.resolve("$opaqueId.metadata.ptc").exists() ||
            rootDirectory.resolve("$opaqueId.transaction.ptc").exists() ||
            rootDirectory.resolve("$opaqueId.events").exists()

    private fun existingKey(): SecretKey? =
        engineKey ?: keyAccess.existingKey()?.also { engineKey = it }
    private fun existingKeyOrThrow(): SecretKey = existingKey() ?: error("Encrypted experiment key is unavailable")

    private fun getOrCreateKey(): SecretKey = existingKey() ?: keyAccess.createKey().also { engineKey = it }

    private fun readSegmentHeader(input: DataInputStream, expectedIndex: Int): SegmentHeader {
        val magic = ByteArray(LEGACY_SEGMENT_MAGIC.size).also(input::readFully)
        require(input.readInt() == expectedIndex) { "Commit segment index mismatch" }
        return when {
            magic.contentEquals(LEGACY_SEGMENT_MAGIC) -> SegmentHeader(null)
            magic.contentEquals(COMPRESSED_SEGMENT_MAGIC) -> SegmentHeader(
                compressedSegmentIdentity(expectedIndex) +
                    ByteArray(IV_BYTES + SEGMENT_KEY_BYTES + GCM_TAG_BYTES).also(input::readFully),
            )
            else -> error("Unsupported commit segment format")
        }
    }

    private fun compressedSegmentIdentity(index: Int): ByteArray =
        segmentIdentity(COMPRESSED_SEGMENT_MAGIC, index)

    private fun segmentIdentity(magic: ByteArray, index: Int): ByteArray =
        ByteBuffer.allocate(SEGMENT_IDENTITY_BYTES).put(magic).putInt(index).array()

    private fun unwrapSegmentKey(wrappedKey: ByteArray, index: Int, key: SecretKey): SecretKey {
        val bytes = decryptDocument(wrappedKey, key, compressedSegmentIdentity(index), SEGMENT_KEY_BYTES)
        try {
            require(bytes.size == SEGMENT_KEY_BYTES) { "Invalid segment data key length" }
            return SecretKeySpec(bytes, "AES")
        } finally {
            bytes.fill(0)
        }
    }

    private fun DataInputStream.skipFully(bytes: Int) {
        var remaining = bytes
        while (remaining > 0) {
            val skipped = skipBytes(remaining)
            check(skipped > 0) { "Commit segment ended inside a validated frame" }
            remaining -= skipped
        }
    }

    private fun ByteArray.hasPrefix(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private fun String.hexToBytes(): ByteArray {
        require(length == COMMIT_DIGEST_BYTES * 2 && all { it in '0'..'9' || it in 'a'..'f' }) {
            "Invalid SHA-256 hex"
        }
        return ByteArray(COMMIT_DIGEST_BYTES) { index ->
            ((Character.digit(this[index * 2], 16) shl 4) or Character.digit(this[index * 2 + 1], 16)).toByte()
        }
    }

    private data class Segment(val index: Int, val file: File)
    private data class SegmentHeader(val wrappedKey: ByteArray?) {
        val size: Long = wrappedKey?.size?.toLong() ?: SEGMENT_IDENTITY_BYTES.toLong()
        val maximumCiphertextBytes: Int = GCM_TAG_BYTES + if (wrappedKey == null) {
            CompressedCommitPayload.MAXIMUM_JSON_BYTES
        } else {
            CompressedCommitPayload.MAXIMUM_PAYLOAD_BYTES
        }
    }
    private data class CapturedSegment(val segment: Segment, val length: Long)
    private data class WritableSegment(val segment: Segment, val bytes: Long, val dataKey: SecretKey)
    private data class PendingConsumer(val sequence: Long, val digest: String)
    private data class SegmentSummary(
        val segment: Segment,
        val firstCommit: Long,
        val lastCommit: Long,
        val bytes: Long,
    )
    private data class EncryptedCommit(val iv: ByteArray, val ciphertext: ByteArray)
    private class SealedFrame(val iv: ByteArray, val ciphertext: ByteArray, val digest: ByteArray)
    private data class FrameResult(val sequence: Long, val commit: EngineCommit?)

    /** At most one notification per percentage point; never one UI update per research event. */
    private class RecoveryScanProgress(
        private val totalBytes: Long,
        private val report: (StorageRecoveryProgress) -> Unit,
    ) {
        private var lastPercent = -1

        fun update(processedBytes: Long) {
            val progress = StorageRecoveryProgress(processedBytes, totalBytes)
            if (progress.percent == lastPercent) return
            lastPercent = progress.percent
            report(progress)
        }
    }

    private companion object {
        const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
        const val STORAGE_DIRECTORY = "experiments"
        const val IV_BYTES = 12
        const val GCM_TAG_BITS = 128
        const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        const val COMMIT_DIGEST_BYTES = 32
        const val MAXIMUM_SNAPSHOT_BYTES = 4 * 1024 * 1024
        const val MAXIMUM_PENDING_BYTES = 8 * 1024 * 1024
        const val MINIMUM_COMMIT_CIPHERTEXT_BYTES = GCM_TAG_BYTES + 2
        const val SEGMENT_KEY_BYTES = 32
        const val SEGMENT_IDENTITY_BYTES = 8 + Int.SIZE_BYTES
        const val COMPRESSED_SEGMENT_HEADER_BYTES =
            SEGMENT_IDENTITY_BYTES.toLong() + IV_BYTES + SEGMENT_KEY_BYTES + GCM_TAG_BYTES
        const val MAXIMUM_SEGMENT_BYTES = 64L * 1024 * 1024
        const val SNAPSHOT_RESERVE_BYTES = 4L * 1024 * 1024
        const val SCAN_BUFFER_BYTES = 256 * 1024
        const val MAXIMUM_SEGMENT_INDEX = 1_000_000_000
        const val MINIMUM_LOCAL_BYTES = 8L shl 20
        const val MAXIMUM_LOCAL_BYTES = 8L shl 30
        val RUNTIME_HEADER = "PTCRUN03".toByteArray(Charsets.US_ASCII)
        val PENDING_HEADER = "PTCPND03".toByteArray(Charsets.US_ASCII)
        val LEGACY_SEGMENT_MAGIC = "PTCENG03".toByteArray(Charsets.US_ASCII)
        val COMPRESSED_SEGMENT_MAGIC = "PTCENG04".toByteArray(Charsets.US_ASCII)
        val RANDOM = SecureRandom()
        val SEGMENT_PATTERN = Regex("commits-([0-9]{8})\\.ptcs")
        val SEGMENT_PENDING_PATTERN = Regex("\\.commits-([0-9]{8})\\.ptcs\\.pending")
        val SEGMENT_REPLACEMENT_PATTERN = Regex("\\.commits-([0-9]{8})\\.ptcs\\.replacement")
        val FRAME_FIXED_BYTES = Long.SIZE_BYTES + Int.SIZE_BYTES + IV_BYTES + COMMIT_DIGEST_BYTES

        fun appendFrameDurably(file: File, frame: ByteArray) {
            RandomAccessFile(file, "rw").use { output ->
                output.seek(output.length())
                output.write(frame)
                output.fd.sync()
            }
        }

        fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}
