package com.example.wapp

/**
 * Represents a step in the USSD interaction flow.
 *
 * AUTO      -> auto-filled by accessibility service
 * PIN       -> pause, let user enter PIN manually (never read or stored)
 * REFERENCE -> pause, let user enter Reference manually
 * MANUAL    -> pause, let user enter anything manually
 */
enum class StepType {
    AUTO,
    PIN,
    REFERENCE,
    MANUAL
}

data class Step(
    val type: StepType,
    val value: String? = null,
    val expectedPromptHint: String? = null
)
