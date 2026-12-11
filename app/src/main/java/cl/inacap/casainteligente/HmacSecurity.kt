package cl.inacap.casainteligente

import android.util.Base64
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object HmacSecurity {

    // Clave independiente para HMAC-SHA256
    // 32 bytes = 256 bits
    private val claveHmac =
        "CasaIoT-HMAC-2026-Clave-Segura!!"
            .toByteArray(Charsets.UTF_8)

    fun generarHmacSha256(
        texto: String
    ): String {

        val mac =
            Mac.getInstance("HmacSHA256")

        val clave =
            SecretKeySpec(
                claveHmac,
                "HmacSHA256"
            )

        mac.init(clave)

        val firma =
            mac.doFinal(
                texto.toByteArray(
                    Charsets.UTF_8
                )
            )

        return Base64.encodeToString(
            firma,
            Base64.NO_WRAP
        )
    }

    fun verificarHmacSha256(
        texto: String,
        hmacEsperado: String
    ): Boolean {

        return try {

            val calculado =
                Base64.decode(
                    generarHmacSha256(texto),
                    Base64.NO_WRAP
                )

            val esperado =
                Base64.decode(
                    hmacEsperado,
                    Base64.NO_WRAP
                )

            MessageDigest.isEqual(
                calculado,
                esperado
            )

        } catch (e: Exception) {

            false
        }
    }
}