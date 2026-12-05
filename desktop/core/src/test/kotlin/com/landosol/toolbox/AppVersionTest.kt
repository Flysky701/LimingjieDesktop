package com.landosol.toolbox

import org.junit.Assert.assertEquals
import org.junit.Test

class AppVersionTest {
    @Test fun `the shipped version is the one this branch declares`() {
        assertEquals("2.1.1-beta.5", AppVersion.name)
        assertEquals(20101, AppVersion.code)
    }

    @Test fun `every surface prints one label`() {
        // A version this build will never have, so it cannot quietly pass by matching the real one.
        assertEquals("9.9.9 (99909)", appVersionLabel("9.9.9", 99909))
        assertEquals("版本 ${AppVersion.label}", AppVersion.display)
    }
}
