package cn.ogay.wta.core.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenPolicyTest {
    @Test
    fun convertsSecondsAndKeepsMilliseconds() {
        assertNull(TokenPolicy.expiryFromApi(0))
        assertNull(TokenPolicy.expiryFromApi(-1))
        assertEquals(1_700_000_000_000, TokenPolicy.expiryFromApi(1_700_000_000))
        assertEquals(1_700_000_000_000, TokenPolicy.expiryFromApi(1_700_000_000_000))
    }

    @Test
    fun renewIsNeededForUnknownOrNearExpiry() {
        val now = 1_000_000_000L
        assertTrue(TokenPolicy.needsRenew(null, now))
        assertTrue(TokenPolicy.needsRenew(now + TokenPolicy.DAY_MS, now))
        assertFalse(TokenPolicy.needsRenew(now + 10 * TokenPolicy.DAY_MS, now))
    }

    @Test
    fun fallbackRenewalUsesAtLeastSevenDaysFromNow() {
        val now = 1_000_000_000L
        assertEquals(now + 7 * TokenPolicy.DAY_MS, TokenPolicy.fallbackRenewedExpiry(null, now))
        assertEquals(
            now + 10 * TokenPolicy.DAY_MS + 7 * TokenPolicy.DAY_MS,
            TokenPolicy.fallbackRenewedExpiry(now + 10 * TokenPolicy.DAY_MS, now),
        )
    }

    @Test
    fun normalizesPastedToken() {
        assertEquals("abc123", TokenPolicy.normalizeToken("  abc123  "))
        assertEquals("abc123", TokenPolicy.normalizeToken("Bearer abc123"))
        assertEquals("abc123", TokenPolicy.normalizeToken("bearer   abc123  "))
        assertEquals("abc123", TokenPolicy.normalizeToken("  BEARER abc123 "))
    }

    @Test
    fun rejectsInvalidTokenInput() {
        assertThrows(IllegalArgumentException::class.java) { TokenPolicy.normalizeToken("") }
        assertThrows(IllegalArgumentException::class.java) { TokenPolicy.normalizeToken("Bearer ") }
        assertThrows(IllegalArgumentException::class.java) { TokenPolicy.normalizeToken("abc def") }
        assertThrows(IllegalArgumentException::class.java) { TokenPolicy.normalizeToken("abc\ndef") }
        assertThrows(IllegalArgumentException::class.java) {
            TokenPolicy.normalizeToken("a".repeat(8193))
        }
    }
}
