package com.example.wapp

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class UssdAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "UssdAccessService"
        private const val STEP_TIMEOUT_MS = 45_000L

        private val stateMachine = UssdEngineStateMachine()
        private val mainHandler = Handler(Looper.getMainLooper())
        private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var timeoutRunnable: Runnable? = null

        @Volatile
        private var onSessionFinished: ((String?, TransactionStatus, String) -> Unit)? = null

        @Volatile
        private var onStepRecorded: (suspend (String?, Int, StepType, String, String?) -> Unit)? = null

        fun isSessionActive(): Boolean = stateMachine.isActive()

        fun startSequence(
            newSequence: List<Step>,
            transactionId: String? = null,
            dialCode: String = "*171#",
            onFinalSent: (() -> Unit)? = null,
            onStepAudit: (suspend (String?, Int, StepType, String, String?) -> Unit)? = null,
            onFinished: ((String?, TransactionStatus, String) -> Unit)? = null
        ): Boolean {
            val initialSnapshot = stateMachine.start(newSequence, transactionId, dialCode) ?: return false
            onStepRecorded = onStepAudit
            onSessionFinished = { txId, status, response ->
                onFinalSent?.invoke()
                onFinished?.invoke(txId, status, response)
            }
            UssdEventBus.updateSession(initialSnapshot)
            scheduleTimeout()
            Log.d(TAG, "Sequence started with ${newSequence.size} steps")
            return true
        }

        fun cancelSession(reason: String = "Session cancelled by user") {
            val action = stateMachine.cancel(reason)
            handleTerminalAction(action)
        }

        fun manualTakeover() {
            val action = stateMachine.manualTakeover()
            handleTerminalAction(action)
        }

        fun stopSequence() {
            cancelTimeout()
            stateMachine.reset()
            onSessionFinished = null
            onStepRecorded = null
            UssdEventBus.updateSession(UssdSessionSnapshot(state = UssdEngineState.IDLE))
            Log.d(TAG, "Sequence stopped")
        }

        fun reset() = stopSequence()

        private fun handleTerminalAction(action: UssdEngineStateMachine.Action) {
            if (action is UssdEngineStateMachine.Action.HandOffToUser) {
                cancelTimeout()
                val txId = stateMachine.transactionId
                val callback = onSessionFinished
                onSessionFinished = null
                onStepRecorded = null
                UssdEventBus.updateSession(stateMachine.snapshot(action.reason))
                UssdEventBus.post(action.reason)
                callback?.invoke(txId, action.status, action.reason)
            }
        }

        private fun scheduleTimeout() {
            cancelTimeout()
            val runnable = Runnable {
                val action = stateMachine.onTimeout()
                handleTerminalAction(action)
            }
            timeoutRunnable = runnable
            mainHandler.postDelayed(runnable, STEP_TIMEOUT_MS)
        }

        private fun cancelTimeout() {
            timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            timeoutRunnable = null
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val info = AccessibilityServiceInfo().apply {
            eventTypes =
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            packageNames = UssdEngineStateMachine.ALLOWED_USSD_PACKAGES.toTypedArray()
            flags = AccessibilityServiceInfo.DEFAULT or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        this.serviceInfo = info
        Log.d(TAG, "Service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (!stateMachine.isActive()) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return

        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString() ?: return
        if (pkg !in UssdEngineStateMachine.ALLOWED_USSD_PACKAGES) return

        val textNodes = findNodesByClass(root, "android.widget.TextView")
        val promptText = textNodes
            .mapNotNull { it.text?.toString()?.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        if (promptText.isBlank()) return

        val editTexts = findNodesByClass(root, "android.widget.EditText")
        val sendBtn = findActionButton(root, listOf("Send", "Reply", "Submit"))
        val okBtn = findActionButton(root, listOf("OK", "Ok", "Close", "Dismiss"))

        val screen = UssdEngineStateMachine.ScreenSnapshot(
            packageName = pkg,
            promptText = promptText,
            hasInputBox = editTexts.isNotEmpty(),
            hasSendButton = sendBtn != null,
            hasOkButton = okBtn != null
        )

        when (val action = stateMachine.onScreenEvent(screen)) {
            UssdEngineStateMachine.Action.NoOp -> Unit

            is UssdEngineStateMachine.Action.SetTextAndSend -> {
                UssdEventBus.updateSession(
                    stateMachine.snapshot("Sending step ${action.stepIndex + 1} of ${action.totalSteps}…")
                )
                val editText = editTexts.firstOrNull()
                val bundle = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, action.value)
                }
                val textSet = editText?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle) == true
                val clicked = textSet && sendBtn?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true

                if (clicked) {
                    recordStepAudit(action.stepIndex, StepType.AUTO, action.promptText, action.value)
                }

                val postDispatch = stateMachine.onAutoStepDispatched(clicked)
                if (postDispatch != null) {
                    handleTerminalAction(postDispatch)
                } else {
                    scheduleTimeout()
                    val msg = if (stateMachine.state == UssdEngineState.AWAITING_RESULT) {
                        "Waiting for network response…"
                    } else {
                        "Waiting for next USSD prompt…"
                    }
                    UssdEventBus.updateSession(stateMachine.snapshot(msg))
                }
            }

            is UssdEngineStateMachine.Action.PauseForPin -> {
                cancelTimeout()
                // Never read editText.text (Product Rule 1)
                recordStepAudit(action.stepIndex, StepType.PIN, action.promptText, null)
                UssdEventBus.updateSession(
                    stateMachine.snapshot("Paused: Enter your MoMo PIN in the USSD prompt")
                )
            }

            is UssdEngineStateMachine.Action.PauseForManual -> {
                cancelTimeout()
                recordStepAudit(action.stepIndex, action.stepType, action.promptText, null)
                UssdEventBus.updateSession(
                    stateMachine.snapshot("Paused: Enter value manually in the USSD prompt")
                )
            }

            is UssdEngineStateMachine.Action.CompleteSession -> {
                cancelTimeout()
                val txId = stateMachine.transactionId
                val callback = onSessionFinished
                onSessionFinished = null
                onStepRecorded = null
                UssdEventBus.updateSession(stateMachine.snapshot("Session finished"))
                UssdEventBus.post(action.finalResponse)
                callback?.invoke(txId, action.status, action.finalResponse)
                if (action.clickOk) {
                    okBtn?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
            }

            is UssdEngineStateMachine.Action.HandOffToUser -> {
                handleTerminalAction(action)
            }
        }
    }

    override fun onInterrupt() {
        Log.d(TAG, "Service interrupted")
        val action = stateMachine.onServiceInterrupted()
        handleTerminalAction(action)
    }

    private fun recordStepAudit(
        stepIndex: Int,
        stepType: StepType,
        promptText: String,
        selectionSent: String?
    ) {
        val txId = stateMachine.transactionId
        val audit = onStepRecorded ?: return
        serviceScope.launch {
            audit(txId, stepIndex, stepType, promptText, selectionSent)
        }
    }

    private fun findNodesByClass(node: AccessibilityNodeInfo, className: String): List<AccessibilityNodeInfo> {
        val list = mutableListOf<AccessibilityNodeInfo>()
        if (node.className?.toString() == className) list.add(node)
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { child -> list.addAll(findNodesByClass(child, className)) }
        }
        return list
    }

    private fun findActionButton(node: AccessibilityNodeInfo, labels: List<String>): AccessibilityNodeInfo? {
        val buttons = findNodesByClass(node, "android.widget.Button")
        for (label in labels) {
            val match = buttons.firstOrNull {
                it.text?.toString()?.trim()?.equals(label, ignoreCase = true) == true
            }
            if (match != null) return match
        }
        return buttons.firstOrNull {
            it.viewIdResourceName == "android:id/button1"
        }
    }
}
