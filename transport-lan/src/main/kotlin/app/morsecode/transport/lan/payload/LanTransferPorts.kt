package app.morsecode.transport.lan.payload

import app.morsecode.core.storage.transfer.AppPrivatePartial
import app.morsecode.core.storage.transfer.AppPrivatePartialStore
import app.morsecode.core.storage.transfer.CommitResult
import app.morsecode.core.storage.transfer.DestinationOpen
import app.morsecode.core.storage.transfer.DestinationPublisher
import app.morsecode.core.storage.transfer.DestinationSession
import app.morsecode.core.storage.transfer.DestinationSessionState
import app.morsecode.core.storage.transfer.DestinationWrite
import app.morsecode.core.storage.transfer.FingerprintOutcome
import app.morsecode.core.storage.transfer.FlushDurability
import app.morsecode.core.storage.transfer.PartialIdentity
import app.morsecode.core.storage.transfer.SessionVerification
import app.morsecode.core.storage.transfer.SourceChangePolicy
import app.morsecode.core.storage.transfer.SourceFingerprint
import app.morsecode.core.storage.transfer.SourceFingerprintResult
import app.morsecode.core.storage.transfer.SourceReadResult
import app.morsecode.core.storage.transfer.SourceResumeDecision
import app.morsecode.core.storage.transfer.SourceResumePolicy
import app.morsecode.core.storage.transfer.TransferSource
import app.morsecode.core.storage.transfer.TransferStorageError
import app.morsecode.core.storage.transfer.TransferStorageErrorCategory
import app.morsecode.core.storage.transfer.TruncateOutcome
import app.morsecode.core.storage.transfer.TypedSourceOpen
import app.morsecode.core.storage.transfer.TypedSourceReader
import app.morsecode.core.storage.transfer.VerificationSource
import app.morsecode.core.transfer.error.TransferError
import app.morsecode.core.transfer.identity.ConfirmedOffset
import app.morsecode.core.transfer.identity.TransferId
import app.morsecode.core.transfer.integrity.Sha256Digest
import app.morsecode.core.transfer.model.TransferSnapshot
import app.morsecode.core.transfer.persistence.StoreReadResult
import app.morsecode.core.transfer.persistence.StoreResult
import app.morsecode.core.transfer.persistence.TransferSnapshotStore
import app.morsecode.core.transfer.runtime.PortResult
import app.morsecode.core.transfer.runtime.RuntimeReadResult
import app.morsecode.core.transfer.runtime.RuntimeTypedReader
import app.morsecode.core.transfer.runtime.SingleFileDestination
import app.morsecode.core.transfer.runtime.SingleFileSnapshotStore
import app.morsecode.core.transfer.runtime.SingleFileSource
import app.morsecode.transport.lan.security.AuthenticatedControlAuthority
import app.morsecode.transport.lan.security.LanMultiplexedRecordChannel
import app.morsecode.core.transfer.session.MonotonicClock
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/*
 * Production bridges from the transfer runtime's ports to core-storage's typed
 * source/destination contracts and the durable snapshot store. These are the
 * production counterparts of the Slice 4B test bridges: same durability
 * ordering (checkpoint acknowledged into the destination session only after
 * the snapshot store confirms it; commit attempted only after read-back
 * verification), extended with resume-aware opens at a confirmed offset.
 */

/**
 * Liveness tied to the claimed authority, the multiplexer and the authenticated expiry.
 *
 * [authorityClosed] is a predicate rather than the authority itself: the
 * production pairing path surrenders its channel without an authority ever
 * reaching the engine (the claim happened inside the provider), and its
 * liveness answer is simply "never closed out from under the multiplexer".
 */
internal class LanTransferLease(
    private val authorityClosed: () -> Boolean,
    private val mux: LanMultiplexedRecordChannel,
    private val clock: MonotonicClock,
    private val expiresAt: Long,
) {
    private var lastNow = -1L

    @Synchronized
    fun live(): Boolean {
        if (authorityClosed() || !mux.isOpen()) return false
        val now = try { clock.nowMillis() } catch (_: Exception) { -1L }
        if (now < 0L || (lastNow >= 0L && now < lastNow) || now >= expiresAt) {
            mux.close()
            return false
        }
        lastNow = now
        return true
    }
}

