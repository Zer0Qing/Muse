package io.zer0.muse.automation.vdisplay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class UiAgentDisplayControl internal constructor(displayId: Int) {
    enum class Owner { ASSISTANT, USER, CLOSED }

    data class State(val displayId: Int, val owner: Owner, val revision: Long)

    private val inputLock = Mutex()
    private val current = MutableStateFlow(State(displayId, Owner.ASSISTANT, 0))
    val state = current.asStateFlow()

    suspend fun awaitAssistant(): State? = current.first { it.owner != Owner.USER }
        .takeIf { it.owner == Owner.ASSISTANT }

    suspend fun takeOver(display: State): Boolean = changeOwner(display, Owner.ASSISTANT, Owner.USER)

    suspend fun returnToAssistant(display: State): Boolean = changeOwner(display, Owner.USER, Owner.ASSISTANT)

    private suspend fun changeOwner(display: State, from: Owner, to: Owner): Boolean = inputLock.withLock {
        if (current.value != display || display.owner != from) return@withLock false
        current.value = display.copy(owner = to, revision = display.revision + 1)
        true
    }

    // A model response is usable only in the turn that captured its screen.
    suspend fun <T> runForAssistant(display: State, action: suspend () -> T): T? = inputLock.withLock {
        if (current.value != display || display.owner != Owner.ASSISTANT) return@withLock null
        action()
    }

    suspend fun <T> captureForAssistant(
        display: State,
        displayIdOf: (T) -> Int?,
        capture: suspend () -> T,
    ): T? = runForAssistant(display) {
        val result = capture()
        val nextDisplayId = displayIdOf(result)
        if (nextDisplayId != null && nextDisplayId != display.displayId) {
            current.value = display.copy(displayId = nextDisplayId, revision = display.revision + 1)
        }
        result
    }

    suspend fun runForUser(display: State, action: suspend () -> Boolean): Boolean = inputLock.withLock {
        if (current.value != display || display.owner != Owner.USER) return@withLock false
        action()
    }

    suspend fun close() = inputLock.withLock {
        val display = current.value
        current.value = display.copy(owner = Owner.CLOSED, revision = display.revision + 1)
    }
}
