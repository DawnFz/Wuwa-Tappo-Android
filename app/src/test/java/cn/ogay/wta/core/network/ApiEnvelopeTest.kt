package cn.ogay.wta.core.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiEnvelopeTest {
    private val parser = ApiEnvelopeParser(Json { isLenient = true })

    @Test
    fun parsesDataEnvelope() {
        val envelope = parser.parse(
            """{"code":0,"message":"Success","request_id":"rid","data":{"value":7}}""",
        )
        requireNotNull(envelope)
        assertEquals(0, envelope.code)
        assertEquals("Success", envelope.message)
        assertEquals("rid", envelope.requestId)
        assertEquals(7, envelope.data?.jsonObject?.get("value")?.jsonPrimitive?.int)
    }

    @Test
    fun parsesResultFallbackAndOptionalFields() {
        val envelope = parser.parse("""{"code":200,"result":[1,2]}""")
        requireNotNull(envelope)
        assertEquals(200, envelope.code)
        assertNull(envelope.message)
        assertNull(envelope.requestId)
        assertTrue(envelope.data != null)
    }

    @Test
    fun acceptsMessageAlias() {
        val envelope = parser.parse("""{"code":1,"msg":"服务端消息"}""")
        requireNotNull(envelope)
        assertEquals("服务端消息", envelope.message)
    }

    @Test
    fun returnsNullForInvalidEnvelopeShapes() {
        assertNull(parser.parse("not json"))
        assertNull(parser.parse("[]"))
        assertNull(parser.parse("""{"message":"missing code"}"""))
        assertNull(parser.parse("""{"code":"not-an-int"}"""))
    }
}
