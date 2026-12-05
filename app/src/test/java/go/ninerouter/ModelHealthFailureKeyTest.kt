package go.ninerouter.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The model-health failure lookup, keyed the way the gateway writes the map.
 *
 * The gateway's `failureKey` lowercases both parts of the pair
 * (`internal/modelhealth/config.go:214`), while the breaker row's label is the
 * pair verbatim off the wire. A lookup on the raw label matched nothing for any
 * pair with an uppercase character — `OpenAI`, `GLM-4.6`, a case-spelled
 * `gemini-2.5-pro` — and the "N failures" line silently read nothing while the
 * audit and the breaker state still worked, which is why it read as "the gateway
 * reports no failures" rather than as a bug.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ModelHealthFailureKeyTest {

    private fun health(failures: JSONObject): ModelHealth =
        ModelHealth.from(
            JSONObject()
                .put("enabled", true)
                .put("failures", failures),
        )

    @Test
    fun `the gateway's lowercase key resolves for a mixed-case pair`() {
        val body = health(JSONObject("""{"openai/gpt-4o": {"count": 3}}"""))
        val row = ModelBreakerRow(
            provider = "OpenAI",
            model = "GPT-4o",
            state = "cooling",
            failures = 3,
            cooldowns = 1,
            retryAfterMs = 60_000,
        )

        assertEquals(3, failureCountOf(body, row))
    }

    @Test
    fun `a pair with no counter reads zero rather than a stale neighbour`() {
        val body = health(JSONObject("""{"openai/gpt-4o": {"count": 3}}"""))
        val other = ModelBreakerRow(
            provider = "OpenAI",
            model = "GPT-4.1",
            state = "ok",
            failures = 0,
            cooldowns = 0,
            retryAfterMs = 0,
        )

        assertEquals(0, failureCountOf(body, other))
    }

    @Test
    fun `a gateway that wrote the raw pair is still answered`() {
        // Belt and braces: the verbatim label stays as a second lookup.
        val body = health(JSONObject("""{"OpenAI/GPT-4o": 2}"""))
        val row = ModelBreakerRow(
            provider = "OpenAI",
            model = "GPT-4o",
            state = "cooling",
            failures = 2,
            cooldowns = 1,
            retryAfterMs = 60_000,
        )

        assertEquals(2, failureCountOf(body, row))
    }

    // The companion's method keeps the section's own name available to a test
    // without constructing a section (which needs a view).
    private fun failureCountOf(health: ModelHealth, row: ModelBreakerRow): Int =
        ModelHealthSection.failureCount(health, row)
}