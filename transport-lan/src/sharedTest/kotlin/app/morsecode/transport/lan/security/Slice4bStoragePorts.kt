package app.morsecode.transport.lan.security

import app.morsecode.core.storage.transfer.AppPrivatePartial
import app.morsecode.core.storage.transfer.AppPrivatePartialStore
import app.morsecode.core.storage.transfer.DestinationOpen
import app.morsecode.core.storage.transfer.DestinationPublisher
import app.morsecode.core.storage.transfer.DestinationSession
import app.morsecode.core.storage.transfer.DestinationSessionState
import app.morsecode.core.storage.transfer.DestinationWrite
import app.morsecode.core.storage.transfer.FingerprintOutcome
import app.morsecode.core.storage.transfer.PartialIdentity
import app.morsecode.core.storage.transfer.FlushDurability
import app.morsecode.core.storage.transfer.SessionVerification
import app.morsecode.core.storage.transfer.SourceChangePolicy
import app.morsecode.core.storage.transfer.SourceFingerprint
import app.morsecode.core.storage.transfer.SourceFingerprintResult
import app.morsecode.core.storage.transfer.SourceReadResult
import app.morsecode.core.storage.transfer.TransferSource
import app.morsecode.core.storage.transfer.TransferStorageError
import app.morsecode.core.storage.transfer.TransferStorageErrorCategory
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/*
 * Test-source-set bridges to the existing storage contracts. They are compiled
 * into neither the app nor a production library. The lease is derived from the
 * claimed authenticated channel; it is not an independent payload authority.
 */
internal class Slice4bSourcePort(
    private val source: TransferSource,
    private val original: SourceFingerprint,
    private val totalBytes: Long,
    private val lease: Slice4bLease,
) : SingleFileSource, AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val active = AtomicReference<TypedSourceReader?>(null)

    override fun openFreshReader(): PortResult<RuntimeTypedReader> {
        if (closed.get() || !lease.live()) return PortResult.Cancelled
        if (!fingerprintMatches()) return PortResult.Failed(TransferError.SourceUnavailable("source changed or unavailable"))
        val opened = TypedSourceReader.openAt(source, 0L)
        if (opened is TypedSourceOpen.Failed) {
            return if (opened.error.category == TransferStorageErrorCategory.CANCELLED) PortResult.Cancelled
            else PortResult.Failed(sourceFailure(opened.error.category))
        }
        val reader = (opened as TypedSourceOpen.Opened).reader
        if (!active.compareAndSet(null, reader)) {
            reader.close()
            return PortResult.Failed(TransferError.SourceUnavailable("source already open"))
        }
        if (closed.get() || !lease.live() || !fingerprintMatches()) {
            release(reader)
            return if (closed.get() || !lease.live()) PortResult.Cancelled
            else PortResult.Failed(TransferError.SourceUnavailable("source changed or unavailable"))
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
                    } else RuntimeReadResult.Failed(sourceFailure(result.error.category))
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

    override fun toString(): String = "Slice4bSourcePort([redacted])"
}

/**
 * A session over an exclusively-created app-private partial. Both the runtime
 * readback and DestinationSession receive the very same verification source,
 * derived from the very same partial used for writes. A caller cannot pair an
 * unrelated readback with a session and accidentally verify the wrong file.
 * Staged SAF publication may use this same private partial as its staging file.
 */
