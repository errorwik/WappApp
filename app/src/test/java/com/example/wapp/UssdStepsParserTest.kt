package com.example.wapp

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UssdStepsParserTest {

    @Test
    fun `parse valid cash in custom steps and keep pin value null`() {
        val result = UssdStepsParser.parse(
            "*171#",
            "3, 1, <phoneNumber>, <phoneNumber>, <amount>, <pin>"
        )
        assertTrue(result is UssdStepsParser.ParseResult.Success)
        val success = result as UssdStepsParser.ParseResult.Success
        assertEquals("*171#", success.ussdCode)
        assertEquals(6, success.steps.size)
        assertEquals(StepType.PIN, success.steps[5].type)
        assertNull(success.steps[5].value)
    }

    @Test
    fun `parse reports exact step number for empty step`() {
        val result = UssdStepsParser.parse("*171#", "3, , 1")
        assertTrue(result is UssdStepsParser.ParseResult.Error)
        val error = result as UssdStepsParser.ParseResult.Error
        assertEquals(2, error.stepNumber)
        assertTrue(error.message.contains("Step 2"))
    }

    @Test
    fun `parse reports exact step number for unknown placeholder`() {
        val result = UssdStepsParser.parse("*171#", "1, 1, <merchant>, <amount>, <pin>")
        assertTrue(result is UssdStepsParser.ParseResult.Error)
        val error = result as UssdStepsParser.ParseResult.Error
        assertEquals(3, error.stepNumber)
        assertTrue(error.message.contains("Step 3"))
    }

    @Test
    fun `dry run summary lists resolved steps and never dials`() {
        val summary = UssdStepsParser.buildDryRunSummary(
            rawUssdCode = "*171#",
            rawSteps = "1, 1, <phoneNumber>, <amount>, <reference>, <pin>",
            samplePhone = "0244123456",
            sampleAmount = "50"
        )
        assertTrue(summary.contains("Dial: *171#"))
        assertTrue(summary.contains("0244123456"))
        assertTrue(summary.contains("[REFERENCE]"))
        assertTrue(summary.contains("[PIN]"))
    }

    @Test
    fun `legacy custom ussd json normalizes stable id and ussd code`() {
        val legacyJson = """[{"name":"Old Flow","stepsString":"*171#,3,1,<phoneNumber>","sim":0,"isStepByStep":true}]"""
        val list = CustomUssd.fromJsonList(Gson(), legacyJson)
        assertEquals(1, list.size)
        assertTrue(list[0].stableId().isNotBlank())
        assertEquals("*171#", list[0].effectiveUssdCode())
        assertEquals("3, 1, <phoneNumber>", list[0].effectiveStepsString())
    }
}
