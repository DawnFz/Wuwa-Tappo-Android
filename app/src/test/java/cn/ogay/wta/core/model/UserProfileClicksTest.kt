package cn.ogay.wta.core.model

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UserProfileClicksTest {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
    }

    @Test
    fun availableClicksSubtractsConsumedAndClampsAtZero() {
        val profile = UserProfile(totalClickCount = 4_777_700, totalClickConsume = 48)
        assertEquals(4_777_652L, profile.availableClicks)

        val exhausted = UserProfile(totalClickCount = 10, totalClickConsume = 20)
        assertEquals(0L, exhausted.availableClicks)

        assertNull(UserProfile().availableClicks)
    }

    @Test
    fun profileParsesClickCountersAsNumbersOrNumericStrings() {
        val number = json.decodeFromString(
            UserProfile.serializer(),
            """{"id":1,"total_click_count":4777652,"total_click_consume":0}""",
        )
        assertEquals(4_777_652L, number.availableClicks)

        val string = json.decodeFromString(
            UserProfile.serializer(),
            """{"id":1,"total_click_count":"4777700","total_click_consume":"48"}""",
        )
        assertEquals(4_777_652L, string.availableClicks)

        val missing = json.decodeFromString(UserProfile.serializer(), """{"id":1}""")
        assertNull(missing.availableClicks)
    }

    /** Missing or malformed totals cannot authorize sending a fabricated zero-based total. */
    @Test
    fun malformedClickCountsCannotBecomeZeroBaselines() {
        for (value in listOf("null", "true", "\"\"", "\"n/a\"", "99999999999999999999999")) {
            val parsed = json.decodeFromString(UserProfile.serializer(), """{"total_click_count":$value}""")
            assertNull(parsed.totalClickCount)
        }
    }

    @Test
    fun appearanceWriteKeepsKnownClickCountersWhenMissing() {
        val previous = UserProfile(
            totalClickCount = 4_777_652,
            totalClickConsume = 48,
            leftTreasureChest = 1_700_000_000_000L,
            rightTreasureChest = 1_700_000_123_000L,
        )
        val merged = UserProfile().preserveClickCountsFrom(previous)

        assertEquals(4_777_652L, merged.totalClickCount)
        assertEquals(48L, merged.totalClickConsume)
        assertEquals(1_700_000_000_000L, merged.leftTreasureChest)
        assertEquals(1_700_000_123_000L, merged.rightTreasureChest)
    }

    @Test
    fun profileParsesChestCooldownsAsNumbersOrNumericStrings() {
        val parsed = json.decodeFromString(
            UserProfile.serializer(),
            """{"id":1,"left_treasure_chest":1700000001000,"right_treasure_chest":"1700000002000"}""",
        )
        assertEquals(1_700_000_001_000L, parsed.leftTreasureChest)
        assertEquals(1_700_000_002_000L, parsed.rightTreasureChest)
    }
}
