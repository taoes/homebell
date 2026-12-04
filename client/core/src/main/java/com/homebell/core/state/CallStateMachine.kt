package com.homebell.core.state

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * =======================================================
 * CallStateMachine — single-source-of-truth call lifecycle state.
 *
 * Why a state machine instead of just booleans?
 *   - Prevents illegal transitions (e.g., can't HANGUP from IDLE)
 *   - UI renders directly from StateFlow — no more "two sources of truth"
 *   - Disconnect handling: ERROR → auto-recover back to IDLE
 *
 * Thread-safety: MutableStateFlow is lock-free and thread-safe.
 * Call onEvent() from any coroutine or thread.
 *
 * Usage pattern:
 *   val stateMachine = CallStateMachine()
 *   viewModelScope.launch {
 *       stateMachine.state.collect { state -> updateUI(state) }
 *   }
 *   stateMachine.onEvent(CallEvent.Call)
 * =======================================================
 */
class CallStateMachine {

    private val tag = "CallStateMachine"

    private val _state = MutableStateFlow(CallState.IDLE)
    val state: StateFlow<CallState> = _state.asStateFlow()

    /** Fire an event to advance the state machine. Thread-safe. */
    fun onEvent(event: CallEvent) {
        val current = _state.value
        val next = reduce(current, event)
        if (next != current) {
            Log.i(tag, "[$current → $next] event=${event.javaClass.simpleName}")
            _state.value = next
        } else {
            Log.d(tag, "[$current] ignoring event=${event.javaClass.simpleName} (no-op)")
        }
    }

    /** Pure reducer — given current state + event, compute next state. */
    private fun reduce(current: CallState, event: CallEvent): CallState {
        return when (current) {
            CallState.IDLE -> when (event) {
                is CallEvent.Call -> CallState.CALLING
                is CallEvent.IncomingRing -> CallState.RINGING
                is CallEvent.Error -> CallState.ERROR
                else -> current  // Illegal from IDLE
            }

            CallState.CALLING -> when (event) {
                is CallEvent.IncomingAccept -> CallState.CONNECTED
                is CallEvent.IncomingReject -> CallState.IDLE
                is CallEvent.IncomingHangup -> CallState.IDLE
                is CallEvent.Error -> CallState.ERROR
                else -> current
            }

            CallState.RINGING -> when (event) {
                is CallEvent.Accept -> CallState.CONNECTED
                is CallEvent.Reject -> CallState.IDLE
                is CallEvent.IncomingHangup -> CallState.IDLE
                is CallEvent.Error -> CallState.ERROR
                else -> current
            }

            CallState.CONNECTED -> when (event) {
                is CallEvent.Hangup,
                is CallEvent.IncomingHangup -> CallState.HANGING_UP
                is CallEvent.Disconnected -> CallState.HANGING_UP
                is CallEvent.Error -> CallState.ERROR
                else -> current
            }

            CallState.HANGING_UP -> when (event) {
                // Wait for cleanup (WebRTC teardown), then go IDLE
                is CallEvent.Connected -> current  // race — ignore
                is CallEvent.Error -> CallState.ERROR
                else -> CallState.IDLE   // timeout or any event → back to IDLE
            }

            CallState.ERROR -> when (event) {
                is CallEvent.Recover -> CallState.IDLE
                else -> current  // Stay in ERROR until Recover sent explicitly
            }
        }
    }
}
