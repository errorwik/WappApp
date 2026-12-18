package com.example.wapp

/**
 * Matches incoming provider SMS/flash notifications or status alerts against active or
 * recently dropped (UNKNOWN) transactions so real provider responses are still captured even
 * when the system USSD dialog closes prematurely.
 */
object ProviderResponseMatcher {

    const val PENDING_VERIFICATION_WINDOW_MS = 120_000L

    data class PendingTransactionContext(
        val transactionId: String,
        val type: String,
        val number: String,
        val amountPesewas: Long,
        val createdAtMillis: Long = System.currentTimeMillis()
    )

    data class MatchedProviderOutcome(
        val transactionId: String,
        val status: TransactionStatus,
        val responseText: String,
        val referenceId: String
    )

    private val pendingQueue = mutableListOf<PendingTransactionContext>()

    @Synchronized
    fun registerPendingVerification(
        transactionId: String,
        type: String,
        number: String,
        amountPesewas: Long,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        pruneExpiredLocked(nowMillis)
        pendingQueue.removeAll { it.transactionId == transactionId }
        pendingQueue.add(
            0,
            PendingTransactionContext(
                transactionId = transactionId,
                type = type,
                number = number,
                amountPesewas = amountPesewas,
                createdAtMillis = nowMillis
            )
        )
    }

    @Synchronized
    fun unregister(transactionId: String) {
        pendingQueue.removeAll { it.transactionId == transactionId }
    }

    @Synchronized
    fun hasPendingVerifications(nowMillis: Long = System.currentTimeMillis()): Boolean {
        pruneExpiredLocked(nowMillis)
        return pendingQueue.isNotEmpty()
    }

    @Synchronized
    fun clear() {
        pendingQueue.clear()
    }

    /**
     * Attempts to match an incoming notification/toast text from a carrier or messaging app
     * to a recently unresolved transaction. Returns null if the message does not look like a
     * real Mobile Money provider response or does not match any pending transaction.
     */
    @Synchronized
    fun matchNotificationToPending(
        title: String?,
        body: String?,
        sourcePackage: String? = null,
        ownPackage: String = "com.example.wapp",
        nowMillis: Long = System.currentTimeMillis()
    ): MatchedProviderOutcome? {
        if (!sourcePackage.isNullOrBlank() && sourcePackage == ownPackage) return null
        pruneExpiredLocked(nowMillis)
        if (pendingQueue.isEmpty()) return null

        val combined = listOfNotNull(
            title?.trim()?.takeIf { it.isNotEmpty() },
            body?.trim()?.takeIf { it.isNotEmpty() }
        ).joinToString(": ").trim()
        if (!isProviderTransactionMessage(combined)) return null

        val status = InputValidator.classifyUssdResponse(combined)
        if (status != TransactionStatus.SUCCESS && status != TransactionStatus.FAILED) {
            return null
        }

        val matched = findBestMatchLocked(combined) ?: return null
        pendingQueue.removeAll { it.transactionId == matched.transactionId }
        val ref = ReceiptGenerator.extractNetworkReference(combined)
        return MatchedProviderOutcome(
            transactionId = matched.transactionId,
            status = status,
            responseText = combined,
            referenceId = ref
        )
    }

    /**
     * Classifies a standalone notification text against a known active transaction when USSD
     * is currently awaiting a result/grace period.
     */
    fun matchesTransactionContext(
        combinedText: String,
        number: String,
        amountPesewas: Long
    ): Boolean {
        if (!isProviderTransactionMessage(combinedText)) return false
        val status = InputValidator.classifyUssdResponse(combinedText)
        if (status != TransactionStatus.SUCCESS && status != TransactionStatus.FAILED) return false
        return matchesNumberOrAmount(combinedText, number, amountPesewas, allowSinglePendingFallback = true)
    }

    fun isProviderTransactionMessage(text: String): Boolean {
        val lower = text.trim().lowercase()
        if (lower.length < 12) return false
        val providerKeywords = listOf(
            "financial transaction id",
            "external transaction id",
            "transaction id",
            "txnid",
            "mobilemoney",
            "mobile money",
            "momo",
            "cash in",
            "cash out",
            "cashout",
            "you have sent",
            "you have received",
            "payment made",
            "payment of",
            "telecel cash",
            "atmoney",
            "at money",
            "your balance",
            "new balance",
            "insufficient"
        )
        return providerKeywords.any { lower.contains(it) }
    }

    private fun findBestMatchLocked(text: String): PendingTransactionContext? {
        val singlePending = pendingQueue.size == 1
        // Prefer explicit number + amount match, then number match, then amount match
        return pendingQueue.firstOrNull { ctx ->
            matchesNumber(text, ctx.number) && matchesAmount(text, ctx.amountPesewas)
        } ?: pendingQueue.firstOrNull { ctx ->
            matchesNumber(text, ctx.number)
        } ?: pendingQueue.firstOrNull { ctx ->
            matchesAmount(text, ctx.amountPesewas)
        } ?: if (singlePending && ReceiptGenerator.extractNetworkReference(text).isNotBlank()) {
            pendingQueue.first()
        } else {
            null
        }
    }

    private fun matchesNumberOrAmount(
        text: String,
        number: String,
        amountPesewas: Long,
        allowSinglePendingFallback: Boolean
    ): Boolean {
        if (matchesNumber(text, number) || matchesAmount(text, amountPesewas)) return true
        return allowSinglePendingFallback && ReceiptGenerator.extractNetworkReference(text).isNotBlank()
    }

    private fun matchesNumber(text: String, number: String): Boolean {
        val cleanNum = number.filter { it.isDigit() }
        if (cleanNum.length < 4) return false
        val compactText = text.filter { it.isDigit() }
        val localZero = if (cleanNum.startsWith("233") && cleanNum.length == 12) {
            "0" + cleanNum.substring(3)
        } else {
            cleanNum
        }
        val intl = if (localZero.startsWith("0") && localZero.length == 10) {
            "233" + localZero.substring(1)
        } else {
            cleanNum
        }
        val last9 = if (localZero.length >= 9) localZero.takeLast(9) else localZero
        return compactText.contains(localZero) ||
            compactText.contains(intl) ||
            (last9.length >= 7 && compactText.contains(last9))
    }

    private fun matchesAmount(text: String, amountPesewas: Long): Boolean {
        if (amountPesewas <= 0L) return false
        val formattedDec = InputValidator.formatPesewas(amountPesewas) // e.g. "100.00"
        val formattedWhole = InputValidator.formatForUssdInput(amountPesewas) // e.g. "100"
        val normalized = text.lowercase().replace(",", "")
        return normalized.contains("ghs$formattedDec") ||
            normalized.contains("ghs $formattedDec") ||
            normalized.contains("ghc$formattedDec") ||
            normalized.contains("ghc $formattedDec") ||
            normalized.contains("ghs$formattedWhole") ||
            normalized.contains("ghs $formattedWhole") ||
            normalized.contains("ghc$formattedWhole") ||
            normalized.contains("ghc $formattedWhole") ||
            normalized.contains(formattedDec)
    }

    private fun pruneExpiredLocked(nowMillis: Long) {
        pendingQueue.removeAll { ctx ->
            nowMillis - ctx.createdAtMillis > PENDING_VERIFICATION_WINDOW_MS ||
                nowMillis < ctx.createdAtMillis
        }
    }
}
