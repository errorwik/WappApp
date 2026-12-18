package com.example.wapp

/**
 * Pure Kotlin USSD automation state machine.
 * Decoupled from Android Accessibility framework for deterministic mocked testing.
 */
class UssdEngineStateMachine {

    companion object {
        val ALLOWED_USSD_PACKAGES = setOf(
            "com.android.phone",
            "com.android.server.telecom",
            "com.google.android.dialer",
            "com.samsung.android.dialer",
            "com.samsung.android.incallui",
            "com.android.dialer",
            "com.mediatek.phone",
            "com.transsion.dialer",
            "com.sh.smart.caller",
            "com.miui.phone",
            "com.android.incallui",
            "com.coloros.phone",
            "com.oplus.dialer",
            "com.huawei.contacts"
        )
    }

    data class ScreenSnapshot(
        val packageName: String,
        val promptText: String,
        val hasInputBox: Boolean,
        val hasSendButton: Boolean,
        val hasOkButton: Boolean
    )

    sealed class Action {
        data object NoOp : Action()
        data class SetTextAndSend(
            val value: String,
            val stepIndex: Int,
            val totalSteps: Int,
            val promptText: String
        ) : Action()
        data class PauseForPin(
            val promptText: String,
            val stepIndex: Int,
            val totalSteps: Int
        ) : Action()
        data class PauseForManual(
            val stepType: StepType,
            val promptText: String,
            val stepIndex: Int,
            val totalSteps: Int
        ) : Action()
        data class CompleteSession(
            val status: TransactionStatus,
            val finalResponse: String,
            val clickOk: Boolean
        ) : Action()
        data class HandOffToUser(
            val status: TransactionStatus,
            val reason: String
        ) : Action()
    }

    var state: UssdEngineState = UssdEngineState.IDLE
        private set

    var transactionId: String? = null
        private set

    var currentIndex: Int = 0
        private set

    private var sequence: List<Step> = emptyList()
    private var lastHandledPromptSignature: String? = null
    private var pausedPromptText: String? = null

    fun isActive(): Boolean {
        return state != UssdEngineState.IDLE && state != UssdEngineState.FINISHED
    }

    fun isPostSubmissionPhase(): Boolean {
        return state == UssdEngineState.AWAITING_PIN ||
            state == UssdEngineState.AWAITING_MANUAL ||
            state == UssdEngineState.AWAITING_RESULT ||
            (isActive() && currentIndex > 0)
    }

    fun start(
        steps: List<Step>,
        txId: String? = null,
        dialCode: String = "*171#"
    ): UssdSessionSnapshot? {
        if (isActive()) return null
        reset()
        sequence = steps
        transactionId = txId
        state = UssdEngineState.DIALLING
        return snapshot("Dialling $dialCode…")
    }

    fun onScreenEvent(screen: ScreenSnapshot): Action {
        if (!isActive()) return Action.NoOp
        if (screen.packageName !in ALLOWED_USSD_PACKAGES) return Action.NoOp

        val trimmedPrompt = screen.promptText.trim()
        if (trimmedPrompt.isBlank()) return Action.NoOp

        val classified = InputValidator.classifyUssdResponse(trimmedPrompt)
        val isTerminalCandidate = !screen.hasInputBox && (
            screen.hasOkButton ||
                (
                    (state == UssdEngineState.AWAITING_RESULT ||
                        state == UssdEngineState.AWAITING_PIN ||
                        state == UssdEngineState.AWAITING_MANUAL ||
                        currentIndex >= sequence.size) &&
                        (classified != TransactionStatus.UNKNOWN ||
                            (!InputValidator.isTransientUssdPrompt(trimmedPrompt) && trimmedPrompt.length >= 12))
                    )
            )

        if (!screen.hasInputBox && !screen.hasSendButton && !isTerminalCandidate) {
            return Action.NoOp
        }

        // Ignore transient carrier progress screens (e.g. "USSD code running...") so we wait for real response
        if (!screen.hasInputBox && InputValidator.isTransientUssdPrompt(trimmedPrompt)) {
            return Action.NoOp
        }

        // While paused on PIN / REFERENCE / MANUAL, wait until the prompt text changes.
        if (state == UssdEngineState.AWAITING_PIN || state == UssdEngineState.AWAITING_MANUAL) {
            if (trimmedPrompt == pausedPromptText) {
                return Action.NoOp
            }
            pausedPromptText = null
            currentIndex++
        }

        // All steps finished, or network returned a terminal screen with no input box.
        if (currentIndex >= sequence.size || (!screen.hasInputBox && state == UssdEngineState.AWAITING_RESULT)) {
            finishInternal()
            return Action.CompleteSession(
                status = classified,
                finalResponse = trimmedPrompt,
                clickOk = screen.hasOkButton
            )
        }

        val promptSignature = "${currentIndex}:${screen.hasInputBox}:$trimmedPrompt"
        if (promptSignature == lastHandledPromptSignature) {
            return Action.NoOp
        }

        val step = sequence[currentIndex]

        // Verify expected prompt keywords when configured
        if (!matchesExpectedPrompt(trimmedPrompt, step.expectedPromptHint)) {
            val stepNum = currentIndex + 1
            finishInternal()
            return Action.HandOffToUser(
                status = TransactionStatus.UNKNOWN,
                reason = "Unexpected USSD prompt at step $stepNum. Handed control to user."
            )
        }

        return when (step.type) {
            StepType.AUTO -> {
                if (!screen.hasInputBox) {
                    finishInternal()
                    return Action.HandOffToUser(
                        status = if (classified == TransactionStatus.UNKNOWN) TransactionStatus.FAILED else classified,
                        reason = trimmedPrompt
                    )
                }
                val value = step.value
                if (value.isNullOrEmpty()) {
                    finishInternal()
                    return Action.HandOffToUser(
                        status = TransactionStatus.UNKNOWN,
                        reason = "Missing step value at step ${currentIndex + 1}"
                    )
                }
                state = UssdEngineState.RESPONDING
                lastHandledPromptSignature = promptSignature
                Action.SetTextAndSend(
                    value = value,
                    stepIndex = currentIndex,
                    totalSteps = sequence.size,
                    promptText = trimmedPrompt
                )
            }

            StepType.PIN -> {
                if (!screen.hasInputBox) {
                    finishInternal()
                    return Action.HandOffToUser(
                        status = classified,
                        reason = trimmedPrompt
                    )
                }
                lastHandledPromptSignature = promptSignature
                pausedPromptText = trimmedPrompt
                state = UssdEngineState.AWAITING_PIN
                Action.PauseForPin(
                    promptText = trimmedPrompt,
                    stepIndex = currentIndex,
                    totalSteps = sequence.size
                )
            }

            StepType.REFERENCE, StepType.MANUAL -> {
                if (!screen.hasInputBox) {
                    finishInternal()
                    return Action.HandOffToUser(
                        status = classified,
                        reason = trimmedPrompt
                    )
                }
                lastHandledPromptSignature = promptSignature
                pausedPromptText = trimmedPrompt
                state = UssdEngineState.AWAITING_MANUAL
                Action.PauseForManual(
                    stepType = step.type,
                    promptText = trimmedPrompt,
                    stepIndex = currentIndex,
                    totalSteps = sequence.size
                )
            }
        }
    }

