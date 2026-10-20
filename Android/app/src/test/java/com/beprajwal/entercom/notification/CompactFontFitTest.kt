package com.beprajwal.entercom.notification
import org.junit.Assert.*
import org.junit.Test
class CompactFontFitTest {
    @Test fun nonResponsiveMetricsAreBoundedAndNeverProduceZeroOrNegativeSize() {
        var calls=0
        val size=fitCompactTextSize(66f,66){calls++;78}
        assertTrue(size>0);assertTrue(size<=66f);assertTrue(calls<=5)
    }
    @Test fun fittingRetainsBaselineAndShrinksOnlyToActualBudget() {
        assertEquals(33f,fitCompactTextSize(33f,66){39},0f)
        val result=fitCompactTextSize(66f,66){(it*1.2).toInt()}
        assertTrue(result>0);assertTrue((result*1.2).toInt()<=66)
    }
}
