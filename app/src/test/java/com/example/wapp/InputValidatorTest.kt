package com.example.wapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InputValidatorTest {

    @Test
    fun `validates local and +233 ghana phone numbers`() {
        val local = InputValidator.validateGhanaPhone("0244123456")
        assertTrue(local.isValid)
        assertEquals("0244123456", local.normalizedForUssd)

        val intl = InputValidator.validateGhanaPhone("+233244123456")
        assertTrue(intl.isValid)
        assertEquals("0244123456", intl.normalizedForUssd)

        assertFalse(InputValidator.validateGhanaPhone("024412345").isValid)
        assertFalse(InputValidator.validateGhanaPhone("123456").isValid)
    }

    @Test
    fun `validates merchant number with separate rule`() {
        assertTrue(InputValidator.validateMerchantNumber("123456").isValid)
        assertFalse(InputValidator.validateMerchantNumber("123").isValid)
        assertFalse(InputValidator.validateMerchantNumber("12AB").isValid)
    }

    @Test
    fun `parses and formats pesewas using Long only`() {
        assertEquals(10000L, InputValidator.parsePesewas("100"))
        assertEquals(1050L, InputValidator.parsePesewas("10.5"))
        assertEquals(1055L, InputValidator.parsePesewas("10.55"))
        assertNull(InputValidator.parsePesewas("0"))
        assertNull(InputValidator.parsePesewas("-5"))
        assertNull(InputValidator.parsePesewas("10.555"))
        assertEquals("100.00", InputValidator.formatPesewas(10000L))
        assertEquals("100", InputValidator.formatForUssdInput(10000L))
        assertEquals("10.50", InputValidator.formatForUssdInput(1050L))
    }

    @Test
    fun `classifies ussd responses conservatively`() {
        assertEquals(
            TransactionStatus.SUCCESS,
            InputValidator.classifyUssdResponse("Cash In of GHS 100.00 successful. Financial Transaction Id: 12345")
        )
        assertEquals(
            TransactionStatus.FAILED,
            InputValidator.classifyUssdResponse("Invalid PIN. Please try again.")
        )
        assertEquals(
            TransactionStatus.CANCELLED,
            InputValidator.classifyUssdResponse("Transaction cancelled by user.")
        )
        assertEquals(
            TransactionStatus.UNKNOWN,
            InputValidator.classifyUssdResponse("Please wait while we process your request.")
        )
    }
}
