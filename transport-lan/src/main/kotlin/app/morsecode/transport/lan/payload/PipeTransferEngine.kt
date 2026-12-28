/*
 * Milestone 10 — the Nearby sibling of [LanTransferEngine].
 *
 * The delivery state machine is shared: both engines attach a claimed authenticated session to
 * the one [LanTransferSession] over a [app.morsecode.transport.lan.security.MultiplexedRecordWire],
 * so snapshot persistence, resume, chunk driving and teardown exist in exactly one implementation.
 * This file owns only the pipe attach paths — claiming an authority over an engine-pump session,
 * or accepting inputs surrendered by an installed pipe control channel — and the payload gate
 * consultation that mints the one authority token this attach can present. Nothing here
 * manufactures authority: without a live claim (or a live surrender) there is no session, no
 * runtime and no frame path, exactly as on LAN.
 *
 * The two attach paths mirror the LAN engine's, including their failure contract: any refusal
 * spends the authority (or destroys the surrendered inputs) and closes the transport, because a
 * half-started multiplexer must never be handed back to control-only use.
 *
 * STATUS
 *   Experimental, project-defined, not independently cryptographically reviewed. See
 *   doc/security/owner-risk-waiver-2026-10-19.md.
 */

package app.morsecode.transport.lan.payload

import app.morsecode.core.storage.transfer.AppPrivatePartialStore
import app.morsecode.core.transfer.model.TransferSnapshot
import app.morsecode.core.transfer.persistence.TransferSnapshotStore
import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.core.transfer.session.PairableControlSession
import app.morsecode.core.transfer.session.PayloadTransferDecision
import app.morsecode.core.transfer.session.PayloadTransferGate
import app.morsecode.core.transfer.session.SecureControlRecord
import app.morsecode.transport.lan.PipeTransferSurrenderingSession
import app.morsecode.transport.lan.security.AuthenticatedControlAuthority
import app.morsecode.transport.lan.security.DeadlineScheduler
import app.morsecode.transport.lan.security.EstablishedEngineTlsSession
import app.morsecode.transport.lan.security.MonotonicPipeDeadline
import app.morsecode.transport.lan.security.PipeMultiplexedRecordChannel
import app.morsecode.transport.lan.security.SecurePipeControlChannel
import app.morsecode.transport.lan.security.SharedDeadlineScheduler
import java.io.File

/**
 * Claims authenticated pipe sessions and runs transfer sessions over them, through the one shared
 * [LanTransferSession] state machine. The pipe sibling of [LanTransferEngine]; see that class for
 * the threading model, which is identical.
 */