internal class LanTransferSourcePort(
    private val source: TransferSource,
    private val original: SourceFingerprint,
    private val totalBytes: Long,
    private val expectedSha256: Sha256Digest,
    private val lease: LanTransferLease,
) : SingleFileSource, AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val active = AtomicReference<TypedSourceReader?>(null)

    override fun openFreshReader(): PortResult<RuntimeTypedReader> = openAtOffset(0L)

    override fun openReaderAt(offset: Long): PortResult<RuntimeTypedReader> = openAtOffset(offset)

    private fun openAtOffset(offset: Long): PortResult<RuntimeTypedReader> {
        if (closed.get() || !lease.live()) return PortResult.Cancelled
        if (offset < 0L || offset > totalBytes) {
            return PortResult.Failed(TransferError.SourceUnavailable("source offset outside the delivery"))
        }
        if (!fingerprintMatches()) {
            return PortResult.Failed(TransferError.SourceUnavailable("source changed or unavailable"))
        }
        val opened = if (offset == 0L) {
            TypedSourceReader.openAt(source, 0L)
        } else {
            // Resume revalidates the fingerprint under the retained digest
            // policy immediately before the typed opener seeks.
            when (val decision = SourceResumePolicy.authorize(original, source.fingerprint(), expectedSha256)) {
                is SourceResumeDecision.Ready -> TypedSourceReader.openAt(source, offset, decision)
                is SourceResumeDecision.Refused -> return PortResult.Failed(
                    if (decision.fingerprintOutcome == FingerprintOutcome.PERMISSION_REVOKED) {
                        TransferError.PermissionRevoked("source permission revoked")
                    } else {
                        TransferError.SourceUnavailable("source changed or unavailable")
                    },
                )
            }
        }
        if (opened is TypedSourceOpen.Failed) {
            return if (opened.error.category == TransferStorageErrorCategory.CANCELLED) {
                PortResult.Cancelled
            } else {
                PortResult.Failed(sourceFailure(opened.error.category))
            }
        }
        val reader = (opened as TypedSourceOpen.Opened).reader
        if (!active.compareAndSet(null, reader)) {
            reader.close()
            return PortResult.Failed(TransferError.SourceUnavailable("source already open"))
        }
        if (closed.get() || !lease.live() || !fingerprintMatches()) {
            release(reader)
            return if (closed.get() || !lease.live()) {
                PortResult.Cancelled
            } else {
                PortResult.Failed(TransferError.SourceUnavailable("source changed or unavailable"))
            }
        }
        return PortResult.Success(object : RuntimeTypedReader {
            override fun read(buffer: ByteArray, offset: Int, length: Int): RuntimeReadResult {
                if (closed.get() || !lease.live()) return RuntimeReadResult.Cancelled
                val result = reader.read(buffer, offset, length)
                if (closed.get() || !lease.live()) {
                    buffer.fill(0, offset, offset + length)
                    return RuntimeReadResult.Cancelled
                }
                return when (result) {
                    is SourceReadResult.Data -> RuntimeReadResult.Data(result.count)
                    SourceReadResult.EndOfSource -> RuntimeReadResult.EndOfSource
                    is SourceReadResult.Failure -> if (result.error.category == TransferStorageErrorCategory.CANCELLED) {
                        RuntimeReadResult.Cancelled
                    } else {
                        RuntimeReadResult.Failed(sourceFailure(result.error.category))
                    }
                }
            }

            override fun close() = release(reader)
        })
    }

    private fun fingerprintMatches(): Boolean = try {
        val current = source.fingerprint()
        val size = (current as? SourceFingerprintResult.Available)?.fingerprint?.sizeBytes
        original.sizeBytes == totalBytes && size == totalBytes && source.sizeBytes == totalBytes &&
            when (SourceChangePolicy.evaluate(original, current)) {
                FingerprintOutcome.STRONG_MATCH, FingerprintOutcome.WEAK_MATCH,
                FingerprintOutcome.MISSING_METADATA -> true
                FingerprintOutcome.DEFINITE_CHANGE, FingerprintOutcome.PERMISSION_REVOKED,
                FingerprintOutcome.UNAVAILABLE -> false
            }
    } catch (_: Exception) {
        false
    }

    private fun release(reader: TypedSourceReader) {
        if (active.compareAndSet(reader, null)) reader.close()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        active.getAndSet(null)?.close()
    }

    override fun toString(): String = "LanTransferSourcePort([redacted])"
}

