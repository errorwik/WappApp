package com.example.wapp

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.util.UUID

/**
 * Model for storing custom USSD flows.
 *
 * @param id           Stable unique identifier for editing/deleting safely
 * @param name         User-friendly name
 * @param stepsString  Comma-separated steps (e.g., "3,1,<phoneNumber>,<amount>,<pin>")
 * @param sim          SIM slot to use (default 0)
 * @param isStepByStep Whether the USSD is step-by-step or full-string
 * @param ussdCode     Base USSD shortcode to dial first (defaults to *171#)
 */
data class CustomUssd(
    val id: String? = UUID.randomUUID().toString(),
    val name: String = "",
    val stepsString: String = "",
    val sim: Int = 0,
    val isStepByStep: Boolean = true,
    val ussdCode: String? = "*171#"
) {
    fun stableId(): String = id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()

    fun effectiveUssdCode(): String {
        val firstToken = stepsString.split(",").firstOrNull()?.trim().orEmpty()
        if (firstToken.startsWith("*") && firstToken.endsWith("#")) {
            return firstToken
        }
        val explicit = ussdCode?.trim()
        return if (!explicit.isNullOrEmpty()) explicit else "*171#"
    }

    fun effectiveStepsString(): String {
        val parts = stepsString.trim().split(",").map { it.trim() }
        val first = parts.firstOrNull().orEmpty()
        return if (first.startsWith("*") && first.endsWith("#")) {
            parts.drop(1).joinToString(", ")
        } else {
            stepsString.trim()
        }
    }

    fun normalized(): CustomUssd {
        return copy(
            id = stableId(),
            name = name.trim(),
            stepsString = effectiveStepsString(),
            sim = sim.coerceIn(0, 1),
            ussdCode = effectiveUssdCode()
        )
    }

    companion object {
        fun fromJsonList(gson: Gson, json: String?): MutableList<CustomUssd> {
            if (json.isNullOrBlank()) return mutableListOf()
            val listType = object : TypeToken<MutableList<CustomUssd>>() {}.type
            val raw: MutableList<CustomUssd> = gson.fromJson(json, listType) ?: mutableListOf()
            return raw.map { it.normalized() }.toMutableList()
        }
    }
}
