package com.beprajwal.entercom.voice
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
class EarconVectorsTest {
    @Test fun matchesEverySampleFromTheSwiftProducerAtBothRates() {
        val fixture=File(System.getProperty("entercom.fixtures"),"earcons.json")
        assertTrue("Swift earcon fixture must exist",fixture.isFile)
        val cases=JsonParser.parseString(fixture.readText()).asJsonObject.getAsJsonArray("cases")
        assertEquals(12,cases.size())
        for(element in cases) {
            val c=element.asJsonObject;val sound=Earcon.entries.single{it.fixtureName==c["earcon"].asString}
            val rate=c["sampleRate"].asDouble;val expected=c.getAsJsonObject("expect");val hex=expected["pcmF32LE"].asString
            val bytes=hex.chunked(2).map{it.toInt(16).toByte()}.toByteArray();val data=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val reference=FloatArray(bytes.size/4){Float.fromBits(data.int)};val actual=EarconSynth.samples(sound,rate)
            assertEquals(c["id"].asString,expected["count"].asInt,actual.size)
            assertEquals(expected["durationUs"].asLong,Math.round(EarconSynth.targetDuration(sound)*1000000))
            assertEquals(expected["peakE6"].asInt,Math.round(actual.maxOf{abs(it)}*1000000))
            assertArrayEquals(c["id"].asString,reference,actual,1e-4f)
        }
    }
}
