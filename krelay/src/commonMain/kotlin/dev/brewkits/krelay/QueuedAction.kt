package dev.brewkits.krelay

/**
 * Wrapper for queued actions with timestamp tracking.
 *
 * This allows KRelay to:
 * - Track when actions were queued
 * - Expire old actions automatically
 * - Prioritize actions during replay (higher value = replayed first)
 * - Tag actions with a scope token for selective cancellation
 */
@PublishedApi
internal data class QueuedAction(
    val action: (Any) -> Unit,
    val timestampMs: Long = currentTimeMillis(),
    val priority: Int = 0,
    val scopeToken: String? = null
) {
    /** The storage entry of a persisted action, deleted when the action runs. */
    internal var stored: StoredAction? = null

    /**
     * Checks if this action has expired based on the given expiry duration.
     */
    fun isExpired(expiryMs: Long): Boolean {
        return (currentTimeMillis() - timestampMs) > expiryMs
    }
}

/**
 * One persisted action and its entry in [adapter]. The flags are guarded by the instance's storage lock.
 */
internal class StoredAction(
    val adapter: KRelayPersistenceAdapter,
    val featureKey: String,
    val command: PersistedCommand
) {
    var saved = false
    var delivered = false
}

/**
 * Platform-agnostic current time in milliseconds.
 */
@PublishedApi
internal expect fun currentTimeMillis(): Long
