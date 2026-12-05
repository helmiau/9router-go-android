package go.ninerouter.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The staged-binary aftermath, the decision the rotation crash lived in.
 *
 * `downloadAndStageBinary` swallows the `CancellationException` a destroyed
 * view raises, so the coroutine resumes past the rotation. Two things have to
 * happen then, and they are independent: the staged binary still has to be
 * applied (a restart through a context that outlives the view), and nothing
 * may touch the view. The old code ran
 * `GatewayService.restart(requireContext())` unconditionally, which threw on
 * the detached fragment.
 */
class StagedBinaryAftermathTest {

    @Test
    fun `a staged binary restarts whether or not the view is attached`() {
        assertTrue(stagedBinaryAftermath(attached = true, staged = true).restart)
        // The crash case: rotation during the download. Staged is staged.
        assertTrue(stagedBinaryAftermath(attached = false, staged = true).restart)
    }

    @Test
    fun `a failed download restarts nothing`() {
        assertFalse(stagedBinaryAftermath(attached = true, staged = false).restart)
        assertFalse(stagedBinaryAftermath(attached = false, staged = false).restart)
    }

    @Test
    fun `only an attached view is drawn to`() {
        assertTrue(stagedBinaryAftermath(attached = true, staged = true).draw)
        assertFalse(stagedBinaryAftermath(attached = false, staged = true).draw)
        // A detached view follows a rotation; a drill-down "still drawing to a
        // dead view" is the bug this pair exists to make impossible.
    }
}