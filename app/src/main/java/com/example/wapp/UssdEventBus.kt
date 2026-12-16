package com.example.wapp

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList

enum class UssdEngineState {
    IDLE,
    DIALLING,
    AWAITING_PROMPT,
    RESPONDING,
    AWAITING_PIN,
    AWAITING_MANUAL,
    AWAITING_RESULT,
    FINISHED
}

data class UssdSessionSnapshot(
    val state: UssdEngineState = UssdEngineState.IDLE,
    val transactionId: String? = null,
    val currentStepIndex: Int = 0,
    val totalSteps: Int = 0,
    val message: String = ""
)

object UssdEventBus {
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    private val _sessionState = MutableStateFlow(UssdSessionSnapshot())
    val sessionState: StateFlow<UssdSessionSnapshot> = _sessionState.asStateFlow()

    fun subscribe(listener: (String) -> Unit) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    fun unsubscribe(listener: (String) -> Unit) {
        listeners.remove(listener)
    }

    fun post(response: String) {
        listeners.forEach { it(response) }
    }

    fun updateSession(snapshot: UssdSessionSnapshot) {
        _sessionState.value = snapshot
    }
}
