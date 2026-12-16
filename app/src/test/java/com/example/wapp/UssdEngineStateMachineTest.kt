package com.example.wapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UssdEngineStateMachineTest {

    private fun ussdDialog(
        prompt: String,
        hasInput: Boolean = true,
        hasSend: Boolean = hasInput,
        hasOk: Boolean = !hasInput,
        pkg: String = "com.android.phone"
    ) = UssdEngineStateMachine.ScreenSnapshot(
        packageName = pkg,
        promptText = prompt,
        hasInputBox = hasInput,
        hasSendButton = hasSend,
        hasOkButton = hasOk
    )

    @Test
    fun `cash in mocked flow completes through steps pauses at pin and detects success`() {
        val sm = UssdEngineStateMachine()
        val steps = listOf(
            Step(StepType.AUTO, "3"),
            Step(StepType.AUTO, "1"),
            Step(StepType.AUTO, "0244123456"),
            Step(StepType.AUTO, "0244123456"),
            Step(StepType.AUTO, "100"),
            Step(StepType.PIN)
        )

        val initial = sm.start(steps, txId = "tx-1", dialCode = "*171#")
        assertEquals(UssdEngineState.DIALLING, initial?.state)
        assertNull(sm.start(steps, txId = "tx-2")) // Single active session rule

        // Step 0 -> "3"
        val a0 = sm.onScreenEvent(ussdDialog("1) Transfer\n2) MoMoPay\n3) Cash In"))
        assertTrue(a0 is UssdEngineStateMachine.Action.SetTextAndSend)
        assertEquals("3", (a0 as UssdEngineStateMachine.Action.SetTextAndSend).value)
        // Duplicate event on same prompt must be NoOp (never submit twice)
        assertEquals(UssdEngineStateMachine.Action.NoOp, sm.onScreenEvent(ussdDialog("1) Transfer\n2) MoMoPay\n3) Cash In")))
        sm.onAutoStepDispatched(true)

        // Step 1 -> "1"
        val a1 = sm.onScreenEvent(ussdDialog("1) Subscriber\n2) Voucher"))
        assertEquals("1", (a1 as UssdEngineStateMachine.Action.SetTextAndSend).value)
        sm.onAutoStepDispatched(true)

        // Step 2 -> phone
        val a2 = sm.onScreenEvent(ussdDialog("Enter mobile number"))
        assertEquals("0244123456", (a2 as UssdEngineStateMachine.Action.SetTextAndSend).value)
        sm.onAutoStepDispatched(true)

        // Step 3 -> repeat phone
        val a3 = sm.onScreenEvent(ussdDialog("Confirm mobile number"))
        assertEquals("0244123456", (a3 as UssdEngineStateMachine.Action.SetTextAndSend).value)
        sm.onAutoStepDispatched(true)

        // Step 4 -> amount
        val a4 = sm.onScreenEvent(ussdDialog("Enter amount"))
        assertEquals("100", (a4 as UssdEngineStateMachine.Action.SetTextAndSend).value)
        sm.onAutoStepDispatched(true)

        // Step 5 -> PIN (must pause and remain paused on content changes)
        val a5 = sm.onScreenEvent(ussdDialog("Enter MM PIN to confirm Cash In"))
        assertTrue(a5 is UssdEngineStateMachine.Action.PauseForPin)
        assertEquals(UssdEngineState.AWAITING_PIN, sm.state)
        assertEquals(
            UssdEngineStateMachine.Action.NoOp,
            sm.onScreenEvent(ussdDialog("Enter MM PIN to confirm Cash In"))
        )

        // User submits PIN manually -> final network response
        val finalAction = sm.onScreenEvent(
            ussdDialog(
                "Cash In of GHS 100.00 to 0244123456 successful. Financial Transaction Id: 998877",
                hasInput = false,
                hasOk = true
            )
        )
        assertTrue(finalAction is UssdEngineStateMachine.Action.CompleteSession)
        val completed = finalAction as UssdEngineStateMachine.Action.CompleteSession
        assertEquals(TransactionStatus.SUCCESS, completed.status)
        assertEquals(UssdEngineState.FINISHED, sm.state)
        assertFalse(sm.isActive())
    }

    @Test
    fun `pay merchant pauses at reference then advances to pin then final result`() {
        val sm = UssdEngineStateMachine()
        val steps = listOf(
            Step(StepType.AUTO, "1"),
            Step(StepType.AUTO, "1"),
            Step(StepType.AUTO, "123456"),
            Step(StepType.AUTO, "123456"),
            Step(StepType.AUTO, "50"),
            Step(StepType.REFERENCE),
            Step(StepType.PIN)
        )
        sm.start(steps, txId = "tx-merch")

        listOf("1", "1", "123456", "123456", "50").forEachIndexed { idx, expected ->
            val act = sm.onScreenEvent(ussdDialog("Prompt $idx")) as UssdEngineStateMachine.Action.SetTextAndSend
            assertEquals(expected, act.value)
            sm.onAutoStepDispatched(true)
        }

        val refPause = sm.onScreenEvent(ussdDialog("Enter Reference"))
        assertTrue(refPause is UssdEngineStateMachine.Action.PauseForManual)
        assertEquals(UssdEngineState.AWAITING_MANUAL, sm.state)

        // User submits reference -> PIN prompt appears
        val pinPause = sm.onScreenEvent(ussdDialog("Enter MM PIN"))
        assertTrue(pinPause is UssdEngineStateMachine.Action.PauseForPin)
        assertEquals(UssdEngineState.AWAITING_PIN, sm.state)

        // User submits PIN -> failure response
        val end = sm.onScreenEvent(
            ussdDialog("Transaction failed. Insufficient balance.", hasInput = false, hasOk = true)
        ) as UssdEngineStateMachine.Action.CompleteSession
        assertEquals(TransactionStatus.FAILED, end.status)
    }

    @Test
    fun `prompt mismatch stops automation and hands control to user as unknown`() {
        val sm = UssdEngineStateMachine()
        sm.start(
            listOf(
                Step(StepType.AUTO, "3", expectedPromptHint = "cash in|transfer"),
                Step(StepType.PIN)
            )
        )

        val action = sm.onScreenEvent(ussdDialog("Service temporarily unavailable"))
        assertTrue(action is UssdEngineStateMachine.Action.HandOffToUser)
        assertEquals(TransactionStatus.UNKNOWN, (action as UssdEngineStateMachine.Action.HandOffToUser).status)
        assertFalse(sm.isActive())
    }

    @Test
    fun `non phone package is completely ignored`() {
        val sm = UssdEngineStateMachine()
        sm.start(listOf(Step(StepType.AUTO, "3")))
        val action = sm.onScreenEvent(ussdDialog("1) Cash In", pkg = "com.whatsapp"))
        assertEquals(UssdEngineStateMachine.Action.NoOp, action)
        assertTrue(sm.isActive())
    }

    @Test
    fun `timeout interruption manual takeover and cancel transition safely`() {
        val sm1 = UssdEngineStateMachine()
        sm1.start(listOf(Step(StepType.AUTO, "3")))
        val timeout = sm1.onTimeout() as UssdEngineStateMachine.Action.HandOffToUser
        assertEquals(TransactionStatus.UNKNOWN, timeout.status)
        assertFalse(sm1.isActive())

        val sm2 = UssdEngineStateMachine()
        sm2.start(listOf(Step(StepType.AUTO, "3")))
        val interrupted = sm2.onServiceInterrupted() as UssdEngineStateMachine.Action.HandOffToUser
        assertEquals(TransactionStatus.UNKNOWN, interrupted.status)

        val sm3 = UssdEngineStateMachine()
        sm3.start(listOf(Step(StepType.AUTO, "3")))
        val takeover = sm3.manualTakeover() as UssdEngineStateMachine.Action.HandOffToUser
        assertEquals(TransactionStatus.UNKNOWN, takeover.status)

        val sm4 = UssdEngineStateMachine()
        sm4.start(listOf(Step(StepType.AUTO, "3")))
        val cancelled = sm4.cancel() as UssdEngineStateMachine.Action.HandOffToUser
        assertEquals(TransactionStatus.CANCELLED, cancelled.status)
    }
}
