package com.example.wapp

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Notification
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
        private const val PIN_TIMEOUT_MS = 120_000L
        private const val USSD_DISMISS_GRACE_MS = 5_000L
        private const val DISMISS_VERIFY_DELAY_MS = 280L
        private const val CONTENT_EVENT_THROTTLE_MS = 120L
        private const val MAX_TREE_DEPTH = 16
        private const val MAX_NODES_VISITED = 250

        private val ACTION_BUTTON_LABELS = setOf(
            "send", "reply", "submit", "ok", "cancel", "close", "dismiss", "done", "got it", "confirm"
        )

        private val stateMachine = UssdEngineStateMachine()
        private val mainHandler = Handler(Looper.getMainLooper())
        private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var timeoutRunnable: Runnable? = null
        private var dismissGraceRunnable: Runnable? = null

        private data class ActiveTxMetadata(
            val transactionId: String,
            val type: String,
            val number: String,
            val amountPesewas: Long
        )

        @Volatile
        private var activeTxMeta: ActiveTxMetadata? = null

        @Volatile
        private var onSessionFinished: ((String?, TransactionStatus, String) -> Unit)? = null

        @Volatile
        private var onStepRecorded: (suspend (String?, Int, StepType, String, String?) -> Unit)? = null

        fun isSessionActive(): Boolean = stateMachine.isActive()

        fun startSequence(
            newSequence: List<Step>,
            transactionId: String? = null,
            dialCode: String = "*171#",
            transactionType: String = "",
            recipientNumber: String = "",
            amountPesewas: Long = 0L,
            onFinalSent: (() -> Unit)? = null,
            onStepAudit: (suspend (String?, Int, StepType, String, String?) -> Unit)? = null,
            onFinished: ((String?, TransactionStatus, String) -> Unit)? = null
        ): Boolean {
            val initialSnapshot = stateMachine.start(newSequence, transactionId, dialCode) ?: return false
            activeTxMeta = if (!transactionId.isNullOrBlank()) {
                ActiveTxMetadata(
                    transactionId = transactionId,
                    type = transactionType,
                    number = recipientNumber,
                    amountPesewas = amountPesewas
                )
            } else {
                null
            }
            onStepRecorded = onStepAudit
            onSessionFinished = { txId, status, response ->
                onFinalSent?.invoke()
                onFinished?.invoke(txId, status, response)
            }
            cancelDismissGrace()
            UssdEventBus.updateSession(initialSnapshot)
            scheduleTimeout(STEP_TIMEOUT_MS)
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
            cancelDismissGrace()
            activeTxMeta = null
            stateMachine.reset()
            onSessionFinished = null
            onStepRecorded = null
            UssdEventBus.updateSession(UssdSessionSnapshot(state = UssdEngineState.IDLE))
            Log.d(TAG, "Sequence stopped")
        }

        fun reset() = stopSequence()

        private fun handleTerminalAction(action: UssdEngineStateMachine.Action) {
            when (action) {
                is UssdEngineStateMachine.Action.CompleteSession -> {
                    cancelTimeout()
                    cancelDismissGrace()
                    val txId = stateMachine.transactionId
                    val meta = activeTxMeta
                    activeTxMeta = null
                    val callback = onSessionFinished
                    onSessionFinished = null
                    onStepRecorded = null
                    if (action.status == TransactionStatus.UNKNOWN && meta != null) {
                        ProviderResponseMatcher.registerPendingVerification(
                            transactionId = meta.transactionId,
                            type = meta.type,
                            number = meta.number,
                            amountPesewas = meta.amountPesewas
                        )
                    } else if (meta != null) {
                        ProviderResponseMatcher.unregister(meta.transactionId)
                    }
                    UssdEventBus.updateSession(stateMachine.snapshot("Session finished"))
                    UssdEventBus.post(action.finalResponse)
                    callback?.invoke(txId, action.status, action.finalResponse)
                }

                is UssdEngineStateMachine.Action.HandOffToUser -> {
                    cancelTimeout()
                    cancelDismissGrace()
                    val txId = stateMachine.transactionId
                    val meta = activeTxMeta
                    activeTxMeta = null
                    val callback = onSessionFinished
                    onSessionFinished = null
                    onStepRecorded = null
                    if (action.status == TransactionStatus.UNKNOWN && meta != null) {
                        ProviderResponseMatcher.registerPendingVerification(
                            transactionId = meta.transactionId,
                            type = meta.type,
                            number = meta.number,
                            amountPesewas = meta.amountPesewas
                        )
                    } else if (meta != null) {
                        ProviderResponseMatcher.unregister(meta.transactionId)
                    }
                    UssdEventBus.updateSession(stateMachine.snapshot("Session ended"))
                    UssdEventBus.post(action.reason)
                    callback?.invoke(txId, action.status, action.reason)
                }

                else -> Unit
            }
        }

        private fun scheduleTimeout(durationMs: Long = STEP_TIMEOUT_MS) {
            cancelTimeout()
            val runnable = Runnable {
                val action = stateMachine.onTimeout()
                handleTerminalAction(action)
            }
            timeoutRunnable = runnable
            mainHandler.postDelayed(runnable, durationMs)
        }

        private fun cancelTimeout() {
            timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            timeoutRunnable = null
        }

        private fun scheduleDismissGrace() {
            if (dismissGraceRunnable != null) return
            val runnable = Runnable {
                dismissGraceRunnable = null
                if (stateMachine.isActive()) {
                    val action = stateMachine.onUssdDialogClosedUnexpectedly()
                    handleTerminalAction(action)
                }
            }
            dismissGraceRunnable = runnable
            mainHandler.postDelayed(runnable, USSD_DISMISS_GRACE_MS)
        }

        private fun cancelDismissGrace() {
            dismissGraceRunnable?.let { mainHandler.removeCallbacks(it) }
            dismissGraceRunnable = null
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val info = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            packageNames = null
            flags = AccessibilityServiceInfo.DEFAULT or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        this.serviceInfo = info
        Log.d(TAG, "Service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val active = stateMachine.isActive()
        val pendingFollowUp = ProviderResponseMatcher.hasPendingVerifications()
        if (!active && !pendingFollowUp) return

        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            handleNotificationEvent(event)
            return
        }

        if (!active) return

        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) return

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (nowMs - lastContentEventMs < CONTENT_EVENT_THROTTLE_MS) return
            lastContentEventMs = nowMs
        }

        val ussdRoot = findActiveUssdRoot()
        if (ussdRoot == null) {
            // If USSD dialog vanished while post-PIN / awaiting result, wait brief grace window then finalize UNKNOWN
            if ((event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) &&
                stateMachine.isPostSubmissionPhase()
            ) {
                UssdEventBus.updateSession(
                    stateMachine.snapshot("USSD closed — checking for provider confirmation…")
                )
                scheduleDismissGrace()
            }
            return
        }

        cancelDismissGrace()
        val pkg = ussdRoot.packageName?.toString() ?: return
        if (pkg !in UssdEngineStateMachine.ALLOWED_USSD_PACKAGES) return

        val extractedFromNodes = collectDialogText(ussdRoot)
        val fallbackEventText = event.text
            ?.mapNotNull { it?.toString()?.trim() }
            ?.filter { it.isNotEmpty() && it.lowercase() !in ACTION_BUTTON_LABELS }
            ?.joinToString("\n")
            .orEmpty()
        val promptText = extractedFromNodes.ifBlank { fallbackEventText }
        if (promptText.isBlank()) return

        val editTexts = findNodesByClassSuffix(ussdRoot, "EditText")
        val sendBtn = findActionButton(ussdRoot, listOf("Send", "Reply", "Submit"))
        val okBtn = findActionButton(
            ussdRoot,
            listOf("OK", "Ok", "Close", "Dismiss", "Done", "Got it", "Confirm"),
            allowAnyDialogButton = editTexts.isEmpty()
        )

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
                    scheduleTimeout(STEP_TIMEOUT_MS)
                    val msg = if (stateMachine.state == UssdEngineState.AWAITING_RESULT) {
                        "Waiting for network response…"
                    } else {
                        "Waiting for next USSD prompt…"
                    }
                    UssdEventBus.updateSession(stateMachine.snapshot(msg))
                }
            }

            is UssdEngineStateMachine.Action.PauseForPin -> {
                scheduleTimeout(PIN_TIMEOUT_MS)
                // Never read editText.text (Product Rule 1)
                recordStepAudit(action.stepIndex, StepType.PIN, action.promptText, null)
                UssdEventBus.updateSession(
                    stateMachine.snapshot("Paused: Enter your MoMo PIN in the USSD prompt")
                )
            }

            is UssdEngineStateMachine.Action.PauseForManual -> {
                scheduleTimeout(PIN_TIMEOUT_MS)
                recordStepAudit(action.stepIndex, action.stepType, action.promptText, null)
                UssdEventBus.updateSession(
                    stateMachine.snapshot("Paused: Enter value manually in the USSD prompt")
                )
            }

            is UssdEngineStateMachine.Action.CompleteSession -> {
                handleTerminalAction(action)
                dismissUssdDialog(okBtn, screen.promptText, allowBackFallback = action.clickOk || !screen.hasInputBox)
            }

            is UssdEngineStateMachine.Action.HandOffToUser -> {
                handleTerminalAction(action)
            }
        }
    }

    private fun handleNotificationEvent(event: AccessibilityEvent) {
        val sourcePkg = event.packageName?.toString()
        if (sourcePkg == packageName) return

        val notification = event.parcelableData as? Notification
        val extras = notification?.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val eventBody = event.text
            ?.mapNotNull { it?.toString()?.trim() }
            ?.filter { it.isNotEmpty() }
            ?.joinToString(" ")
            .orEmpty()

        val body = listOfNotNull(
            bigText?.trim()?.takeIf { it.isNotEmpty() },
            text?.trim()?.takeIf { it.isNotEmpty() },
            eventBody.takeIf { it.isNotEmpty() }
        ).firstOrNull() ?: return

        val combined = listOfNotNull(title?.trim()?.takeIf { it.isNotEmpty() }, body)
            .joinToString(": ")
            .trim()

        // 1. If a USSD session is still active (e.g. inside the 5s dismiss grace window), finish it now
        val meta = activeTxMeta
        if (stateMachine.isActive() && meta != null) {
            if (ProviderResponseMatcher.matchesTransactionContext(combined, meta.number, meta.amountPesewas)) {
                val status = InputValidator.classifyUssdResponse(combined)
                if (status == TransactionStatus.SUCCESS || status == TransactionStatus.FAILED) {
                    val action = stateMachine.resolveFromProviderNotification(status, combined)
                    handleTerminalAction(action)
                    return
                }
            }
        }

        // 2. Otherwise match against any recent UNKNOWN transaction whose USSD closed unexpectedly
        val matched = ProviderResponseMatcher.matchNotificationToPending(
            title = title,
            body = body,
            sourcePackage = sourcePkg,
            ownPackage = packageName
        ) ?: return

        val wappApp = application as? WappApplication ?: return
        serviceScope.launch {
            wappApp.ensureInitialized()
            wappApp.container.transactionRepository.updateTransactionStatus(
                transactionId = matched.transactionId,
                status = matched.status,
                responseText = matched.responseText
            )
            val tx = wappApp.container.transactionRepository.getTransactionById(matched.transactionId)
            if (tx != null) {
                WappNotificationHelper.notifyTransactionOutcome(
                    context = applicationContext,
                    transactionId = tx.id,
                    type = tx.type,
                    amountPesewas = tx.amountPesewas,
                    number = tx.phone,
                    status = matched.status
                )
            }
            UssdEventBus.post(matched.responseText)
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

    private fun findActiveUssdRoot(): AccessibilityNodeInfo? {
        val activeRoot = rootInActiveWindow
        if (activeRoot != null && activeRoot.packageName?.toString() in UssdEngineStateMachine.ALLOWED_USSD_PACKAGES) {
            return activeRoot
        }
        val windowList = runCatching { windows }.getOrNull() ?: return null
        for (win in windowList) {
            val root = runCatching { win.root }.getOrNull() ?: continue
            if (root.packageName?.toString() in UssdEngineStateMachine.ALLOWED_USSD_PACKAGES) {
                return root
            }
        }
        return null
    }

    private var lastContentEventMs: Long = 0L

    private fun collectDialogText(root: AccessibilityNodeInfo): String {
        val lines = LinkedHashSet<String>()
        val counter = IntArray(1)
        collectDialogTextRecursive(root, lines, depth = 0, visited = counter)
        return lines.joinToString("\n")
    }

    private fun collectDialogTextRecursive(
        node: AccessibilityNodeInfo,
        out: LinkedHashSet<String>,
        depth: Int,
        visited: IntArray
    ) {
        if (depth > MAX_TREE_DEPTH || visited[0] >= MAX_NODES_VISITED) return
        visited[0]++

        val cls = node.className?.toString().orEmpty()
        val isInputOrButton = cls.endsWith("EditText") || cls.endsWith("Button")
        if (!isInputOrButton && cls.contains("TextView", ignoreCase = true)) {
            val txt = node.text?.toString()?.trim().orEmpty()
            if (txt.isNotEmpty() && txt.lowercase() !in ACTION_BUTTON_LABELS) {
                out.add(txt)
            }
        }
        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (visited[0] >= MAX_NODES_VISITED) return
            node.getChild(i)?.let { child ->
                collectDialogTextRecursive(child, out, depth + 1, visited)
            }
        }
    }

    private fun findNodesByClassSuffix(
        node: AccessibilityNodeInfo,
        classSuffix: String
    ): List<AccessibilityNodeInfo> {
        val list = mutableListOf<AccessibilityNodeInfo>()
        findNodesByClassSuffixRecursive(node, classSuffix, list, depth = 0, visited = IntArray(1))
        return list
    }

    private fun findNodesByClassSuffixRecursive(
        node: AccessibilityNodeInfo,
        classSuffix: String,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int,
        visited: IntArray
    ) {
        if (depth > MAX_TREE_DEPTH || visited[0] >= MAX_NODES_VISITED) return
        visited[0]++
        if (node.className?.toString()?.endsWith(classSuffix) == true) out.add(node)
        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (visited[0] >= MAX_NODES_VISITED) return
            node.getChild(i)?.let { child ->
                findNodesByClassSuffixRecursive(child, classSuffix, out, depth + 1, visited)
            }
        }
    }

    private var dismissVerifyRunnable: Runnable? = null

    private fun dismissUssdDialog(
        okBtn: AccessibilityNodeInfo?,
        terminalPrompt: String,
        allowBackFallback: Boolean
    ) {
        dismissVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        dismissVerifyRunnable = null

        val clicked = clickNodeOrClickableParent(okBtn)
        if (!clicked && allowBackFallback) {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }

        val normalizedTerminal = terminalPrompt.trim()
        val verify = Runnable {
            dismissVerifyRunnable = null
            if (stateMachine.isActive()) return@Runnable
            val lingeringRoot = findActiveUssdRoot() ?: return@Runnable
            if (findNodesByClassSuffix(lingeringRoot, "EditText").isNotEmpty()) return@Runnable
            val currentText = collectDialogText(lingeringRoot).trim()
            if (normalizedTerminal.isNotEmpty() && currentText == normalizedTerminal) {
                val retryOk = findActionButton(
                    lingeringRoot,
                    listOf("OK", "Ok", "Close", "Dismiss", "Done", "Got it", "Confirm"),
                    allowAnyDialogButton = true
                )
                if (!clickNodeOrClickableParent(retryOk) && allowBackFallback) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
            }
        }
        dismissVerifyRunnable = verify
        mainHandler.postDelayed(verify, DISMISS_VERIFY_DELAY_MS)
    }

    private fun clickNodeOrClickableParent(node: AccessibilityNodeInfo?): Boolean {
        var current = node
        var steps = 0
        while (current != null && steps < 4) {
            if (current.isClickable && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            current = current.parent
            steps++
        }
        return node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    private fun findActionButton(
        node: AccessibilityNodeInfo,
        labels: List<String>,
        allowAnyDialogButton: Boolean = false
    ): AccessibilityNodeInfo? {
        val buttons = findNodesByClassSuffix(node, "Button")
        for (label in labels) {
            val match = buttons.firstOrNull {
                it.text?.toString()?.trim()?.equals(label, ignoreCase = true) == true ||
                    it.contentDescription?.toString()?.trim()?.equals(label, ignoreCase = true) == true
            }
            if (match != null) return match
        }
        val primaryBtn = buttons.firstOrNull { it.viewIdResourceName == "android:id/button1" }
        if (primaryBtn != null) return primaryBtn
        if (allowAnyDialogButton) {
            return buttons.firstOrNull {
                it.viewIdResourceName == "android:id/button2" ||
                    it.viewIdResourceName == "android:id/button3"
            } ?: buttons.firstOrNull()
        }
        return null
    }

    override fun onDestroy() {
        dismissVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        dismissVerifyRunnable = null
        super.onDestroy()
    }
}
