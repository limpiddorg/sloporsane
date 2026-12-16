package org.limpidd.sos.mobile

import kotlin.test.Test
import kotlin.test.assertEquals

class LoadingBuoyTest {
    @Test
    fun posesFollowElapsedTimeAcrossRefreshRatesAndLoopBoundaries() {
        assertEquals(listOf(0, 50, 100, 150, 0), (0..4).map { buoyFrame(it * 625_000_000L) })
        assertEquals(0, buoyFrame(12_499_999L))
        assertEquals(1, buoyFrame(12_500_000L))
        assertEquals(199, buoyFrame(2_499_999_999L))
        for (hz in listOf(60, 120)) {
            for (tick in 0..5 * hz) {
                assertEquals(tick * 80 / hz % 200, buoyFrame(tick * 1_000_000_000L / hz))
            }
        }
    }
}
