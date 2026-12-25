package cn.ogay.wta

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class ScaffoldSerializationTest {
    @Serializable
    private data class Envelope(val code: Int, val message: String)

    @Test
    fun serializationPluginRoundTripsEnvelope() {
        val json = Json.encodeToString(Envelope.serializer(), Envelope(0, "Success"))

        assertEquals("""{"code":0,"message":"Success"}""", json)
        assertEquals(Envelope(0, "Success"), Json.decodeFromString(Envelope.serializer(), json))
    }
}
