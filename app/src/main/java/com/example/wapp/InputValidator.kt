package com.example.wapp

/**
 * Input validation, integer-pesewas money conversion, and USSD result classification.
 * Money is always stored as integer pesewas (Long) — never Float or Double.
 */
object InputValidator {

    private val LOCAL_GHANA_PHONE = Regex("^0\\d{9}$")
    private val INTL_GHANA_PHONE = Regex("^\\+233\\d{9}$")
    private val MERCHANT_ID = Regex("^\\d{4,12}$")
    private val AMOUNT_PATTERN = Regex("^\\d+(\\.\\d{1,2})?$")

    data class PhoneResult(
        val isValid: Boolean,
        val normalizedForUssd: String = ""
    )

    private fun stripWhitespace(raw: String): String {
        var hasSpace = false
        for (i in raw.indices) {
            if (raw[i].isWhitespace()) {
                hasSpace = true
                break
            }
        }
        if (!hasSpace) return raw
        val sb = StringBuilder(raw.length)
        for (i in raw.indices) {
            val c = raw[i]
            if (!c.isWhitespace()) sb.append(c)
        }
        return sb.toString()
    }

    fun validateGhanaPhone(raw: String): PhoneResult {
        val cleaned = stripWhitespace(raw)
        return when {
            LOCAL_GHANA_PHONE.matches(cleaned) -> PhoneResult(true, cleaned)
            INTL_GHANA_PHONE.matches(cleaned) -> PhoneResult(true, "0" + cleaned.substring(4))
            else -> PhoneResult(false)
        }
    }

    fun validateMerchantNumber(raw: String): PhoneResult {
        val cleaned = stripWhitespace(raw)
        return if (MERCHANT_ID.matches(cleaned)) {
            PhoneResult(true, cleaned)
        } else {
            PhoneResult(false)
        }
    }

    /**
     * Parses a Ghana Cedi decimal string (up to 2 decimal places) into integer pesewas (Long).
     * Returns null if blank, non-numeric, more than 2 decimal places, or <= 0.
     */
    fun parsePesewas(raw: String): Long? {
        val cleaned = raw.trim()
        if (!AMOUNT_PATTERN.matches(cleaned)) return null

        val parts = cleaned.split(".")
        val cedis = parts[0].toLongOrNull() ?: return null
        val pesewasPart = when (parts.size) {
            1 -> 0L
            2 -> {
                val frac = parts[1]
                when (frac.length) {
                    1 -> (frac.toLongOrNull() ?: return null) * 10L
                    2 -> frac.toLongOrNull() ?: return null
                    else -> return null
                }
            }
            else -> return null
        }

        if (cedis > (Long.MAX_VALUE - pesewasPart) / 100L) return null
        val total = cedis * 100L + pesewasPart
        return if (total > 0L) total else null
    }

    fun formatPesewas(pesewas: Long): String {
        val negative = pesewas < 0
        val abs = if (negative) -pesewas else pesewas
        val cedis = abs / 100L
        val rem = abs % 100L
        val formatted = "$cedis.${rem.toString().padStart(2, '0')}"
        return if (negative) "-$formatted" else formatted
    }

    /**
     * Formats amount for USSD input: "100" for whole cedis, "10.50" when pesewas > 0.
     */
    fun formatForUssdInput(pesewas: Long): String {
        val cedis = pesewas / 100L
        val rem = pesewas % 100L
        return if (rem == 0L) {
            cedis.toString()
        } else {
            "$cedis.${rem.toString().padStart(2, '0')}"
        }
    }

    /**
     * Classifies a USSD network response message.
     * Note: Default MTN Ghana patterns — confirm exact texts on your test SIM/phone.
     */
    fun classifyUssdResponse(response: String): TransactionStatus {
        val lower = response.lowercase()
        if (lower.isBlank()) return TransactionStatus.UNKNOWN

        val cancelPatterns = listOf(
            "cancelled",
            "canceled",
            "aborted by user",
            "user cancelled"
        )
        if (cancelPatterns.any { lower.contains(it) }) {
            return TransactionStatus.CANCELLED
        }

        val failurePatterns = listOf(
            "failed",
            "invalid",
            "insufficient",
            "not enough",
            "incorrect",
            "wrong pin",
            "pin blocked",
            "blocked",
            "unable to process",
            "connection problem",
            "invalid mmi",
            "mmi code",
            "timed out",
            "timeout",
            "declined",
            "not registered",
            "does not exist",
            "exceeded",
            "unsuccessful",
            "terminated",
            "try again later",
            "error"
        )
        if (failurePatterns.any { lower.contains(it) }) {
            return TransactionStatus.FAILED
        }

        val successPatterns = listOf(
            "successful",
            "successfully",
            "you have sent",
            "you have received",
            "cash in of",
            "cash out of",
            "cashout of",
            "payment made",
            "payment of",
            "credited",
            "confirmed",
            "new balance",
            "your balance",
            "current balance",
            "airtime",
            "financial transaction id",
            "transaction id:",
            "external transaction id",
            "transaction reference"
        )
        if (successPatterns.any { lower.contains(it) }) {
            return TransactionStatus.SUCCESS
        }

        return TransactionStatus.UNKNOWN
    }

    /**
     * Detects transient Android/carrier loading banners (e.g. "USSD code running...")
     * so the accessibility engine does not terminate before the real provider screen appears.
     */
    fun isTransientUssdPrompt(prompt: String): Boolean {
        val lower = prompt.trim().lowercase()
        if (lower.isEmpty()) return true
        val transientPhrases = listOf(
            "ussd code running",
            "running...",
            "please wait",
            "processing your request",
            "dialing",
            "dialling",
            "connecting..."
        )
        return transientPhrases.any { lower == it || (lower.length < 48 && lower.contains(it)) }
    }
}