internal class Slice4bOpenedDestination private constructor(
    val opened: DestinationOpen.Opened,
    val verificationSource: VerificationSource,
) {
    companion object {
        fun createFresh(
            transferId: TransferId,
            totalBytes: Long,
            store: AppPrivatePartialStore,
            identity: PartialIdentity,
            publisher: DestinationPublisher,
        ): Slice4bOpenedDestination? {
            var reserved = false
            var partial: AppPrivatePartial? = null
            try {
                val file = store.fileFor(identity)
                val parent = file.parentFile ?: return null
                if (!parent.isDirectory && !parent.mkdirs()) return null
                // Never adopt or delete a partial left by a previous session.
                // The exclusive reservation also prevents two fresh owners.
                if (!file.createNewFile()) return null
                reserved = true
                val target = store.open(identity)
                partial = target
                if (target.length() != 0L) return null
                val source = target.verificationSource()
                val result = DestinationSession.open(
                    transferId = transferId,
                    identity = identity,
                    sink = target,
                    declaredSizeBytes = totalBytes,
                    verificationSource = source,
                    publisher = publisher,
                    abortAction = {
                        target.close()
                        if (store.delete(identity)) null else TransferStorageError.Io("delete")
                    },
                    resources = listOf(target),
                )
                if (result !is DestinationOpen.Opened || result.frontier != 0L || result.requiresTruncation) return null
                // The session now owns both the partial and its abort action.
                partial = null
                reserved = false
                return Slice4bOpenedDestination(result, source)
            } catch (_: Exception) {
                return null
            } finally {
                runCatching { partial?.close() }
                if (reserved) runCatching { store.delete(identity) }
            }
        }
    }
}

/**
 * The factory owns cleanup if it throws or refuses before returning an opened
 * session. Once returned, this port owns the session, including abort and close.
 */
internal fun interface Slice4bDestinationFactory {
    fun open(): Slice4bOpenedDestination?
}

internal class Slice4bDestinationPort(
    private val transferId: TransferId,
    private val totalBytes: Long,
    private val expected: Sha256Digest,
    private val factory: Slice4bDestinationFactory,
    private val lease: Slice4bLease,
) : SingleFileDestination, AutoCloseable {
    private var session: DestinationSession? = null
    private var verificationSource: VerificationSource? = null
    private val closed = AtomicBoolean(false)
    private val ownershipLock = Any()
    private var opening = false
    private var ownsFreshPartial = false
    private var commitAttempted = false
    // A checkpoint call can persist just as expiry closes the channel. Once an
    // outcome may have reached the durable store, deleting this partial would
    // risk discarding bytes that a later store read reports as confirmed.
    private var checkpointMayHavePersisted = false

    override fun openFresh(): PortResult<Unit> {
        if (closed.get() || !lease.live()) return PortResult.Cancelled
        synchronized(ownershipLock) {
            if (closed.get()) return PortResult.Cancelled
            if (session != null || opening) return PortResult.Failed(destinationFailure())
            opening = true
        }
        // Do not hold the ownership lock across a potentially blocking open.
        // A concurrent close marks the port closed; the opener then disposes
        // any session that arrives after the close instead of leaking it.
        val parts = try { factory.open() } catch (_: Exception) { null }
        var dispose: DestinationOpen.Opened? = null
        val outcome = synchronized(ownershipLock) {
            opening = false
            if (parts == null) {
                if (closed.get() || !lease.live()) PortResult.Cancelled else PortResult.Failed(destinationFailure())
            } else {
                val opened = parts.opened
                val valid = opened.session.transferId == transferId && opened.frontier == 0L && !opened.requiresTruncation &&
                    opened.session.expectedFrontier == 0L && opened.session.confirmedFrontier == 0L
                if (closed.get() || !lease.live() || !valid) {
                    dispose = opened
                    if (closed.get() || !lease.live()) PortResult.Cancelled else PortResult.Failed(destinationFailure())
                } else {
                    session = opened.session
                    verificationSource = parts.verificationSource
                    ownsFreshPartial = true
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
        return if (result is app.morsecode.core.storage.transfer.CommitResult.Committed) {
            PortResult.Success(Unit)
        } else PortResult.Indeterminate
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
        if (ownsFreshPartial && !commitAttempted && !checkpointMayHavePersisted && target.confirmedFrontier == 0L &&
            target.currentState != DestinationSessionState.COMMITTED
        ) runCatching { target.abort() }
        target.close()
    }

    override fun toString(): String = "Slice4bDestinationPort([redacted])"
}

internal class Slice4bSnapshotPort(
    private val store: TransferSnapshotStore,
    private val destination: Slice4bDestinationPort?,
    private val lease: Slice4bLease,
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
        // Room can translate an exception raised after an uncertain write into a
        // typed failure. Do not manufacture a definite reducer failure event.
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

    override fun toString(): String = "Slice4bSnapshotPort([redacted])"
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
