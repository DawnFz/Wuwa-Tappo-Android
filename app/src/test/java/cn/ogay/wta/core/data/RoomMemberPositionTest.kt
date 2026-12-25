package cn.ogay.wta.core.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomMemberPositionTest {
    @Test
    fun encodesAndDecodesOnePositionPerUid() {
        val raw = setOf(
            encodeMemberPosition(20, MemberPosition(0.25f, 0.5f))!!,
            encodeMemberPosition(21, MemberPosition(0f, 1f))!!,
        )

        val decoded = decodeMemberPositions(raw)

        assertEquals(2, decoded.size)
        assertEquals(0.25f, decoded[20]!!.xFraction, 0.0001f)
        assertEquals(0.5f, decoded[20]!!.yFraction, 0.0001f)
        assertEquals(0f, decoded[21]!!.xFraction, 0.0001f)
        assertEquals(1f, decoded[21]!!.yFraction, 0.0001f)
    }

    @Test
    fun clampsFiniteFractionsAndRejectsNonFiniteOrInvalidUids() {
        assertEquals(
            "12:0.0:1.0",
            encodeMemberPosition(12, MemberPosition(-2f, 5f)),
        )
        assertNull(encodeMemberPosition(0, MemberPosition(0.5f, 0.5f)))
        assertNull(encodeMemberPosition(12, MemberPosition(Float.NaN, 0.5f)))
        assertNull(encodeMemberPosition(12, MemberPosition(0.5f, Float.POSITIVE_INFINITY)))
    }

    @Test
    fun malformedEntriesAreIgnored() {
        val decoded = decodeMemberPositions(
            setOf(
                "",
                "20",
                "20:0.25",
                "0:0.25:0.5",
                "-1:0.25:0.5",
                "x:0.25:0.5",
                "20:oops:0.5",
                "20:0.25:oops",
                "20:NaN:0.5",
                "21:0.75:0.25",
            ),
        )

        assertEquals(setOf(21), decoded.keys)
        assertTrue(decoded[21]!!.xFraction == 0.75f)
    }
}
