package io.zer0.muse.ui.memory

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.zer0.memory.ai.MemoryLinkDao
import io.zer0.memory.fact.FactStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MemoryGraphRaceTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun oldScopeFinishingLateCannotReplaceCurrentGraph() = runTest(dispatcher) {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val store = mockk<FactStore>()
        val links = mockk<MemoryLinkDao>()
        coEvery { store.getByScopeAndSpace("main", "old", any()) } coAnswers {
            started.complete(Unit)
            withContext(NonCancellable) { release.await() }
            finished.complete(Unit)
            listOf(FactStore.Fact(id = 1, fact = "old", importance = 0, confidence = 1f))
        }
        coEvery { store.getByScopeAndSpace("main", "new", any()) } returns
            listOf(FactStore.Fact(id = 1, fact = "new", importance = 0, confidence = 1f))
        coEvery { links.listBySpaceAndScope(any(), any()) } returns emptyList()
        val vm = MemoryGraphViewModel(ApplicationProvider.getApplicationContext<Application>(), store, links)

        vm.load("main", "old")
        runCurrent()
        withContext(Dispatchers.IO) { withTimeout(5_000) { started.await() } }
        vm.load("main", "new")
        runCurrent()
        repeat(500) {
            if (!vm.state.value.isLoading) return@repeat
            Thread.sleep(10)
            runCurrent()
        }
        release.complete(Unit)
        withContext(Dispatchers.IO) { withTimeout(5_000) { finished.await() } }
        advanceUntilIdle()

        assertEquals("new", vm.state.value.spaceId)
        assertEquals("new", vm.state.value.nodes.single().title)
    }

    @Test
    fun editRejectsFactFromAnotherSpace() = runTest(dispatcher) {
        val store = mockk<FactStore>()
        val links = mockk<MemoryLinkDao>()
        coEvery { store.getById(1) } returns
            FactStore.Fact(id = 1, fact = "other", importance = 0, confidence = 1f, scope = "main", spaceId = "other")
        val vm = MemoryGraphViewModel(ApplicationProvider.getApplicationContext<Application>(), store, links)
        val result = CompletableDeferred<Boolean>()

        vm.editNode(1, "changed", "main", "current") { result.complete(it) }
        runCurrent()
        repeat(500) {
            if (!result.isCompleted) {
                Thread.sleep(10)
                runCurrent()
            }
        }
        assertFalse(result.await())
        coVerify(exactly = 0) { store.update(any(), any(), any()) }
    }

    @Test
    fun oldPinCompletionDoesNotChangeSameIdInNewSpace() = runTest(dispatcher) {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val completed = CompletableDeferred<Unit>()
        val store = mockk<FactStore>()
        val links = mockk<MemoryLinkDao>()
        coEvery { store.getById(1) } returns
            FactStore.Fact(id = 1, fact = "old", importance = 0, confidence = 1f, scope = "main", spaceId = "old")
        coEvery { store.setPinned(1, true, "main", "old") } coAnswers {
            started.complete(Unit)
            release.await()
            completed.complete(Unit)
            true
        }
        coEvery { store.getByScopeAndSpace("main", "new", any()) } returns
            listOf(FactStore.Fact(id = 1, fact = "new", importance = 0, confidence = 1f, spaceId = "new"))
        coEvery { links.listBySpaceAndScope(any(), any()) } returns emptyList()
        val vm = MemoryGraphViewModel(ApplicationProvider.getApplicationContext<Application>(), store, links)

        vm.togglePin(1, "main", "old")
        runCurrent()
        withContext(Dispatchers.IO) { withTimeout(5_000) { started.await() } }
        vm.load("main", "new")
        repeat(500) {
            runCurrent()
            if (vm.state.value.isLoading) Thread.sleep(10)
        }
        release.complete(Unit)
        withContext(Dispatchers.IO) { withTimeout(5_000) { completed.await() } }
        advanceUntilIdle()

        assertEquals("new", vm.state.value.spaceId)
        assertFalse(vm.state.value.nodes.single().isPinned)
    }
}
