package app.orchard.tv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrCodeTest {

    @Test
    fun encodesShortAndLanUrlsWithValidFinderPatterns() {
        val m1 = QrCode.encodeMatrix("http://192.168.3.5:9991/s/f1c120b7cf")
        assertNotNull(m1)
        m1!!
        // 36 bytes -> Version 3 (29x29)
        assertEquals(29, m1.size)
        // Top-left finder pattern outer 7x7 ring
        for (i in 0..6) {
            assertTrue(m1[0][i])
            assertTrue(m1[6][i])
            assertTrue(m1[i][0])
            assertTrue(m1[i][6])
        }
        // White ring inside finder pattern
        assertFalse(m1[1][1])
        assertFalse(m1[5][5])
        // Center 3x3 dark
        assertTrue(m1[3][3])
        // Dark module at (4*version + 9, 8)
        assertTrue(m1[4 * 3 + 9][8])
    }

    @Test
    fun rejectsOversizedPayloadGracefully() {
        val huge = "x".repeat(200)
        assertNull(QrCode.encodeMatrix(huge))
    }
}
