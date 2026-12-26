package com.envi.wispr.cleanup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Product Outcome: records only trailing full stops removed by casual mode so history and insertion know what changed. */
class CasualDeliveryTest {
    @Test fun onlyAFullStopCasualModeRemovedIsRemembered() {
        assertEquals(CasualDelivery('.'), CasualDelivery.between("See you at five.", "See you at five", casualMode = true))
        assertEquals(CasualDelivery('\u3002'), CasualDelivery.between("\u660E\u5929\u89C1\u3002", "\u660E\u5929\u89C1", casualMode = true))
        assertEquals(CasualDelivery(null), CasualDelivery.between("Are you coming?", "Are you coming?", casualMode = true))
        assertNull(CasualDelivery.between("See you at five.", "See you at five.", casualMode = false))
    }
}
