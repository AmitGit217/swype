package com.draven.phonecontroller

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyTest {
    @Test fun riskyLabelsAsk() {
        listOf("Send", "Send message", "Delete", "Pay now", "Buy", "Place order", "Submit", "Checkout",
            "Enviar", "Eliminar", "Pagar", "Comprar", "Confirmar", "send_button").forEach {
            assertNotNull(it, Safety.riskReason(it))
        }
    }
    @Test fun safeLabelsDoNotAsk() {
        listOf("Search", "Settings", "Chats", "Mom", "Sending options", "Postcode", "Buscar", null, "").forEach {
            assertNull(it.toString(), Safety.riskReason(it))
        }
    }
    @Test fun passwordFields() {
        assertTrue(Safety.isPasswordField(true, "Email"))
        assertTrue(Safety.isPasswordField(false, "Password"))
        assertTrue(Safety.isPasswordField(false, "Contraseña"))
        assertTrue(Safety.isPasswordField(false, "login_pin"))
        assertFalse(Safety.isPasswordField(false, "Search"))
        assertFalse(Safety.isPasswordField(false, "Spinner"))
    }
}