    fun onAutoStepDispatched(succeeded: Boolean): Action? {
        if (!isActive()) return null
        if (!succeeded) {
            finishInternal()
            return Action.HandOffToUser(
                status = TransactionStatus.UNKNOWN,
                reason = "Could not submit step ${currentIndex + 1}. Complete manually in the USSD dialog."
            )
        }
        currentIndex++
        state = if (currentIndex >= sequence.size) {
            UssdEngineState.AWAITING_RESULT
        } else {
            UssdEngineState.AWAITING_PROMPT
        }
        return null
    }

    fun onUssdDialogClosedUnexpectedly(): Action {
        if (!isActive()) return Action.NoOp
        finishInternal()
        return Action.HandOffToUser(
            status = TransactionStatus.UNKNOWN,
            reason = "USSD closed before showing a network confirmation. Verify provider SMS or MoMo balance before retrying."
        )
    }

    fun resolveFromProviderNotification(
        status: TransactionStatus,
        responseText: String
    ): Action {
        if (!isActive()) return Action.NoOp
        finishInternal()
        return Action.CompleteSession(
            status = status,
            finalResponse = responseText,
            clickOk = false
        )
    }

    fun onTimeout(): Action {
        if (!isActive()) return Action.NoOp
        finishInternal()
        return Action.HandOffToUser(
            status = TransactionStatus.UNKNOWN,
            reason = "USSD step timed out. Check the phone screen or MoMo SMS before retrying."
        )
    }

    fun onServiceInterrupted(): Action {
        if (!isActive()) return Action.NoOp
        finishInternal()
        return Action.HandOffToUser(
            status = TransactionStatus.UNKNOWN,
            reason = "Accessibility service interrupted. Verify transaction status before retrying."
        )
    }

    fun manualTakeover(): Action {
        if (!isActive()) return Action.NoOp
        finishInternal()
        return Action.HandOffToUser(
            status = TransactionStatus.UNKNOWN,
            reason = "Manual takeover active — complete or cancel in the USSD dialog."
        )
    }

    fun cancel(reason: String = "Session cancelled by user"): Action {
        if (!isActive()) return Action.NoOp
        finishInternal()
        return Action.HandOffToUser(
            status = TransactionStatus.CANCELLED,
            reason = reason
        )
    }

    fun reset() {
        state = UssdEngineState.IDLE
        sequence = emptyList()
        currentIndex = 0
        transactionId = null
        lastHandledPromptSignature = null
        pausedPromptText = null
    }

    fun snapshot(message: String): UssdSessionSnapshot {
        return UssdSessionSnapshot(
            state = state,
            transactionId = transactionId,
            currentStepIndex = currentIndex,
            totalSteps = sequence.size,
            message = message
        )
    }

    private fun finishInternal() {
        state = UssdEngineState.FINISHED
        lastHandledPromptSignature = null
        pausedPromptText = null
    }

    private fun matchesExpectedPrompt(promptText: String, hint: String?): Boolean {
        val trimmedHint = hint?.trim().orEmpty()
        if (trimmedHint.isEmpty()) return true
        val lowerPrompt = promptText.lowercase()
        val keywords = trimmedHint.split("|").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (keywords.isEmpty()) return true
        return keywords.any { lowerPrompt.contains(it) }
    }
}
