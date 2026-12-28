/*
 * Milestone 10 — the pipe sibling of [MonotonicSocketDeadline].
 *
 * The discipline is identical: one total monotonic budget for one blocking transport operation,
 * expiry resolved by a single compare-and-set, the timer withdrawn on completion, and expiry
 * performing the abortive close of exactly the transport instance captured at construction. What
 * differs is the close that unblocks a parked thread. A socket deadline shuts the socket down;
 * a pipe deadline closes the pump's pipe, whose pollers wake immediately (the sequenced pipe
 * signals every waiter on close) and whose epoch of buffered ciphertext is simply discarded.
 * There is no linger to discard into and no shutdown to sequence: closing the pipe side of a
 * Nearby connection cannot block on the peer, so the abortive close is one idempotent call.
 *
 * [TransferSessionDeadline] is the small surface the transfer session arms around its
 * authenticated lifetime. The LAN session adapts [MonotonicSocketDeadline] to it; the pipe
 * session arms this class directly. The socket deadline itself is untouched — its abortive-close
 * semantics (linger discard, both-direction shutdown) are socket-specific and stay where every
 * LAN call site already pins them.
 *
 * STATUS
 *   Experimental, project-defined, not independently cryptographically reviewed. See
 *   doc/security/owner-risk-waiver-2026-10-19.md.
 */

package app.morsecode.transport.lan.security

import java.util.concurrent.atomic.AtomicReference

/**
 * The deadline surface a transfer session arms around its authenticated lifetime: one total
 * budget, one expiry callback, one completion. Implemented by the LAN socket-deadline adapter
 * and by [MonotonicPipeDeadline].
 */
internal interface TransferSessionDeadline {
    /** Starts the timer. [onExpiry] runs once, on the scheduler thread, after the abortive close. */
    fun arm(onExpiry: () -> Unit)

    /** Ends the guarded lifetime. Idempotent; a late expiry after completion does nothing. */
    fun complete()
}

/**
 * One total, monotonic deadline for one pipe-backed transport lifetime.
 *
 * The guarantees mirror the socket deadline's: the budget is a single total span against an
 * injected monotonic source; expiry closes exactly the [EngineBytePump] captured here (through
 * its pipe), never a later connection that happens to reuse the span; the expiry task is
 * withdrawn on completion; and expiry versus completion is resolved by one compare-and-set, so a
 * race yields at most one abortive close and at most one callback.
 */
internal class MonotonicPipeDeadline(
    private val label: String,
    private val pump: EngineBytePump,
    budgetMillis: Long,
    private val monotonicMillis: () -> Long,
    private val scheduler: DeadlineScheduler = SharedDeadlineScheduler,
) : TransferSessionDeadline {
    init {
        require(budgetMillis > 0L) { "deadline budget must be positive: $budgetMillis" }
        require(label.isNotBlank()) { "deadline label must identify the guarded operation" }
    }

    private val startedAtMillis: Long = monotonicMillis()
    private val expiresAtMillis: Long = saturatingAdd(startedAtMillis, budgetMillis)

    /** Sticky record of the budget that was armed; asserted by tests and by diagnostics. */
    internal val totalBudgetMillis: Long = budgetMillis

    private enum class Phase { PENDING, RESOLVED, EXPIRED }

    private val phase = AtomicReference(Phase.PENDING)
    private val lock = Any()

    @Volatile
    private var task: DeadlineTask? = null

    @Volatile
    private var closeCount: Int = 0

    /** True once the deadline fired. Never returns to false. */
    internal fun isExpired(): Boolean = phase.get() == Phase.EXPIRED

    /** Number of abortive closes performed by this deadline. Always 0 or 1. */
    internal fun closeCount(): Int = closeCount

    /** Milliseconds left in the total budget at the injected monotonic time, floored at zero. */
    internal fun remainingMillis(): Long {
        val left = expiresAtMillis - monotonicMillis()
        return if (left <= 0L) 0L else left
    }

    override fun arm(onExpiry: () -> Unit) {
        synchronized(lock) {
            if (phase.get() != Phase.PENDING) return
            if (task != null) return
            val delay = remainingMillis()
            val scheduled = scheduler.schedule(if (delay <= 0L) 0L else delay) { expireNow(onExpiry) }
            // Completion may have raced ahead while the task was being scheduled.
            if (phase.get() != Phase.PENDING) {
                scheduled.cancel()
                task = null
            } else {
                task = scheduled
            }
        }
    }

    override fun complete() {
        synchronized(lock) {
            task?.cancel()
            task = null
        }
        phase.compareAndSet(Phase.PENDING, Phase.RESOLVED)
    }

    private fun expireNow(onExpiry: () -> Unit) {
        if (!phase.compareAndSet(Phase.PENDING, Phase.EXPIRED)) return
        synchronized(lock) {
            task = null
        }
        // The abortive close: closing the pipe wakes every blocked poller on this pump, which is
        // the same release a socket shutdown gives a blocked read. Idempotent by construction.
        runCatching { pump.closeTransport() }
        closeCount = 1
        try {
            onExpiry()
        } catch (_: RuntimeException) {
            // A misbehaving callback must not prevent the transport from staying closed.
        }
    }

    private fun saturatingAdd(value: Long, duration: Long): Long =
        if (value > Long.MAX_VALUE - duration) Long.MAX_VALUE else value + duration

    override fun toString(): String =
        "MonotonicPipeDeadline(label=$label, budget=${totalBudgetMillis}ms, expired=${isExpired()})"
}
