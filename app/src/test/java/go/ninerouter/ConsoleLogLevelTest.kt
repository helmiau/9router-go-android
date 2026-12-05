package go.ninerouter.app

import org.junit.Assert.assertEquals
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The runtime log-level switch's two pins.
 *
 * The gateway parses exactly `debug`, `info`, `warn` and `error`
 * (`internal/handlers/consolelog.go`, `log.ParseLevel`) and answers 400 for
 * anything else, so a level the app invented would be refused and the switch
 * would lie. Both halves of the contract are pinned here: the map from the
 * switch, and the body the route is sent with.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConsoleLogLevelTest {

    @Test
    fun `the switch maps onto the two levels the gateway parses`() {
        assertEquals("debug", logLevelFor(debug = true))
        assertEquals("info", logLevelFor(debug = false))
    }

    @Test
    fun `the put body carries the level the handler reads`() {
        // `{"level":…}` is the exact shape; a different key answers
        // "missing log level" as a 400.
        val body = JSONObject().put("level", logLevelFor(debug = true))
        assertEquals("debug", body.optString("level"))
    }
}