package ai.trusend.sdk.auth

import ai.trusend.sdk.parseObject
import ai.trusend.sdk.text
import okio.ByteString.Companion.decodeBase64

/** Token claims read by the SDK, times in ms. The signature is not verified: that is the server's job. */
internal class JwtClaims private constructor(val expiresAt: Long?, private val issuedAt: Long?, val subject: String?) {
    /**
     * When to ask for a new token: 5 minutes before expiry; if the token lives under 10 minutes, at half its lifetime.
     * `null` means the token has no expiry, nothing to renew.
     */
    fun renewalAt(now: Long): Long? {
        val expiresAt = expiresAt ?: return null
        val lifetime = expiresAt - (issuedAt ?: now)
        return if (lifetime < 600_000) expiresAt - lifetime / 2 else expiresAt - 300_000
    }

    companion object {
        /** `null` means not a JWT. */
        fun parse(token: String): JwtClaims? {
            val payload = token.split('.').takeIf { it.size == 3 }?.get(1)?.decodeBase64() ?: return null
            val claims = parseObject(payload.utf8()) ?: return null
            // A number in a string is ignored. The bound keeps the arithmetic above from overflowing.
            fun time(key: String): Long? = (claims.opt(key) as? Number)?.toDouble()?.let { (it.coerceIn(0.0, 1e12) * 1000).toLong() }
            return JwtClaims(time("exp"), time("iat"), claims.text("sub"))
        }
    }
}
