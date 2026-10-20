package com.beprajwal.entercom.listen
import org.junit.Assert.*
import org.junit.Test
class KeyMatcherTest {
    private val ride = KeyMatcher(listOf("REGROUP", "HAZARD", "LEFT", "RIGHT", "STOPPING", "PUNCTURE"))
    @Test fun normalizationPreservesUnicodeAndDropsApostrophes() {
        assertEquals("its déjà １２ 𐐨", KeyMatcher.normalize("It’s DÉJÀ / １２ 𐐀"))
        assertEquals(listOf("GO"), KeyMatcher(listOf("GO", "go", " ")).labels)
    }
    @Test fun mishearingsAndFreeSpeechStayDistinct() {
        mapOf("hajjad" to "HAZARD", "ajarred" to "HAZARD", "write" to "RIGHT", "rite" to "RIGHT", "lift" to "LEFT", "regrew" to "REGROUP").forEach { (s,l) -> assertEquals(s,l,ride.matchCommand(s)) }
        assertEquals("HAZARD", ride.match("there's a hazard on the left side of the road"))
        assertNull(ride.matchCommand("there's a hazard on the left side of the road"))
        assertNull(ride.exactUtterance("uh hazard"))
        assertEquals("HAZARD",ride.exactUtterance("Hazard!"))
    }
    @Test fun ambiguityAndEarliestLongestExactMatch() {
        assertNull(KeyMatcher(listOf("BATS", "CATS", "X", "Y", "Z", "W")).match("pats"))
        assertEquals("GO NOW", KeyMatcher(listOf("GO", "GO NOW")).match("go now please"))
        assertEquals("LEFT",ride.match("left then hazard"))
    }
}