internal class LanTransferOpenedDestination(
    val opened: DestinationOpen.Opened,
    val verificationSource: VerificationSource,
)

/**
 * Opens (or creates) the app-private partial for one transfer at the given
 * confirmed offset. Returns null on any refusal; the factory owns cleanup of
 * anything it created before returning.
 */
internal fun interface LanTransferDestinationFactory {
    fun open(confirmedBytes: Long): LanTransferOpenedDestination?
}

/**
 * Opens the partial over [partialStore] for [identity]. A partial shorter
 * than [confirmedBytes] is refused outright (acknowledged bytes must be on
 * disk); a longer one is truncated back to the confirmed frontier, which is
 * the documented reconciliation for bytes written but never checkpointed.
 * A fresh (zero-offset) open of an existing partial likewise truncates any
 * unconfirmed residue of the same transfer.
 */
internal fun openLanTransferDestination(
    transferId: TransferId,
    identity: PartialIdentity,
    totalBytes: Long,
    expectedSha256: Sha256Digest,
    confirmedBytes: Long,
    partialStore: AppPrivatePartialStore,
    publisher: DestinationPublisher,
): LanTransferOpenedDestination? {
    var created = false
    var handedOff = false
    var partial: AppPrivatePartial? = null
    try {
        val file = partialStore.fileFor(identity)
        val parent = file.parentFile ?: return null
        if (!parent.isDirectory && !parent.mkdirs()) return null
        if (!file.exists()) {
            if (confirmedBytes > 0L) return null
            if (!file.createNewFile()) return null
            created = true
        }
        val target = partialStore.open(identity)
        partial = target
        val source = target.verificationSource()
        val result = DestinationSession.open(
            transferId = transferId,
            identity = identity,
            sink = target,
            declaredSizeBytes = totalBytes,
            verificationSource = source,
            publisher = publisher,
            retainedExpectedSha256 = expectedSha256,
            initialConfirmedBytes = confirmedBytes,
            abortAction = {
                target.close()
                if (partialStore.delete(identity)) null else TransferStorageError.Io("delete")
            },
            resources = listOf(target),
        )
        if (result !is DestinationOpen.Opened) return null
        if (result.requiresTruncation) {
            val truncated = result.session.truncateTo(confirmedBytes)
            if (truncated !is TruncateOutcome.Truncated) {
                runCatching { result.session.close() }
                return null
            }
        }
        if (result.frontier != confirmedBytes || result.session.confirmedFrontier != confirmedBytes ||
            result.session.expectedFrontier != confirmedBytes
        ) {
            runCatching { result.session.close() }
            return null
        }
        // The session now owns the partial and its abort action.
        partial = null
        handedOff = true
        return LanTransferOpenedDestination(result, source)
    } catch (_: Exception) {
        return null
    } finally {
        if (!handedOff) {
            runCatching { partial?.close() }
            if (created && partialStore.fileFor(identity).let { it.exists() && it.length() == 0L }) {
                // Best-effort removal of an empty file a refused open created.
                runCatching { partialStore.delete(identity) }
            }
        }
    }
}

