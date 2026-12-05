package com.landosol.toolbox.labyrinth.vision

/** Two independent reads per unchanged slot, then reuse. Invalidating a page does not release
 * the physical request: a slow engine must not accumulate abandoned crops across transitions. */
internal class RelicOcrScheduler(
    private val clock: () -> Long,
    private val spacingMillis: Long = 350,
    private val maximumAttempts: Int = 2,
    private val pendingTimeoutMillis: Long = DEFAULT_PENDING_TIMEOUT_MILLIS,
) {
    /**
     * @param confirmations how many completed reads of these exact pixels produced this text.
     *
     * Callers that must not act on a single look read this instead of counting reads themselves.
     * It belongs here because the count has to survive the caller leaving and re-entering the
     * page: a cached read is the result of the same physical work, and a per-visit counter cannot
     * tell that apart from a first look.
     */
    data class Read(val text: String?, val id: Long, val confirmations: Int = 1, val capturedAtMillis: Long = Long.MIN_VALUE)
    data class Ticket(
        val slot: String,
        val fingerprint: Long,
        val epoch: Long,
        val id: Long,
        val capturedAtMillis: Long = Long.MIN_VALUE,
    )
    private data class Slot(
        val fingerprint: Long,
        var attempts: Int = 0,
        var read: Read? = null,
        var touchedAt: Long = Long.MIN_VALUE,
        var recoveryActive: Boolean = false,
        var recoveryFailures: Int = 0,
    )
    private val slots = mutableMapOf<String, Slot>()
    private var epoch = 0L
    private var sequence = 0L
    private var pending: Ticket? = null
    private var pendingIssuedAt = Long.MIN_VALUE
    private var lastStart = Long.MIN_VALUE
    private var nextStart = Long.MIN_VALUE
    private var lastCompletionAt = Long.MIN_VALUE
    private var consecutiveEmptyCompletions = 0

    /**
     * When the engine last answered anything, for any slot.
     *
     * Callers that must distinguish "my read is queued behind other slots" from "the engine has
     * died" read this instead of timing their own slot: the queue is serial, so a slot can wait
     * several reads for its turn while the engine is perfectly healthy.
     */
    @Synchronized fun lastCompletionAt(): Long = lastCompletionAt

    @Synchronized fun clear() {
        slots.clear()
        epoch++
        consecutiveEmptyCompletions = 0
    }

    @Synchronized fun cached(slot: String, fingerprint: Long): Read? {
        val state = slots[slot]
        if (state?.fingerprint == fingerprint) {
            state.touchedAt = clock()
            return state.read
        }
        slots[slot] = Slot(fingerprint, touchedAt = clock())
        return null
    }

    @Synchronized fun isExhaustedWithoutRead(slot: String, fingerprint: Long): Boolean {
        val state = slots[slot]?.takeIf { it.fingerprint == fingerprint } ?: return false
        val inFlight = pending?.let { it.slot == slot && it.fingerprint == fingerprint && it.epoch == epoch } == true
        return !inFlight && state.read == null && state.attempts >= slotBudget(state)
    }

    @Synchronized fun request(slot: String, fingerprint: Long, capturedAtMillis: Long = Long.MIN_VALUE): Ticket? {
        cached(slot, fingerprint)
        val state = slots.getValue(slot)
        val now = clock()
        if (pending != null && pendingIssuedAt != Long.MIN_VALUE && now - pendingIssuedAt >= pendingTimeoutMillis) {
            pending = null
            pendingIssuedAt = Long.MIN_VALUE
        }
        if (pending != null || isConfirmed(state) || state.attempts >= slotBudget(state)) return null
        // Enforce repeat spacing only when re-reading the same slot; distinct unread slots
        // (e.g. 6 shop items or 3 relic cards) dispatch back-to-back across frames without 350 ms
        // dead air, while still preventing multiple synchronous dispatches within the same timestamp.
        if (state.attempts > 0 && now < nextStart) return null
        if (state.attempts == 0 && lastStart != Long.MIN_VALUE && now <= lastStart) return null
        // A slot that has never been read goes first, so one crop cannot verify itself twice while
        // another waits for its only look. That priority lasts only while the other slot is still
        // being asked for. A caller that stops asking used to hold it forever: the EX challenge
        // page creates a single-target name slot on its first frames, and once the structural
        // detector recognises a multi-monster encounter that branch never runs again. The
        // monster-detail slot then read the name once, could never obtain the second independent
        // read it needs to be trusted, and the run reported a known encounter as having no
        // strategy on file (2026-09-19: 流夏的暗影 read correctly, reported as unmatched).
        if (
            state.attempts > 0 &&
            slots.any { (name, other) ->
                name != slot && other.attempts == 0 && now - other.touchedAt <= ABANDONED_SLOT_MILLIS
            }
        ) return null
        state.attempts++
        lastStart = now
        nextStart = now + retrySpacingMillis(state)
        return Ticket(slot, fingerprint, epoch, ++sequence, capturedAtMillis).also {
            pending = it
            pendingIssuedAt = now
        }
    }

    /** True when this completion supplies fresh text or finishes the slot's retry budget. */
    @Synchronized fun complete(ticket: Ticket, text: String?): Boolean {
        // Recorded before any early return: the callback firing at all proves the engine is alive,
        // even when this particular result is stale and gets dropped below.
        lastCompletionAt = clock()
        if (pending != ticket) return false
        pending = null
        pendingIssuedAt = Long.MIN_VALUE
        if (ticket.epoch != epoch) return false
        val state = slots[ticket.slot]?.takeIf { it.fingerprint == ticket.fingerprint } ?: return false
        // A -> B -> A creates a fresh slot for A while its original physical request is pending.
        if (state.attempts == 0) return false
        // Transient OCR errors / dropped requests must never poison the cache with Read(null).
        // Keep empty/null attempts within maximumAttempts so multi-variant crop callers advance promptly
        // instead of stalling on one unreadable crop; progressive spacing still widens across retries.
        val trimmed = text?.trim()
        if (trimmed == null) {
            state.recoveryFailures++
            consecutiveEmptyCompletions++
            return state.attempts >= slotBudget(state)
        }
        val previous = state.read
        if (trimmed.isEmpty()) {
            state.recoveryFailures++
            consecutiveEmptyCompletions++
            state.read = if (previous != null && previous.text == trimmed) {
                Read(trimmed, ticket.id, previous.confirmations + 1, ticket.capturedAtMillis)
            } else {
                Read(trimmed, ticket.id, capturedAtMillis = ticket.capturedAtMillis)
            }
            return state.attempts >= slotBudget(state)
        }
        // Clean non-blank read: step back consecutive empty completions and spacing to base when agreed/fresh.
        consecutiveEmptyCompletions = 0
        if (previous != null && previous.text == trimmed) {
            state.recoveryFailures = 0
            if (lastStart != Long.MIN_VALUE) nextStart = minOf(nextStart, lastStart + spacingMillis)
            state.read = Read(trimmed, ticket.id, previous.confirmations + 1, ticket.capturedAtMillis)
            return true
        }
        val disagreed = previous != null && !previous.text.isNullOrEmpty()
        state.read = Read(trimmed, ticket.id, capturedAtMillis = ticket.capturedAtMillis)
        if (disagreed) {
            state.recoveryActive = true
            state.recoveryFailures++
        } else {
            if (state.attempts >= maximumAttempts) state.recoveryActive = true
            state.recoveryFailures = 0
            if (lastStart != Long.MIN_VALUE) nextStart = minOf(nextStart, lastStart + spacingMillis)
        }
        return true
    }

    private fun slotBudget(state: Slot): Int =
        if (state.recoveryActive) maxOf(maximumAttempts, RECOVERY_MAX_ATTEMPTS) else maximumAttempts

    private fun isConfirmed(state: Slot): Boolean =
        state.read?.let { !it.text.isNullOrEmpty() && it.confirmations >= maximumAttempts } == true

    private fun retrySpacingMillis(state: Slot): Long {
        val tier = maxOf(state.recoveryFailures, consecutiveEmptyCompletions)
            .coerceIn(0, ESCALATED_SPACINGS.lastIndex)
        return if (tier == 0) spacingMillis else maxOf(spacingMillis, ESCALATED_SPACINGS[tier])
    }

    private companion object {
        /**
         * How long an unread slot keeps its priority after the last time it was asked for.
         *
         * Long enough that a slot requested once per frame always keeps it, short enough that a
         * slot whose page has moved on stops blocking every other slot.
         */
        const val ABANDONED_SLOT_MILLIS = 1_500L
        const val DEFAULT_PENDING_TIMEOUT_MILLIS = 60_000L
        const val RECOVERY_MAX_ATTEMPTS = 5
        val ESCALATED_SPACINGS = longArrayOf(350L, 700L, 1_200L, 1_800L)
    }
}
