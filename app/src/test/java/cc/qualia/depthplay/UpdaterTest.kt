package cc.qualia.depthplay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
    @Test fun versions() {
        assertTrue(Updater.newer("0.13.1", "0.13.0"))
        assertTrue(Updater.newer("v0.14.0", "0.13.9"))
        assertTrue(Updater.newer("1.0", "0.99.9"))
        assertFalse(Updater.newer("0.13.0", "0.13.0"))
        assertFalse(Updater.newer("0.12.4", "0.13.0"))
        assertFalse(Updater.newer("0.13.0", "0.13.0-pico.1"))
    }
}
