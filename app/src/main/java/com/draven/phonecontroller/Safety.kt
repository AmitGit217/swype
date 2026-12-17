package com.draven.phonecontroller

/** Decides when the controller must stop and ask Confirm / Cancel. Pure Kotlin. */
object Safety {
    private val risky = listOf(
        // English
        "send", "delete", "remove", "erase", "trash", "discard", "uninstall", "pay", "payment",
        "buy", "purchase", "checkout", "check out", "place order", "order now", "submit",
        "confirm", "transfer", "post", "publish", "share", "book now", "subscribe", "reply",
        // Spanish
        "enviar", "envía", "envia", "borrar", "eliminar", "pagar", "pago", "comprar", "compra",
        "confirmar", "publicar", "transferir", "suscribirse", "reservar", "tramitar pedido", "realizar pedido",
        "compartir", "responder"
    )

    private val passwordWords = Regex(
        "(^|[^\\p{L}])(password|passcode|passwort|contraseña|contrasena|clave|pin|cvv|cvc)($|[^\\p{L}])",
        RegexOption.IGNORE_CASE
    )

    /** Returns a reason when tapping [label] could send, delete, pay or submit; otherwise null. */
    fun riskReason(label: String?): String? {
        if (label.isNullOrBlank()) return null
        val l = label.lowercase().replace('_', ' ')
        val hit = risky.firstOrNull { w -> Regex("(^|[^\\p{L}])" + Regex.escape(w) + "($|[^\\p{L}])").containsMatchIn(l) }
            ?: return null
        return "It looks like a send / delete / pay / submit action (\"" + hit + "\")."
    }

    /** True when a field is a password / PIN field, either flagged by Android or named like one. */
    fun isPasswordField(flaggedPassword: Boolean, label: String?): Boolean =
        flaggedPassword || (!label.isNullOrBlank() && passwordWords.containsMatchIn(label.replace('_', ' ')))
}
