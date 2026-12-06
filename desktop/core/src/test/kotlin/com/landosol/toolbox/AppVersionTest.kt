package com.landosol.toolbox

import org.junit.Assert.assertEquals
import org.junit.Test

class AppVersionTest {
    @Test fun `the shipped version is the one the build declares`() {
        assertEquals(System.getProperty("limingjie.test.versionName"), AppVersion.name)
        assertEquals(BuildConfig.VERSION_CODE, AppVersion.code)
    }

    @Test fun `every surface prints one label`() {
        // A version this build will never have, so it cannot quietly pass by matching the real one.
        assertEquals("9.9.9 (99909)", appVersionLabel("9.9.9", 99909))
        assertEquals("版本 ${AppVersion.label}", AppVersion.display)
    }
}
