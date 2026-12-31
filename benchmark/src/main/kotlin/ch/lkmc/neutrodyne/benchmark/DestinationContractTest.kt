// SPDX-License-Identifier: Unlicense

package ch.lkmc.neutrodyne.benchmark

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** Keeps benchmark navigation aligned with the radio home's destination model. */
@RunWith(AndroidJUnit4::class)
class DestinationContractTest {
    @Test fun radioHomeIsNotAMenuEntry() {
        assertNull(Destination.RADIO_HOME.menuText)
    }

    @Test fun libraryOpensFromItsMenuEntry() {
        assertEquals("Library", Destination.LIBRARY.menuText)
    }
}