internal class LanTransferDestinationPort(
    private val transferId: TransferId,
    private val totalBytes: Long,
    private val expected: Sha256Digest,
    private val factory: LanTransferDestinationFactory,
    private val deleteStrayPartial: () -> Boolean,
    private val lease: LanTransferLease,
) : SingleFileDestination, AutoCloseable {
    private var session: DestinationSession? = null
    private var verificationSource: VerificationSource? = null
    private val closed = AtomicBoolean(false)
    private val ownershipLock = Any()
    private var opening = false
    private var commitAttempted = false
    // A checkpoint call can persist just as expiry closes the channel. Once an
    // outcome may have reached the durable store, deleting this partial would
    // risk discarding bytes that a later store read reports as confirmed.
    private var checkpointMayHavePersisted = false

    override fun openFresh(): PortResult<Unit> = openAt(0L)

    override fun openPartialAt(offset: Long): PortResult<Unit> = openAt(offset)

    private fun openAt(offset: Long): PortResult<Unit> {
        if (closed.get() || !lease.live()) return PortResult.Cancelled
        // A resume or retry reopens this destination at its confirmed offset while the
        // previous session is still live: that session's file holds written-but-
        // unconfirmed residue past the frontier, which the fresh open truncates back
        // to the durable frontier. Session close never deletes the partial, so the
        // detach below cannot lose acknowledged bytes.
        synchronized(ownershipLock) {
            if (closed.get()) return PortResult.Cancelled
            if (opening) return PortResult.Failed(destinationFailure())
            val current = session
            if (current != null && !commitAttempted) {
                // Close, never abort: session close keeps the partial file, and the
                // fresh open below truncates any written-but-uncheckpointed residue
                // back to the durable frontier. checkpointMayHavePersisted must not
                // block this: it is set by the first checkpoint and would otherwise
                // refuse every post-first-chunk resume.
                session = null
                verificationSource = null
                runCatching { current.close() }
            }
            if (session != null) return PortResult.Failed(destinationFailure())
            opening = true
        }
        // Do not hold the ownership lock across a potentially blocking open.
        // A concurrent close marks the port closed; the opener then disposes
        // any session that arrives after the close instead of leaking it.
        val parts = try { factory.open(offset) } catch (_: Exception) { null }
        var dispose: DestinationOpen.Opened? = null
        val outcome = synchronized(ownershipLock) {
            opening = false
            if (parts == null) {
                if (closed.get() || !lease.live()) PortResult.Cancelled else PortResult.Failed(destinationFailure())
            } else {
                val opened = parts.opened
                val valid = opened.session.transferId == transferId && opened.frontier == offset &&
                    opened.session.expectedFrontier == offset && opened.session.confirmedFrontier == offset
                if (closed.get() || !lease.live() || !valid) {
                    dispose = opened
                    if (closed.get() || !lease.live()) PortResult.Cancelled else PortResult.Failed(destinationFailure())
                } else {
                    session = opened.session
                    verificationSource = parts.verificationSource
                    // The flag tracks the live session only: a checkpoint that may
                    // have persisted against the detached predecessor says nothing
                    // about this session's bytes.
                    checkpointMayHavePersisted = false
                    PortResult.Success(Unit)
                }
            }
        }
        dispose?.let { abandoned ->
            if (abandoned.frontier == 0L && !abandoned.requiresTruncation &&
                abandoned.session.confirmedFrontier == 0L
            ) runCatching { abandoned.session.abort() }
            runCatching { abandoned.session.close() }
        }
        return outcome
    }

    override fun deletePartial(): PortResult<Unit> {
        if (closed.get() || !lease.live()) return PortResult.Cancelled
        if (commitAttempted) return PortResult.Failed(destinationFailure())
        val target = synchronized(ownershipLock) {
            val owned = session
            session = null
            verificationSource = null
            owned
        }
        if (target != null) {
            // Abort deletes the partial through the session's abort action.
            runCatching { target.abort() }
            runCatching { target.close() }
            return PortResult.Success(Unit)
        }
        return if (deleteStrayPartial()) PortResult.Success(Unit) else PortResult.Failed(destinationFailure())
    }

    override fun writeDurably(offset: Long, bytes: ByteArray): PortResult<Unit> {
        if (closed.get() || !lease.live()) return PortResult.Cancelled
        val target = session ?: return PortResult.Failed(destinationFailure())
        val written = try { target.writeAt(offset, bytes) } catch (_: Exception) { return PortResult.Indeterminate }
        if (closed.get() || !lease.live()) return PortResult.Indeterminate
        return when (written) {
            is DestinationWrite.Written -> when (written.durability) {
                FlushDurability.DurableFlushSupported -> PortResult.Success(Unit)
                FlushDurability.FlushAttemptedGuaranteeUnknown, FlushDurability.FlushUnsupported,
                is FlushDurability.FlushFailed -> PortResult.Failed(destinationFailure())
            }
            is DestinationWrite.Rejected -> PortResult.Failed(destinationFailure())
            is DestinationWrite.Failed -> PortResult.Failed(storageFailure(written.error.category, totalBytes))
        }
    }

    /** Mark ambiguity before entering the actual durable store, including a concurrent expiry. */
    fun checkpointStarting() { checkpointMayHavePersisted = true }

    /** Called only after the actual snapshot store has durably saved the checkpoint. */
    fun acceptDurableCheckpoint(offset: Long): Boolean {
        val target = session ?: return false
        return try { target.acknowledge(offset) == null } catch (_: Exception) { false }
    }

    override fun openVerification(): PortResult<RuntimeTypedReader> {
        if (closed.get() || !lease.live()) return PortResult.Cancelled
        val target = session ?: return PortResult.Failed(destinationFailure())
        val source = verificationSource ?: return PortResult.Failed(destinationFailure())
        if (target.expectedFrontier != totalBytes || target.confirmedFrontier != totalBytes) {
            return PortResult.Failed(destinationFailure())
        }
        return PortResult.Success(object : RuntimeTypedReader {
            private var position = 0L
            private var readerClosed = false
            override fun read(buffer: ByteArray, offset: Int, length: Int): RuntimeReadResult {
                if (readerClosed || closed.get() || !lease.live()) return RuntimeReadResult.Cancelled
                val count = try { source.read(position, buffer, offset, length) } catch (_: Exception) {
                    return RuntimeReadResult.Failed(destinationFailure())
                }
                if (closed.get() || !lease.live()) {
                    buffer.fill(0, offset, offset + length)
                    return RuntimeReadResult.Cancelled
                }
                return when {
                    count == -1 -> RuntimeReadResult.EndOfSource
                    count <= 0 || count > length -> RuntimeReadResult.Failed(destinationFailure())
                    else -> { position += count.toLong(); RuntimeReadResult.Data(count) }
                }
            }
            override fun close() { readerClosed = true }
        })
    }

    override fun commitVerified(): PortResult<Unit> {
        if (closed.get() || !lease.live()) return PortResult.Cancelled
        val target = session ?: return PortResult.Failed(destinationFailure())
        if (target.expectedFrontier != totalBytes || target.confirmedFrontier != totalBytes) {
            return PortResult.Failed(destinationFailure())
        }
        // DestinationSession uses the existing DestinationVerifier. The runtime
        // has also read back the partial and compared its exact declared length.
        val checked = try { target.verify(expected, isCancelled = { closed.get() || !lease.live() }) }
        catch (_: Exception) { return PortResult.Indeterminate }
        if (closed.get() || !lease.live()) return PortResult.Cancelled
        if (checked !is SessionVerification.Verified || !checked.matchedExpected ||
            checked.bytes != totalBytes || checked.digest != expected
        ) return PortResult.Failed(destinationFailure())
        commitAttempted = true
        val result = try { target.commit() } catch (_: Exception) { return PortResult.Indeterminate }
        if (closed.get() || !lease.live()) return PortResult.Indeterminate
        // A publisher refusal cannot establish whether it published before failing.
        return if (result is CommitResult.Committed) PortResult.Success(Unit) else PortResult.Indeterminate
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val target = synchronized(ownershipLock) {
            val owned = session
            session = null
            verificationSource = null
            owned
        } ?: return
        // Never delete an acknowledged partial or one whose publication may
        // have occurred. Both are left for reconciliation, not a guessed retry.
        if (!commitAttempted && !checkpointMayHavePersisted && target.confirmedFrontier == 0L &&
            target.currentState == DestinationSessionState.OPEN
        ) runCatching { target.abort() }
        target.close()
    }

    override fun toString(): String = "LanTransferDestinationPort([redacted])"
}

