package org.limpidd.sos.mobile

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

class AndroidUpdateTest {
    @Test
    fun offersOnlyANewerStableRelease() {
        fun available(installed: String, latest: String) = latestAndroidUpdate(installed) { url ->
            assertEquals("https://limpidd.com/api/releases/latest", url)
            """{"version":"$latest"}"""
        }
        assertEquals("1.10.0", available("1.9.0", "v1.10.0"))
        assertEquals("2.0.0", available("v1.9.9", "2.0.0"))
        assertEquals("1.2.4", available("1.2.3", "v1.2.4"))
        assertNull(available("1.2.3", "v1.2.3"))
        assertNull(available("1.10.0", "1.9.9"))
        assertNull(available("2.0.0", "v1.99.99"))
    }

    @Test
    fun devAndMalformedBuildsNeverQueryTheService() {
        for (installed in listOf("dev", "0.1.0-dev", "1.2", "v1.02.3", "v1.2.3-rc.1")) {
            assertNull(latestAndroidUpdate(installed) { fail("Unexpected request for $installed") })
        }
    }

    @Test
    fun offlineAndInvalidResponsesLeaveTheInstalledVersionAlone() {
        assertNull(latestAndroidUpdate("1.2.3") { throw IOException("offline") })
        for (response in listOf("not JSON", "{}", """{"version":null}""", """{"version":["2.0.0"]}""",
            """{"version":"v1.2.4-rc.1"}""", """{"version":"1.2.04"}""", """{"version":"v2.0.0+build"}""")) {
            assertNull(latestAndroidUpdate("1.2.3") { response }, response)
        }
    }
}
