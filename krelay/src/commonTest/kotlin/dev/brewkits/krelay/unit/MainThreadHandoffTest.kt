package dev.brewkits.krelay.unit

import dev.brewkits.krelay.ActionPriority
import dev.brewkits.krelay.KRelayInstanceImpl
import dev.brewkits.krelay.RelayFeature
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An action dispatched off the main thread is posted to it, and the screen registered at dispatch
 * may be gone by the time it runs. The main thread is driven by hand here to hold that gap open.
 */
class MainThreadHandoffTest {
    interface ToastFeature : RelayFeature {
        fun show(message: String)
    }

    private class Screen : ToastFeature {
        val shown = mutableListOf<String>()
        override fun show(message: String) {
            shown += message
        }
    }

    private val posted = ArrayDeque<() -> Unit>()
    private val relay = KRelayInstanceImpl("handoff").apply {
        onMainThread = { false }
        postToMain = { posted.addLast(it) }
    }

    private fun runMain() {
        while (posted.isNotEmpty()) posted.removeFirst()()
    }

    private fun show(message: String, token: String? = null) =
        relay.dispatch(ToastFeature::class, { it.show(message) }, token)

    private fun pending() = relay.getPendingCount(ToastFeature::class)

    @Test
    fun screenGoneBeforeDelivery_nextScreenGetsTheAction() {
        val old = Screen()
        val new = Screen()
        relay.register(ToastFeature::class, old)
        show("saved")
        relay.unregister(ToastFeature::class, old)
        runMain()

        assertTrue(old.shown.isEmpty(), "delivered to a screen that is gone")
        assertEquals(1, pending())

        relay.register(ToastFeature::class, new)
        runMain()
        assertEquals(listOf("saved"), new.shown)
        assertEquals(0, pending())
    }

    @Test
    fun screenReplacedBeforeDelivery_newScreenGetsTheAction() {
        val old = Screen()
        val new = Screen()
        relay.register(ToastFeature::class, old)
        show("saved")
        relay.register(ToastFeature::class, new)
        runMain()

        assertTrue(old.shown.isEmpty())
        assertEquals(listOf("saved"), new.shown)
    }

    @Test
    fun orderIsKeptAcrossAScreenChange() {
        val old = Screen()
        val new = Screen()
        relay.register(ToastFeature::class, old)
        show("1")
        show("2")
        relay.unregister(ToastFeature::class, old)
        show("3")
        relay.register(ToastFeature::class, new)
        show("4")
        runMain()

        assertEquals(listOf("1", "2", "3", "4"), new.shown)
    }

    @Test
    fun screenGoneDuringReplay_theRestWaits() {
        repeat(3) { show("$it") }
        val old = Screen()
        val new = Screen()
        relay.register(ToastFeature::class, old)
        posted.removeFirst()()
        relay.unregister(ToastFeature::class, old)
        runMain()
        relay.register(ToastFeature::class, new)
        runMain()

        assertEquals(listOf("0"), old.shown)
        assertEquals(listOf("1", "2"), new.shown)
    }

    @Test
    fun higherPriorityStaysFirst() {
        val old = Screen()
        val new = Screen()
        relay.register(ToastFeature::class, old)
        relay.dispatchWithPriority(ToastFeature::class, ActionPriority.NORMAL.value, { it.show("normal") }, null)
        relay.unregister(ToastFeature::class, old)
        relay.dispatchWithPriority(ToastFeature::class, ActionPriority.CRITICAL.value, { it.show("critical") }, null)
        relay.register(ToastFeature::class, new)
        runMain()

        assertEquals(listOf("critical", "normal"), new.shown)
    }

    @Test
    fun cancelledScopeIsNotQueuedAgain() {
        val old = Screen()
        relay.register(ToastFeature::class, old)
        show("cancelled", token = "vm")
        show("kept")
        relay.cancelScope("vm")
        relay.unregister(ToastFeature::class, old)

        assertEquals(1, pending())
    }

    @Test
    fun queueLimitHoldsWhenActionsComeBack() {
        val old = Screen()
        val new = Screen()
        relay.maxQueueSize = 2
        relay.register(ToastFeature::class, old)
        repeat(4) { show("$it") }
        relay.unregister(ToastFeature::class, old)
        assertEquals(2, pending())

        relay.register(ToastFeature::class, new)
        runMain()
        assertEquals(listOf("2", "3"), new.shown)
    }

    @Test
    fun burstLargerThanTheQueueIsDeliveredWhileRegistered() {
        val screen = Screen()
        relay.maxQueueSize = 2
        relay.register(ToastFeature::class, screen)
        repeat(50) { show("$it") }
        runMain()

        assertEquals(50, screen.shown.size)
    }

    @Test
    fun persistedActionIsSavedOnlyWhenItComesBack() {
        val storage = PersistedDispatchTest.RecordingPersistenceAdapter()
        relay.setPersistenceAdapter(storage)
        relay.registerActionFactory(ToastFeature::class, "toast", "show") { payload -> { it.show(payload) } }
        val old = Screen()
        relay.register(ToastFeature::class, old)
        relay.dispatchPersisted(ToastFeature::class, "toast", "show", "paid", 0)
        assertTrue(storage.loadAll("handoff").isEmpty())

        relay.unregister(ToastFeature::class, old)
        assertEquals("paid", storage.loadAll("handoff").getValue("toast").single().payload)
    }
}