internal class LanTransferSnapshotPort(
    private val store: TransferSnapshotStore,
    private val destination: LanTransferDestinationPort?,
    private val lease: LanTransferLease,
) : SingleFileSnapshotStore {
    override fun loadSnapshot(transferId: TransferId): PortResult<TransferSnapshot?> {
        if (!lease.live()) return PortResult.Cancelled
        val result = try { store.loadTransfer(transferId) } catch (_: Exception) { return PortResult.Indeterminate }
        if (!lease.live()) return PortResult.Cancelled
        return when (result) {
            is StoreReadResult.Found -> PortResult.Success(result.value)
            StoreReadResult.Missing -> PortResult.Success(null)
            is StoreReadResult.Failed -> PortResult.Failed(persistenceFailure())
        }
    }

    override fun saveTransition(previous: TransferSnapshot?, current: TransferSnapshot): PortResult<Unit> {
        if (!lease.live()) return PortResult.Cancelled
        val result = try { store.saveTransition(previous, current, emptyList()) }
        catch (_: Exception) { return PortResult.Indeterminate }
        if (!lease.live()) return PortResult.Indeterminate
        // StoreResult.Failed does not promise the transaction did not commit:
        // the database adapter can translate an exception raised after an
        // uncertain write into a typed failure. Do not manufacture a definite
        // reducer failure event.
        return if (result is StoreResult.Ok) PortResult.Success(Unit) else PortResult.Indeterminate
    }

    override fun saveCheckpoint(transferId: TransferId, offset: ConfirmedOffset): PortResult<Unit> {
        if (!lease.live()) return PortResult.Cancelled
        // Record possible persistence *before* entering storage. Expiry may
        // close the socket while the database call is in flight; a successful
        // commit must not be followed by deletion of its confirmed partial.
        destination?.checkpointStarting()
        val result = try { store.saveCheckpoint(transferId, offset) }
        catch (_: Exception) { return PortResult.Indeterminate }
        // A typed store failure may also conceal a commit whose outcome is
        // unknown. Retain the partial and require reconciliation, never an ACK
        // or a definite checkpoint-failed event based on that response alone.
        if (result !is StoreResult.Ok) return PortResult.Indeterminate
        // This is only the in-memory DestinationSession promotion. It is safe
        // and necessary even if the lease expired just after the durable save;
        // it never authorizes a wire ACK once the lease is no longer live.
        if (destination != null && !destination.acceptDurableCheckpoint(offset.value)) return PortResult.Indeterminate
        return if (lease.live()) PortResult.Success(Unit) else PortResult.Indeterminate
    }

    override fun toString(): String = "LanTransferSnapshotPort([redacted])"
}

