package dev.brewkits.krelay.unit

import dev.brewkits.krelay.KRelayInstanceImpl
import dev.brewkits.krelay.KRelayPersistenceAdapter
import dev.brewkits.krelay.PersistedCommand
import dev.brewkits.krelay.RelayFeature
import dev.brewkits.krelay.runTestBlocking
import dev.brewkits.krelay.unit.PersistedDispatchTest.RecordingPersistenceAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A persisted action that has run must not come back from storage. */
class PersistedRunsOnceTest {
    interface ToastFeature : RelayFeature {
        fun show(message: String)
    }

    private class Screen(val onShow: () -> Unit = {}) : ToastFeature {
        val shown = mutableListOf<String>()
        override fun show(message: String) {
            onShow()
            shown += message
        }
    }

    private val storage = RecordingPersistenceAdapter()

    /** A new instance of the same scope over the same storage is what an app restart looks like. */
    private fun launchApp(adapter: KRelayPersistenceAdapter = storage) = KRelayInstanceImpl("once").apply {
        setPersistenceAdapter(adapter)
        registerActionFactory(ToastFeature::class, "toast", "show") { payload -> { it.show(payload) } }
    }

    private fun KRelayInstanceImpl.send(message: String) =
        dispatchPersisted(ToastFeature::class, "toast", "show", message, 0)

    private fun stored() = storage.loadAll("once").values.flatten().map { it.payload }

    @Test
    fun replayedAction_doesNotRunAgainAfterRestart() {
        val app = launchApp()
        val first = Screen()
        app.send("paid")
        app.register(ToastFeature::class, first)
        assertEquals(listOf("paid"), first.shown)

        val restarted = launchApp()
        val second = Screen()
        restarted.restorePersistedActions()
        restarted.register(ToastFeature::class, second)
        assertTrue(second.shown.isEmpty(), "ran again after restart: ${second.shown}")
    }

    @Test
    fun onlyTheActionThatRan_isDeleted() {
        val app = launchApp()
        app.onMainThread = { false }
        val posted = ArrayDeque<() -> Unit>()
        app.postToMain = { posted.addLast(it) }
        app.send("1")
        app.send("2")
        app.register(ToastFeature::class, Screen())
        assertEquals(2, stored().size, "an action still on its way must stay in storage")

        posted.removeFirst()()
        assertEquals(1, stored().size)
        posted.removeFirst()()
        assertTrue(stored().isEmpty())
    }

    @Test
    fun deletedBeforeItRuns_soACrashDoesNotRepeatIt() {
        val app = launchApp()
        var storedWhileRunning = -1
        app.send("crash")
        app.register(ToastFeature::class, Screen(onShow = { storedWhileRunning = stored().size }))
        assertEquals(0, storedWhileRunning)
    }

    @Test
    fun restoreInTheSameProcess_doesNotQueueASecondCopy() {
        val app = launchApp()
        val screen = Screen()
        app.send("paid")
        app.restorePersistedActions()
        app.register(ToastFeature::class, screen)
        assertEquals(listOf("paid"), screen.shown)
        assertTrue(stored().isEmpty())
    }

    @Test
    fun deliveredWhileBeingSaved_leavesNothingInStorage() {
        lateinit var app: KRelayInstanceImpl
        val screen = Screen()
        app = launchApp(object : KRelayPersistenceAdapter by storage {
            override fun save(scopeName: String, featureKey: String, command: PersistedCommand) {
                app.register(ToastFeature::class, screen)
                storage.save(scopeName, featureKey, command)
            }
        })
        app.send("paid")
        assertEquals(listOf("paid"), screen.shown)
        assertTrue(stored().isEmpty())
    }

    @Test
    fun savingAndDeliveringOnTwoThreads_leavesNothingInStorage() = runTestBlocking {
        repeat(300) {
            val app = launchApp()
            app.onMainThread = { true }
            val screen = Screen()
            val sender = launch(Dispatchers.Default) { app.send("$it") }
            val main = launch(Dispatchers.Default) { app.register(ToastFeature::class, screen) }
            sender.join()
            main.join()
            assertEquals(listOf("$it"), screen.shown)
            assertTrue(stored().isEmpty(), "left in storage in round $it")
        }
    }

    @Test
    fun returnedToTheQueue_isStoredOnceAndDeletedOnDelivery() {
        val app = launchApp()
        app.onMainThread = { false }
        val posted = ArrayDeque<() -> Unit>()
        app.postToMain = { posted.addLast(it) }
        val old = Screen()
        val new = Screen()
        app.send("paid")
        app.register(ToastFeature::class, old)
        app.unregister(ToastFeature::class, old)
        assertEquals(1, stored().size)

        app.register(ToastFeature::class, new)
        while (posted.isNotEmpty()) posted.removeFirst()()
        assertEquals(listOf("paid"), new.shown)
        assertTrue(stored().isEmpty())
    }

    @Test
    fun storageFailure_doesNotStopTheAction() {
        val app = launchApp(object : KRelayPersistenceAdapter by storage {
            override fun remove(scopeName: String, featureKey: String, command: PersistedCommand): Unit = error("disk")
        })
        val screen = Screen()
        app.send("paid")
        app.register(ToastFeature::class, screen)
        assertEquals(listOf("paid"), screen.shown)
    }
}
