package com.example.wapp

/**
 * Parses and validates comma-separated custom USSD step sequences.
 * Ensures PIN, REFERENCE, and MANUAL steps never store values.
 */
object UssdStepsParser {

    sealed class ParseResult {
        data class Success(val ussdCode: String, val steps: List<Step>) : ParseResult()
        data class Error(val stepNumber: Int, val message: String) : ParseResult()
    }

    private val USSD_CODE_REGEX = Regex("^[*#][0-9*#]+#$")
    private val KNOWN_PLACEHOLDERS = setOf(
        "<phonenumber>",
        "<phone number>",
        "<enter phone number>",
        "<repeat phone number>",
        "<amount>",
        "<pin>",
        "<reference>",
        "<manual>"
    )

    fun isValidUssdCode(rawCode: String): Boolean {
        val trimmed = rawCode.trim()
        return USSD_CODE_REGEX.matches(trimmed)
    }

    fun parse(rawUssdCode: String, rawSteps: String): ParseResult {
        val code = rawUssdCode.trim().ifEmpty { "*171#" }
        if (!isValidUssdCode(code)) {
            return ParseResult.Error(0, "Base USSD code must look like *171#")
        }

        val trimmedSteps = rawSteps.trim()
        if (trimmedSteps.isEmpty()) {
            return ParseResult.Error(1, "Step 1 is missing")
        }

        val tokens = trimmedSteps.split(",")
        val parsed = mutableListOf<Step>()

        tokens.forEachIndexed { index, rawToken ->
            val stepNumber = index + 1
            val token = rawToken.trim()
            if (token.isEmpty()) {
                return ParseResult.Error(stepNumber, "Step $stepNumber is empty")
            }

            if (token.contains('<') || token.contains('>')) {
                if (!token.startsWith("<") || !token.endsWith(">")) {
                    return ParseResult.Error(
                        stepNumber,
                        "Step $stepNumber has an invalid placeholder '$token'"
                    )
                }
                val lower = token.lowercase()
                if (lower !in KNOWN_PLACEHOLDERS) {
                    return ParseResult.Error(
                        stepNumber,
                        "Step $stepNumber has unknown placeholder '$token'"
                    )
                }
                when (lower) {
                    "<pin>" -> parsed.add(Step(StepType.PIN, null))
                    "<reference>" -> parsed.add(Step(StepType.REFERENCE, null))
                    "<manual>" -> parsed.add(Step(StepType.MANUAL, null))
                    "<amount>" -> parsed.add(Step(StepType.AUTO, "<amount>"))
                    else -> parsed.add(Step(StepType.AUTO, "<phoneNumber>"))
                }
            } else {
                parsed.add(Step(StepType.AUTO, token))
            }
        }

        return ParseResult.Success(code, parsed)
    }

    fun resolveForExecution(
        rawUssdCode: String,
        rawSteps: String,
        phone: String,
        amount: String
    ): ParseResult {
        return when (val result = parse(rawUssdCode, rawSteps)) {
            is ParseResult.Error -> result
            is ParseResult.Success -> {
                val resolved = result.steps.map { step ->
                    if (step.type == StepType.AUTO) {
                        val value = when (step.value) {
                            "<phoneNumber>" -> phone
                            "<amount>" -> amount
                            else -> step.value
                        }
                        if (value.isNullOrBlank()) {
                            val idx = result.steps.indexOf(step) + 1
                            return ParseResult.Error(
                                idx,
                                "Step $idx requires ${step.value} to be entered on the main screen"
                            )
                        }
                        step.copy(value = value)
                    } else {
                        step.copy(value = null)
                    }
                }
                ParseResult.Success(result.ussdCode, resolved)
            }
        }
    }

    fun buildDryRunSummary(
        rawUssdCode: String,
        rawSteps: String,
        samplePhone: String,
        sampleAmount: String
    ): String {
        return when (val result = resolveForExecution(rawUssdCode, rawSteps, samplePhone, sampleAmount)) {
            is ParseResult.Error -> "Validation error: ${result.message}"
            is ParseResult.Success -> {
                val lines = mutableListOf<String>()
                lines.add("Dry run (no call will be dialled)")
                lines.add("Dial: ${result.ussdCode}")
                result.steps.forEachIndexed { index, step ->
                    val stepNum = index + 1
                    val desc = when (step.type) {
                        StepType.AUTO -> "Step $stepNum [AUTO]: send \"${step.value}\""
                        StepType.REFERENCE -> "Step $stepNum [REFERENCE]: pause for manual entry"
                        StepType.PIN -> "Step $stepNum [PIN]: pause for manual PIN (never read/stored)"
                        StepType.MANUAL -> "Step $stepNum [MANUAL]: pause for manual entry"
                    }
                    lines.add(desc)
                }
                lines.joinToString("\n")
            }
        }
    }
}