private fun persistenceFailure(): TransferError = TransferError.PersistenceFailure("saved", false)
private fun destinationFailure(): TransferError = TransferError.DestinationUnavailable("destination operation failed")
private fun sourceFailure(category: TransferStorageErrorCategory): TransferError =
    if (category == TransferStorageErrorCategory.PERMISSION_REVOKED) TransferError.PermissionRevoked("source permission revoked")
    else TransferError.SourceUnavailable("source operation failed")
private fun storageFailure(category: TransferStorageErrorCategory, size: Long): TransferError = when (category) {
    TransferStorageErrorCategory.PERMISSION_REVOKED -> TransferError.PermissionRevoked("destination permission revoked")
    TransferStorageErrorCategory.INSUFFICIENT_SPACE -> TransferError.StorageFull(size)
    else -> destinationFailure()
}

/** The published-file name for an inbound delivery: a bare display name, never a path. */
internal fun lanReceivedFileName(displayName: String): String {
    val bare = displayName.substringAfterLast('/').substringAfterLast('\\')
        .filter { it.code >= 0x20 && it.code != 0x7f }
        .trim()
    val bounded = bare.take(128)
    return bounded.takeIf { it.isNotBlank() && !it.startsWith(".") } ?: "received-file"
}

/** A name in [directory] that does not collide with an existing file. */
internal fun lanCollisionFreeReceivedFile(directory: File, displayName: String): File {
    val name = lanReceivedFileName(displayName)
    val direct = File(directory, name)
    if (!direct.exists()) return direct
    val stem = name.substringBeforeLast('.', name)
    val extension = name.substringAfterLast('.', "")
    for (index in 1..999) {
        val suffix = if (extension.isEmpty()) " ($index)" else " ($index).$extension"
        val candidate = File(directory, stem + suffix)
        if (!candidate.exists()) return candidate
    }
    return File(directory, "$name-${System.nanoTime()}")
}