internal class PipeTransferEngine(
    private val store: TransferSnapshotStore,
    private val partialStore: AppPrivatePartialStore,
    private val receivedDir: File,
    private val clock: MonotonicClock,
    private val scheduler: DeadlineScheduler = SharedDeadlineScheduler,
    private val listener: (TransferSnapshot) -> Unit = {},
) {
    /**
     * Claims [authority] once and starts a transfer session over [session]'s pump.
     * Any refusal spends the authority and closes the transport: the caller must
     * treat a null result as "this authenticated session carries no payload",
     * never retry the same authority.
     */
    fun attach(
        authority: AuthenticatedControlAuthority,
        session: EstablishedEngineTlsSession,
        onControl: (SecureControlRecord) -> Unit,
    ): LanTransferSession? {
        var capability: LanPayloadKeySchedule? = null
        var mux: PipeMultiplexedRecordChannel? = null
        fun refused(): LanTransferSession? {
            runCatching { mux?.close() }
            runCatching { capability?.close() }
            runCatching { authority.close() }
            runCatching { session.pump.closeTransport() }
            return null
        }
        try {
            val claimed = authority.claim() ?: return refused()
            val keys = claimed.payload ?: return refused()
            capability = keys
            val now = clock.nowMillis()
            if (now < 0L || now >= claimed.expiresAtElapsedMillis) return refused()
            if (claimed.recordLayer.sessionId != keys.sessionId ||
                keys.expiryElapsedMillis != claimed.expiresAtElapsedMillis
            ) return refused()
            // The payload gate, consulted with the one token this attach can mint: from the
            // claimed channel's own materials. A session object alone never suffices.
            val authorityToken = EnginePayloadAuthority(
                attemptId = claimed.controlSession.attemptId,
                expiresAtElapsedMillis = claimed.expiresAtElapsedMillis,
                live = { !authority.isClosed() },
            )
            if (PayloadTransferGate.evaluate(claimed.controlSession, authorityToken, now) !is
                PayloadTransferDecision.Authorized
            ) return refused()
            val payloadLayer = keys.claimRecordLayer() ?: return refused()
            val channel = PipeMultiplexedRecordChannel(
                pump = session.pump, controlLayer = claimed.recordLayer, payloadLayer = payloadLayer,
                role = keys.localRole, clock = clock, expiresAtElapsedMillis = claimed.expiresAtElapsedMillis,
            )
            mux = channel
            val lease = LanTransferLease({ authority.isClosed() }, channel, clock, claimed.expiresAtElapsedMillis)
            val transferSession = LanTransferSession(
                authority = authority, capability = keys, mux = channel,
                lease = lease,
                deadline = MonotonicPipeDeadline(
                    label = "pipe-transfer-authenticated-lifetime", pump = session.pump,
                    budgetMillis = claimed.expiresAtElapsedMillis - now,
                    monotonicMillis = clock::nowMillis, scheduler = scheduler,
                ),
                closeWire = { session.pump.closeTransport() },
                clock = clock,
                store = store, partialStore = partialStore, receivedDir = receivedDir,
                logicalSessionId = keys.sessionId, expiresAtElapsedMillis = claimed.expiresAtElapsedMillis,
                onControl = onControl, listener = listener,
            )
            transferSession.startDeadline()
            if (!transferSession.isOpen()) {
                transferSession.close()
                return null
            }
            transferSession.startWorker()
            return transferSession
        } catch (_: Exception) {
            return refused()
        }
    }

    /**
     * Starts a transfer session over inputs surrendered by an installed
     * pipe control channel (the production pairing path, where the authority was
     * already claimed inside the provider). The surrender is single-use: any
     * refusal here destroys the inputs rather than returning them, because a
     * half-started multiplexer must never be handed back to control-only use.
     */
    fun attachSurrendered(
        inputs: SecurePipeControlChannel.SurrenderedPipeTransferInputs,
        onControl: (SecureControlRecord) -> Unit,
    ): LanTransferSession? {
        val keys = inputs.payloadKeys
        var mux: PipeMultiplexedRecordChannel? = null
        fun refused(): LanTransferSession? {
            runCatching { mux?.close() }
            runCatching { inputs.payloadLayer.close() }
            runCatching { keys.close() }
            runCatching { inputs.recordLayer.close() }
            runCatching { inputs.pump.closeTransport() }
            return null
        }
        try {
            val now = clock.nowMillis()
            if (now < 0L || now >= inputs.expiresAtElapsedMillis) return refused()
            if (inputs.recordLayer.sessionId != keys.sessionId ||
                keys.expiryElapsedMillis != inputs.expiresAtElapsedMillis
            ) return refused()
            // Same gate, same rule: the surrendered materials must present a live authority
            // bound to the exact session they were installed for.
            val authorityToken = EnginePayloadAuthority(
                attemptId = inputs.controlSession.attemptId,
                expiresAtElapsedMillis = inputs.expiresAtElapsedMillis,
                live = { inputs.payloadLayer.isOpen() && !keys.isClosed() },
            )
            if (PayloadTransferGate.evaluate(inputs.controlSession, authorityToken, now) !is
                PayloadTransferDecision.Authorized
            ) return refused()
            val channel = PipeMultiplexedRecordChannel(
                pump = inputs.pump, controlLayer = inputs.recordLayer, payloadLayer = inputs.payloadLayer,
                role = keys.localRole, clock = clock, expiresAtElapsedMillis = inputs.expiresAtElapsedMillis,
            )
            mux = channel
            val lease = LanTransferLease({ false }, channel, clock, inputs.expiresAtElapsedMillis)
            val transferSession = LanTransferSession(
                authority = null, capability = keys, mux = channel,
                lease = lease,
                deadline = MonotonicPipeDeadline(
                    label = "pipe-transfer-authenticated-lifetime", pump = inputs.pump,
                    budgetMillis = inputs.expiresAtElapsedMillis - now,
                    monotonicMillis = clock::nowMillis, scheduler = scheduler,
                ),
                closeWire = { inputs.pump.closeTransport() },
                clock = clock,
                store = store, partialStore = partialStore, receivedDir = receivedDir,
                logicalSessionId = keys.sessionId, expiresAtElapsedMillis = inputs.expiresAtElapsedMillis,
                onControl = onControl, listener = listener,
            )
            transferSession.startDeadline()
            if (!transferSession.isOpen()) {
                transferSession.close()
                return null
            }
            transferSession.startWorker()
            return transferSession
        } catch (_: Exception) {
            return refused()
        }
    }
}

/**
 * Opens the transfer session for one paired Nearby control session.
 *
 * Succeeds only when [session] is a Nearby control session whose pairing
 * completed and whose payload capability has not been surrendered yet: the
 * surrender moves the pump, the control record layer and the claimed
 * payload layer into the engine atomically, and afterwards this session's
 * control-only record API refuses every call. Returns null for any other
 * session — including a LAN session, whose surrender this type refuses by
 * construction — or an already-surrendered one. A null here never partially
 * consumes the session: refusal before surrender leaves the control channel
 * live; refusal after surrender destroys the inputs.
 *
 * The returned session is the shared [LanTransferSession] state machine: the
 * app-side coordinator holds one session type regardless of which transport
 * carried the pairing.
 */
public fun openPipeTransferSession(
    session: PairableControlSession,
    config: LanTransferSessionConfig,
): LanTransferSession? {
    val surrendering = session as? PipeTransferSurrenderingSession ?: return null
    val inputs = surrendering.surrenderPipeTransferInputs() ?: return null
    val engine = PipeTransferEngine(
        store = config.store,
        partialStore = config.partialStore,
        receivedDir = config.receivedDir,
        clock = config.clock,
        listener = config.listener,
    )
    return engine.attachSurrendered(inputs, config.onControl)
}
