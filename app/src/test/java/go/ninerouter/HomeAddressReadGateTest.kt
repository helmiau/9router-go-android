package go.ninerouter.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The address card's read gate.
 *
 * The poller calls `applyStatus` once a second, and the publisher rows change
 * only when a connector starts or stops — so an unconditional read was two
 * gateway requests per second for values that are almost always identical
 * (~120 requests a minute on a phone with Home open). The gate below is what
 * the file's 15 s comment always described; the call it replaces made that
 * comment dead.
 */
class HomeAddressReadGateTest {

    @Test
    fun `two ticks a second apart read once`() {
        assertFalse(shouldReadAddresses(nowMs = 1_000, lastReadMs = 500, force = false))
        // The second tick is where the spent requests were.
        assertFalse(shouldReadAddresses(nowMs = 2_000, lastReadMs = 500, force = false))
    }

    @Test
    fun `the interval elapsing reads once more`() {
        assertFalse(
            shouldReadAddresses(nowMs = 15_999, lastReadMs = 1_000, force = false),
        )
        assertTrue(shouldReadAddresses(nowMs = 16_000, lastReadMs = 1_000, force = false))
    }

    @Test
    fun `a config change forces a read inside the interval`() {
        // The rows show the configured host and port, so an operator's change
        // cannot wait for the window.
        assertTrue(shouldReadAddresses(nowMs = 600, lastReadMs = 500, force = true))
    }

    @Test
    fun `the stopped-to-running edge forces a read`() {
        assertTrue(shouldReadAddresses(nowMs = 600, lastReadMs = 500, force = true))
    }
}