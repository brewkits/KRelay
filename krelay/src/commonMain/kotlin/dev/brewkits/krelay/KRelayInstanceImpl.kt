package dev.brewkits.krelay

import kotlin.reflect.KClass

/**
 * Internal implementation of [KRelayInstance].
 *
 * This class contains the core logic for registration management, action queueing,
 * and persistence orchestration. It is designed to be thread-safe across all 
 * supported KMP platforms using platform-specific [Lock] implementations.
 *
 * @property scopeName Unique name for this instance, used for logging and persistence.
 * @property maxQueueSize Limit on the number of actions per feature type.
 * @property actionExpiryMs Duration after which queued actions are discarded.
 * @property debugMode Enables detailed internal logging.
 */
@PublishedApi
internal class KRelayInstanceImpl(
    override val scopeName: String,
    override var maxQueueSize: Int = 100,
    override var actionExpiryMs: Long = 300_000,
    override var debugMode: Boolean = false
) : KRelayInstance {

    /**
     * Platform-agnostic reentrant lock.
     */
    @PublishedApi
    internal val lock = Lock()

    /**
     * Thread-safe registry holding [WeakRef]s to platform implementations.
     */
    @PublishedApi
    internal val registry = mutableMapOf<KClass<*>, WeakRef<Any>>()

    /**
     * The "Sticky Queue" holding actions awaiting registration.
     */
    @PublishedApi
    internal val pendingQueue = mutableMapOf<KClass<*>, MutableList<QueuedAction>>()

    /**
     * An action accepted while an implementation was registered, on its way to the main thread.
     *
     * @property errorPrefix starts the log line if the action throws.
     * @property cancelled its scope was cancelled: still delivered, but never put back in the queue.
     */
    private class InFlight(
        val action: QueuedAction,
        val errorPrefix: String,
        var cancelled: Boolean = false
    )

    /**
     * Actions posted to the main thread and not run yet, oldest first. The implementation is looked
     * up when the main thread gets there, not when the action is dispatched: the screen registered
     * at dispatch may be gone by then. [unregister] moves these back to [pendingQueue].
     */
    private val inFlight = mutableMapOf<KClass<*>, ArrayDeque<InFlight>>()

    /** The platform's main thread. Replaced in tests, where [runOnMain] runs synchronously. */
    internal var onMainThread: () -> Boolean = ::isMainThread
    internal var postToMain: (() -> Unit) -> Unit = ::runOnMain

    /**
     * Per-feature lower bound of the oldest timestamp in [pendingQueue]. Lets [enqueueActionUnderLock]
     * skip the expiry sweep (an O(n) scan) unless something in the queue can actually have expired.
     * Removals only raise the true minimum, so a stale value is still a valid lower bound;
     * a missing value with a non-empty queue means "unknown" and forces a sweep.
     */
    private val oldestEnqueuedMs = mutableMapOf<KClass<*>, Long>()

    /**
     * The current persistence engine. Defaults to an in-memory mock.
     */
    @PublishedApi
    internal var _persistenceAdapter: KRelayPersistenceAdapter = InMemoryPersistenceAdapter()

    /**
     * Serialises access to storage: the built-in adapters read, change and write back a whole list.
     * Taken before [lock], never while holding it, and never held while an action runs.
     */
    private val storageLock = Lock()

    /** Entries this instance wrote and has not deleted. Guarded by [storageLock]. */
    private val storedHere = mutableListOf<StoredAction>()

    /** Writes the action to storage, unless it is there already or has run in the meantime. */
    private fun save(entry: StoredAction) = storageLock.withLock {
        if (!entry.saved && !entry.delivered) {
            entry.adapter.save(scopeName, entry.featureKey, entry.command)
            entry.saved = true
            storedHere.add(entry)
            // An adapter may call back into this instance and deliver the action from inside save().
            if (entry.delivered) delete(entry)
        }
    }

    /** Called before the action runs: if it crashes the app, it does not come back at every launch. */
    private fun markDelivered(entry: StoredAction) = storageLock.withLock {
        entry.delivered = true
        if (entry.saved) delete(entry)
    }

    private fun delete(entry: StoredAction) {
        try {
            entry.adapter.remove(scopeName, entry.featureKey, entry.command)
            entry.saved = false
            storedHere.remove(entry)
        } catch (e: Exception) {
            logError("Could not delete ${entry.featureKey}::${entry.command.actionKey} from storage: ${e.message}")
        }
    }

    /**
     * Map of feature-action keys to their reconstruction factories.
     */
    @PublishedApi
    internal val actionFactories = mutableMapOf<String, ActionFactory<*>>()

    /**
     * Length-prefixed so that no two (featureKey, actionKey) pairs can collide, e.g.
     * ("a", "b::c") vs ("a::b", "c") would both flatten to "a::b::c" with a plain separator.
     */
    private fun factoryKeyOf(featureKey: String, actionKey: String): String =
        "${featureKey.length}:$featureKey$actionKey"

    /**
     * Reverse mapping from stable string keys to [KClass] objects.
     */
    @PublishedApi
    internal val featureKeyToKClass = mutableMapOf<String, KClass<*>>()

    /**
     * Registers an implementation and triggers immediate replay of queued actions.
     */
    @Suppress("UNCHECKED_CAST")
    override fun <T : RelayFeature> register(kClass: KClass<T>, impl: T) {
        val deliverHere = onMainThread()
        val actionsToReplay = lock.withLock {
            if (debugMode) {
                val existing = registry[kClass]?.get()
                if (existing != null && existing !== impl) {
                    // Only warn when the *type* of the new impl differs from the existing one.
                    // Same-class replacement (e.g. Activity recreated by Compose lifecycle) is
                    // expected and not a developer mistake — suppress to avoid log noise.
                    if (existing::class != impl::class) {
                        logWarn("Overwriting ${kClass.simpleName}: replacing ${existing::class.simpleName} with ${impl::class.simpleName}. " +
                            "If unintentional, check that only one component registers this feature at a time.")
                    }
                }
                log("[REG] Registering ${kClass.simpleName}")
            }

            registry[kClass] = WeakRef(impl as Any)

            val queue = pendingQueue[kClass]
            if (!queue.isNullOrEmpty()) {
                val validActions = queue.filter { !it.isExpired(actionExpiryMs) }
                val expiredCount = queue.size - validActions.size

                if (expiredCount > 0) {
                    if (debugMode) log("[EXPIRY] Removed $expiredCount expired action(s) for ${kClass.simpleName}")
                    KRelayMetrics.recordExpiry(kClass, expiredCount, scopeName)
                }

                queue.clear()

                if (validActions.isNotEmpty()) {
                    if (debugMode) {
                        log("[REPLAY] Replaying ${validActions.size} pending action(s) for ${kClass.simpleName}")
                    }
                    KRelayMetrics.recordReplay(kClass, validActions.size, scopeName)
                }

                if (!deliverHere) {
                    val posted = inFlight.getOrPut(kClass) { ArrayDeque() }
                    validActions.forEach { posted.add(InFlight(it, replayError(kClass))) }
                }
                validActions
            } else {
                emptyList()
            }
        }

        if (deliverHere) {
            actionsToReplay.forEach { run(it, impl, replayError(kClass)) }
        } else {
            repeat(actionsToReplay.size) { postToMain { deliverNext(kClass) } }
        }
    }

    /** Runs the oldest in-flight action of [kClass] on whatever is registered now. Main thread only. */
    private fun deliverNext(kClass: KClass<*>) {
        var returned = emptyList<StoredAction>()
        var next: Pair<InFlight, Any>? = null
        lock.withLock {
            val impl = registry[kClass]?.get()
            if (impl == null) {
                returned = returnToQueueUnderLock(kClass)
            } else {
                next = inFlight[kClass]?.removeFirstOrNull()?.let { it to impl }
            }
        }
        returned.forEach(::save)
        next?.let { (entry, impl) -> run(entry.action, impl, entry.errorPrefix) }
    }

    private fun run(action: QueuedAction, impl: Any, errorPrefix: String) {
        action.stored?.let(::markDelivered)
        try {
            action.action(impl)
        } catch (e: Exception) {
            logError("$errorPrefix${e.message}")
        }
    }

    private fun dispatchError(kClass: KClass<*>) = "Error executing action for ${kClass.simpleName}: "

    private fun replayError(kClass: KClass<*>) = "Error replaying action for ${kClass.simpleName}: "

    private fun persistedError(displayKey: String) = "Error in persisted dispatch for $displayKey — "

    /**
     * Puts the in-flight actions of [kClass] back in the queue, ahead of later ones of the same
     * priority. Returns the persisted ones, to [save] after releasing the lock.
     */
    private fun returnToQueueUnderLock(kClass: KClass<*>): List<StoredAction> {
        val waiting = inFlight.remove(kClass)?.filterNot { it.cancelled }.orEmpty()
        if (waiting.isEmpty()) return emptyList()
        val queue = pendingQueue.getOrPut(kClass) { mutableListOf() }
        // On overflow the oldest go, as in enqueueActionUnderLock.
        val kept = waiting.takeLast((maxQueueSize - queue.size).coerceAtLeast(0))
        if (debugMode) {
            log("[QUEUE] ${kClass.simpleName} unregistered before delivery. Queued ${kept.size} action(s) again")
            if (kept.size < waiting.size) logWarn("Queue full for ${kClass.simpleName}. Evicted oldest action.")
        }
        kept.asReversed().forEach { entry ->
            val index = queue.indexOfFirst { it.priority <= entry.action.priority }
            queue.add(if (index < 0) queue.size else index, entry.action)
            noteEnqueued(kClass, entry.action.timestampMs)
        }
        return kept.mapNotNull { it.action.stored }
    }

    /**
     * Core dispatch logic: executes immediately or queues.
     */
    @Suppress("UNCHECKED_CAST")
    override fun <T : RelayFeature> dispatch(
        kClass: KClass<T>,
        block: (T) -> Unit,
        scopeToken: String?
    ) {
        val action = QueuedAction(action = { instance -> block(instance as T) }, scopeToken = scopeToken)
        val deliverHere = onMainThread()
        val impl: T? = lock.withLock {
            val found = registry[kClass]?.get() as? T
            if (found == null) {
                if (debugMode) log("[QUEUE] Implementation missing for ${kClass.simpleName}. Queuing action...")
                enqueueActionUnderLock(kClass, action)
            } else {
                if (debugMode) log("[DISPATCH] Dispatching to ${kClass.simpleName}")
                if (!deliverHere) inFlight.getOrPut(kClass) { ArrayDeque() }.add(InFlight(action, dispatchError(kClass)))
            }
            found
        }

        if (impl != null) {
            KRelayMetrics.recordDispatch(kClass, scopeName)
            if (deliverHere) run(action, impl, dispatchError(kClass)) else postToMain { deliverNext(kClass) }
        } else {
            KRelayMetrics.recordQueue(kClass, scopeName)
        }
    }

    /**
     * Dispatches an action with a specific priority level.
     */
    @Suppress("UNCHECKED_CAST")
    override fun <T : RelayFeature> dispatchWithPriority(
        kClass: KClass<T>,
        priorityValue: Int,
        block: (T) -> Unit,
        scopeToken: String?
    ) {
        val action = QueuedAction(action = { instance -> block(instance as T) }, priority = priorityValue, scopeToken = scopeToken)
        val deliverHere = onMainThread()
        val impl: T? = lock.withLock {
            val found = registry[kClass]?.get() as? T
            if (found == null) {
                if (debugMode) log("[QUEUE] Implementation missing for ${kClass.simpleName}. Queuing with priority $priorityValue...")
                enqueueActionUnderLock(kClass, action, evictByPriority = true)
            } else {
                if (debugMode) log("[DISPATCH] Dispatching to ${kClass.simpleName} with priority $priorityValue")
                if (!deliverHere) inFlight.getOrPut(kClass) { ArrayDeque() }.add(InFlight(action, dispatchError(kClass)))
            }
            found
        }

        if (impl != null) {
            KRelayMetrics.recordDispatch(kClass, scopeName)
            if (deliverHere) run(action, impl, dispatchError(kClass)) else postToMain { deliverNext(kClass) }
        } else {
            KRelayMetrics.recordQueue(kClass, scopeName)
        }
    }

    /**
     * Adds an action to the queue while enforcing limits and performing eviction.
     */
    @PublishedApi
    internal fun enqueueActionUnderLock(
        kClass: KClass<*>,
        action: QueuedAction,
        evictByPriority: Boolean = false
    ) {
        val queue = pendingQueue.getOrPut(kClass) { mutableListOf() }
        val now = currentTimeMillis()
        val oldest = oldestEnqueuedMs[kClass]
        if (queue.isNotEmpty() && (oldest == null || now - oldest > actionExpiryMs)) {
            queue.removeAll { now - it.timestampMs > actionExpiryMs }
            val remainingOldest = queue.minOfOrNull { it.timestampMs }
            if (remainingOldest != null) oldestEnqueuedMs[kClass] = remainingOldest else oldestEnqueuedMs.remove(kClass)
        }

        if (queue.size >= maxQueueSize) {
            if (evictByPriority && queue.isNotEmpty()) {
                // Queue is sorted descending by priority, so the last element is the lowest priority — O(1)
                queue.removeAt(queue.lastIndex)
            } else if (queue.isNotEmpty()) {
                queue.removeAt(0)
            }
            
            if (debugMode) {
                logWarn("Queue full for ${kClass.simpleName}. Evicted ${if (evictByPriority) "lowest-priority" else "oldest"} action.")
            }
        }

        if (evictByPriority) {
            // Binary insertion to maintain descending priority order — O(log n) vs O(n log n) for full sort
            val insertIndex = queue.binarySearch { action.priority.compareTo(it.priority) }
                .let { if (it < 0) -(it + 1) else it }
            queue.add(insertIndex, action)
        } else {
            queue.add(action)
        }
        noteEnqueued(kClass, action.timestampMs)
    }

    private fun noteEnqueued(kClass: KClass<*>, timestampMs: Long) {
        val current = oldestEnqueuedMs[kClass]
        if (current == null || timestampMs < current) oldestEnqueuedMs[kClass] = timestampMs
    }

    /**
     * Unregisters an implementation with identity check. Actions still on their way to the main
     * thread go back to the queue, for the next implementation.
     */
    override fun <T : RelayFeature> unregister(kClass: KClass<T>, impl: T?) {
        val returned = lock.withLock {
            if (impl == null || registry[kClass]?.get() === impl) {
                if (debugMode) {
                    log("[UNREG] Unregistering ${kClass.simpleName}")
                }
                registry[kClass]?.clear()
                registry.remove(kClass)
                returnToQueueUnderLock(kClass)
            } else {
                emptyList()
            }
        }
        // I/O outside lock
        returned.forEach(::save)
    }

    /**
     * Checks if a feature is currently registered and alive.
     */
    override fun <T : RelayFeature> isRegistered(kClass: KClass<T>): Boolean {
        return lock.withLock {
            val weakRef = registry[kClass]
            weakRef?.get() != null
        }
    }

    /**
     * Returns the current size of the pending queue for a feature.
     */
    override fun <T : RelayFeature> getPendingCount(kClass: KClass<T>): Int {
        return lock.withLock {
            val queue = pendingQueue[kClass]
            if (queue != null) {
                queue.removeAll { it.isExpired(actionExpiryMs) }
                queue.size
            } else {
                0
            }
        }
    }

    /**
     * Clears the pending queue for a feature.
     */
    override fun <T : RelayFeature> clearQueue(kClass: KClass<T>) {
        lock.withLock {
            val count = pendingQueue[kClass]?.size ?: 0
            pendingQueue.remove(kClass)
            if (debugMode) {
                log("[CLEAR] Cleared queue for ${kClass.simpleName} ($count actions removed)")
            }
            KRelayMetrics.recordClear(kClass, count, scopeName)
        }
    }

    override fun getRegisteredFeaturesCount(): Int {
        return lock.withLock {
            registry.count { it.value.get() != null }
        }
    }

    override fun getTotalPendingCount(): Int {
        return lock.withLock {
            var total = 0
            pendingQueue.forEach { (_, queue) ->
                queue.removeAll { it.isExpired(actionExpiryMs) }
                total += queue.size
            }
            total
        }
    }

    override fun getDebugInfo(): DebugInfo {
        return lock.withLock {
            val registeredFeatures = mutableListOf<String>()
            val featureQueues = mutableMapOf<String, Int>()
            var totalPending = 0
            var expiredCount = 0

            registry.forEach { (kClass, weakRef) ->
                if (weakRef.get() != null) {
                    registeredFeatures.add(kClass.simpleName ?: "Unknown")
                }
            }

            pendingQueue.forEach { (kClass, queue) ->
                val beforeSize = queue.size
                queue.removeAll { it.isExpired(actionExpiryMs) }
                val afterSize = queue.size

                expiredCount += (beforeSize - afterSize)

                if (afterSize > 0) {
                    featureQueues[kClass.simpleName ?: "Unknown"] = afterSize
                    totalPending += afterSize
                }
            }

            DebugInfo(
                registeredFeaturesCount = registeredFeatures.size,
                registeredFeatures = registeredFeatures,
                featureQueues = featureQueues,
                totalPendingActions = totalPending,
                expiredActionsRemoved = expiredCount,
                maxQueueSize = maxQueueSize,
                actionExpiryMs = actionExpiryMs,
                debugMode = debugMode
            )
        }
    }

    override fun dump() {
        val info = getDebugInfo()

        println("=== KRelay Instance Debug Dump [$scopeName] ===")
        println("Registered Features: ${info.registeredFeaturesCount}")
        if (info.registeredFeatures.isNotEmpty()) {
            info.registeredFeatures.forEach { featureName ->
                println("  - $featureName (alive)")
            }
        } else {
            println("  (none)")
        }

        println()
        println("Pending Actions by Feature:")
        if (info.featureQueues.isNotEmpty()) {
            info.featureQueues.forEach { (featureName, count) ->
                println("  - $featureName: $count events")
            }
        } else {
            println("  (none)")
        }

        println()
        println("Total Pending: ${info.totalPendingActions} events")
        if (info.expiredActionsRemoved > 0) {
            println("Expired & Removed: ${info.expiredActionsRemoved} events")
        }

        println()
        println("Configuration:")
        println("  - Max Queue Size: ${info.maxQueueSize}")
        println("  - Action Expiry: ${info.actionExpiryMs}ms (${info.actionExpiryMs / 60000.0} min)")
        println("  - Debug Mode: ${info.debugMode}")
        println("================================================")
    }

    override fun cancelScope(token: String) {
        lock.withLock {
            var cancelled = 0
            pendingQueue.values.forEach { queue ->
                val before = queue.size
                queue.removeAll { it.scopeToken == token }
                cancelled += before - queue.size
            }
            inFlight.values.forEach { posted ->
                posted.forEach { if (it.action.scopeToken == token) it.cancelled = true }
            }
            if (debugMode) {
                log("[CANCEL] Cancelled $cancelled queued action(s) for scope token '$token'")
            }
        }
    }

    override fun resetConfiguration() {
        lock.withLock {
            maxQueueSize = 100
            actionExpiryMs = 300_000
            debugMode = false
        }
    }

    override fun reset() {
        // Capture adapter reference inside lock to avoid TOCTOU race with setPersistenceAdapter()
        val adapter = lock.withLock {
            if (debugMode) {
                log("[RESET] Resetting KRelay instance [$scopeName] - clearing all registrations and queues")
            }
            registry.clear()
            pendingQueue.clear()
            inFlight.clear()
            oldestEnqueuedMs.clear()
            actionFactories.clear()
            featureKeyToKClass.clear()
            _persistenceAdapter
        }
        // I/O outside lock — uses the adapter reference captured atomically above
        storageLock.withLock {
            storedHere.clear()
            adapter.clearScope(scopeName)
        }
        KRelay.removeInstance(scopeName)
    }

    override fun setPersistenceAdapter(adapter: KRelayPersistenceAdapter) {
        lock.withLock {
            this._persistenceAdapter = adapter
        }
    }

    override fun <T : RelayFeature> registerActionFactory(
        kClass: KClass<T>,
        featureKey: String,
        actionKey: String,
        factory: ActionFactory<T>
    ) {
        lock.withLock {
            featureKeyToKClass[featureKey] = kClass
            @Suppress("UNCHECKED_CAST")
            actionFactories[factoryKeyOf(featureKey, actionKey)] = factory as ActionFactory<*>
            if (debugMode) {
                log("[FACTORY] Registered factory for $featureKey::$actionKey")
            }
        }
    }

    /**
     * Atomic check-and-enqueue for persisted dispatch.
     *
     * Factory lookup, impl check, and enqueue all happen inside a single lock to avoid
     * the same TOCTOU race as [dispatch]: `register()` completing between check and enqueue
     * would otherwise leave the action stranded in the queue indefinitely.
     *
     * Persistence I/O (`save`) is intentionally performed *outside* the lock so that
     * disk latency does not block other threads that need the lock.
     */
    @Suppress("UNCHECKED_CAST")
    override fun <T : RelayFeature> dispatchPersisted(
        kClass: KClass<T>,
        featureKey: String,
        actionKey: String,
        payload: String,
        priorityValue: Int
    ) {
        val factoryKey = factoryKeyOf(featureKey, actionKey)
        val displayKey = "$featureKey::$actionKey"

        // Resolve factory and reconstruct block before acquiring the main lock.
        // factory() only produces a lambda — no I/O, safe to call outside lock.
        val factory = lock.withLock { actionFactories[factoryKey] } as? ActionFactory<T>
            ?: error(
                "No factory registered for '$displayKey'. " +
                "Call instance.registerActionFactory<$featureKey>(\"$actionKey\") { payload -> { feature -> ... } } first."
            )
        val block = factory(payload)

        // Atomic check-and-enqueue: impl lookup + optional queue insertion in one lock
        var needsPersist = false
        val command = PersistedCommand(actionKey, payload, currentTimeMillis(), priorityValue)

        val action = QueuedAction(
            action = { instance -> block(instance as T) },
            timestampMs = command.timestampMs,
            priority = command.priority
        )
        val stored = StoredAction(lock.withLock { _persistenceAdapter }, featureKey, command)
        action.stored = stored
        val deliverHere = onMainThread()
        val impl: T? = lock.withLock {
            val found = registry[kClass]?.get() as? T
            if (found == null) {
                if (debugMode) log("[QUEUE] Queuing persisted action $featureKey::$actionKey (payload: $payload)")
                enqueueActionUnderLock(kClass, action, evictByPriority = true)
                needsPersist = true
            } else {
                if (debugMode) log("[DISPATCH] Persisted dispatch (immediate) $featureKey::$actionKey")
                if (!deliverHere) {
                    inFlight.getOrPut(kClass) { ArrayDeque() }.add(InFlight(action, persistedError(displayKey)))
                }
            }
            found
        }

        if (impl != null) {
            KRelayMetrics.recordDispatch(kClass, scopeName)
            if (deliverHere) run(action, impl, persistedError(displayKey)) else postToMain { deliverNext(kClass) }
        } else {
            // I/O outside lock — disk latency does not affect the locked dispatch path
            if (needsPersist) {
                save(stored)
                if (debugMode) log("[PERSIST] Persisted $featureKey::$actionKey to storage")
            }
            KRelayMetrics.recordQueue(kClass, scopeName)
        }
    }

    /**
     * Restores persisted actions from storage into the in-memory queue.
     *
     * Design goals:
     * 1. **No I/O inside lock**: `loadAll` and `remove` calls are never made while holding
     *    the instance lock, so disk latency cannot block the main thread's dispatch path.
     * 2. **Single lock acquisition**: all in-memory mutations (factory lookups + enqueue)
     *    happen inside one `lock.withLock` block, eliminating repeated lock/unlock overhead
     *    and reducing TOCTOU windows to zero.
     * 3. **Remove-after-enqueue**: persistence entries are deleted only after they are
     *    successfully enqueued; if the process dies between enqueue and remove the command
     *    will be restored again on the next start (safe duplicate replay rather than loss).
     *
     * 4. **No second copy**: entries this instance wrote itself are skipped. They are already in the
     *    queue and are deleted when they run.
     *
     * **Important**: call this method from a background thread (e.g. a coroutine on
     * `Dispatchers.IO`) — `loadAll` performs disk I/O and can block for several
     * milliseconds on a cold start.
     */
    override fun restorePersistedActions() = storageLock.withLock { restoreUnderStorageLock() }

    private fun restoreUnderStorageLock() {
        // Capture adapter reference inside lock to avoid TOCTOU race with setPersistenceAdapter()
        val adapter = lock.withLock { _persistenceAdapter }

        // Step 1: I/O outside lock — load everything from disk first
        val own = storedHere.filter { it.adapter === adapter }.map { it.featureKey to it.command }.toSet()
        val persistedMap = adapter.loadAll(scopeName)
            .mapValues { (featureKey, commands) -> commands.filterNot { (featureKey to it) in own } }
            .filterValues { it.isNotEmpty() }
        if (persistedMap.isEmpty()) {
            if (debugMode) log("[RESTORE] No persisted actions to restore for scope '$scopeName'")
            return
        }

        val totalCount = persistedMap.values.sumOf { it.size }
        if (debugMode) log("[RESTORE] Restoring $totalCount persisted action(s) for scope '$scopeName'")

        // Step 2: Collect the I/O outcome lists so we can remove from disk after unlocking
        data class EnqueuedEntry(val featureKey: String, val command: PersistedCommand)

        val toRemove = mutableListOf<EnqueuedEntry>()
        var restoredCount = 0
        var skippedExpired = 0
        var skippedNoFactory = 0

        // Step 3: Single lock acquisition — all in-memory work happens here
        lock.withLock {
            persistedMap.forEach featureLoop@{ (featureKey, commands) ->
                val kClass = featureKeyToKClass[featureKey]
                if (kClass == null) {
                    if (debugMode) logWarn("No KClass for '$featureKey'. Register factory before restorePersistedActions().")
                    skippedNoFactory += commands.size
                    commands.forEach { toRemove.add(EnqueuedEntry(featureKey, it)) }
                    return@featureLoop
                }

                commands.forEach commandLoop@{ command ->
                    if (command.isExpired(actionExpiryMs)) {
                        skippedExpired++
                        toRemove.add(EnqueuedEntry(featureKey, command))
                        return@commandLoop
                    }

                    val factoryKey = factoryKeyOf(featureKey, command.actionKey)
                    @Suppress("UNCHECKED_CAST")
                    val factory = actionFactories[factoryKey] as? ActionFactory<Any>
                    if (factory == null) {
                        if (debugMode) logWarn("No factory for '$featureKey::${command.actionKey}'. Skipping restored action.")
                        skippedNoFactory++
                        toRemove.add(EnqueuedEntry(featureKey, command))
                        return@commandLoop
                    }

                    // Reconstruct action and enqueue — all in-memory, no I/O
                    val block = factory(command.payload)
                    val queue = pendingQueue.getOrPut(kClass) { mutableListOf() }
                    val queuedAction = QueuedAction({ instance -> block(instance) }, command.timestampMs, command.priority)
                    // Binary insertion to maintain descending priority order
                    val insertIndex = queue.binarySearch { queuedAction.priority.compareTo(it.priority) }
                        .let { if (it < 0) -(it + 1) else it }
                    queue.add(insertIndex, queuedAction)
                    noteEnqueued(kClass, queuedAction.timestampMs)

                    toRemove.add(EnqueuedEntry(featureKey, command))
                    restoredCount++
                }
            }
        }

        // Step 4: I/O outside lock — delete entries from disk now that they are safely in memory
        toRemove.forEach { (featureKey, command) ->
            adapter.remove(scopeName, featureKey, command)
        }

        if (debugMode) {
            log("[RESTORE] Restored $restoredCount action(s). Skipped: $skippedExpired expired, $skippedNoFactory no-factory.")
        }
    }

    /**
     * Internal logging function for debug messages.
     * Call sites MUST guard with `if (debugMode)` before calling.
     */
    @PublishedApi
    internal fun log(message: String) {
        KRelayLog.emit(KRelayLogLevel.DEBUG, scopeName, message)
    }

    /**
     * Internal logging function for warnings. Call sites decide whether to guard with
     * `if (debugMode)`; the record is delivered to [KRelayLog.sink] at WARN level.
     */
    @PublishedApi
    internal fun logWarn(message: String) {
        KRelayLog.emit(KRelayLogLevel.WARN, scopeName, message)
    }

    /**
     * Internal logging function for error messages.
     * Always prints regardless of [debugMode] — errors must never be silently swallowed.
     */
    @PublishedApi
    internal fun logError(message: String) {
        KRelayLog.emit(KRelayLogLevel.ERROR, scopeName, message)
    }
}
