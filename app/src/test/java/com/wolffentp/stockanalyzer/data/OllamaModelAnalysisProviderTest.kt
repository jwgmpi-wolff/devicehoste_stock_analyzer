package com.wolffentp.stockanalyzer.data

import com.wolffentp.stockanalyzer.domain.AnalysisResult
import com.wolffentp.stockanalyzer.domain.Direction
import com.wolffentp.stockanalyzer.domain.Horizon
import com.wolffentp.stockanalyzer.domain.NewsSentimentBatch
import com.wolffentp.stockanalyzer.domain.ProjectedPriceRange
import com.wolffentp.stockanalyzer.domain.Quote
import com.wolffentp.stockanalyzer.domain.Recommendation
import com.wolffentp.stockanalyzer.domain.TimestampedSentiment
import com.wolffentp.stockanalyzer.domain.TraderProfile
import java.time.Instant
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OllamaModelAnalysisProviderTest {
    private lateinit var server: MockWebServer

    @Before fun setUp() { server = MockWebServer().also { it.start() } }
    @After fun tearDown() { server.shutdown() }

    @Test
    fun acceptsBoundedStructuredFreeModelReview() {
        runBlocking {
            server.enqueue(MockResponse().setBody("""{"response":"{\"recommendation\":\"BUY\",\"low\":95.0,\"high\":112.0,\"rationale\":\"Signals align.\",\"guidance\":\"Day trader: confirm the intraday setup and reassess if momentum fades.\"}"}"""))
            val review = provider().analyze(result(), settings())
            assertEquals(Recommendation.BUY, review.recommendation)
            assertEquals("qwen3:4b", review.model)
            assertEquals(95.0, review.low, 0.0)
            assertTrue(review.guidance.startsWith("Day trader:"))
        }
    }

    @Test
    fun rejectsHallucinatedOutlierRange() {
        runBlocking {
            server.enqueue(MockResponse().setBody("""{"response":"{\"recommendation\":\"BUY\",\"low\":1.0,\"high\":1000.0,\"rationale\":\"Invented.\"}"}"""))
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { provider().analyze(result(), settings()) }
            }
        }
    }

    @Test
    fun sendsOnlyNewsCurrentAtModelCallTime() {
        runBlocking {
            server.enqueue(MockResponse().setBody("""{"response":"{\"recommendation\":\"HOLD\",\"low\":95.0,\"high\":105.0,\"rationale\":\"Current evidence is mixed.\",\"guidance\":\"Day trader: wait for confirmation and review downside risk.\"}"}"""))
            provider().analyze(result(withNews = true), settings())
            val body = server.takeRequest().body.readUtf8()
            assertTrue(body.contains("Current headline"))
            assertTrue(body.contains("2026-08-11T14:50:00Z"))
            assertFalse(body.contains("Stale headline"))
            assertFalse(body.contains("Future headline"))
            assertTrue(body.contains("maintenance break 5-6 PM"))
            assertTrue(body.contains("possibilities, not observed evidence"))
            assertTrue(body.contains("Institutional execution"))
        }
    }

    @Test
    fun rejectsUnavailableAnalysisBeforeCallingModel() {
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                provider().analyze(result().copy(recommendation = Recommendation.UNAVAILABLE), settings())
            }
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun rejectsStaleOvernightAnalysisBeforeCallingModel() {
        val at = Instant.parse("2026-08-12T06:00:00Z")
        val stale = result().copy(
            lastDataTimestamp = at.minusSeconds(16 * 60),
            quote = result().quote!!.copy(timestamp = at),
        )
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { OllamaModelAnalysisProvider(clock = { at }).analyze(stale, settings()) }
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun sendsSelectedProfileFocusAndStampsEveryReturnedReview() {
        runBlocking {
            for (profile in TraderProfile.entries) {
                server.enqueue(MockResponse().setBody("""{"response":"{\"recommendation\":\"HOLD\",\"low\":95.0,\"high\":105.0,\"rationale\":\"Isolated fixture.\",\"guidance\":\"${profile.label}: review the observed trend and confirm against fresh prices.\"}"}"""))
                val analysis = result().copy(horizon = if (profile.requiresDaily) Horizon.FIVE_DAYS else Horizon.TEN)
                val review = provider().analyze(analysis, settings().copy(traderProfile = profile))
                val prompt = server.takeRequest().body.readUtf8()
                assertEquals(profile, review.traderProfile)
                assertTrue(review.guidance.startsWith(profile.label))
                assertTrue(prompt.contains(profile.label))
                assertTrue(prompt.contains(profile.focus))
                assertTrue(prompt.contains("Do not prescribe portfolio allocations"))
                assertTrue(prompt.contains("does not change baseline signals"))
            }
        }
    }

    @Test
    fun rejectsMismatchedProfileHorizonBeforeCallingModel() {
        for (profile in TraderProfile.entries) {
            val analysis = result().copy(horizon = if (profile.requiresDaily) Horizon.TEN else Horizon.FIVE_DAYS)
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { provider().analyze(analysis, settings().copy(traderProfile = profile)) }
            }
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun rejectsMissingBlankOrOversizedProfileGuidance() {
        for (guidance in listOf(null, "", "x".repeat(1201))) {
            val field = guidance?.let { ",\\\"guidance\\\":\\\"$it\\\"" }.orEmpty()
            server.enqueue(MockResponse().setBody("""{"response":"{\"recommendation\":\"HOLD\",\"low\":95.0,\"high\":105.0,\"rationale\":\"Fixture.\"$field}"}"""))
            val error = assertThrows(IllegalArgumentException::class.java) {
                runBlocking { provider().analyze(result(), settings()) }
            }
            assertTrue(error.message!!.contains("profile guidance"))
        }
    }

    @Test
    fun historicalModelReviewIsExplicitlyLabeledAndStillProfileSpecific() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"response":"{\"recommendation\":\"HOLD\",\"low\":95.0,\"high\":105.0,\"rationale\":\"Historical fixture.\",\"guidance\":\"Day trader: this is a historical scenario; confirm with fresh prices.\"}"}"""))
        val historical = result().copy(historicalAsOf = NOW)
        val review = OllamaModelAnalysisProvider(clock = { NOW.plusSeconds(86400) }).analyze(historical, settings(), "Saved fixture history")
        val request = server.takeRequest().body.readUtf8()
        assertTrue(review.guidance.contains("historical scenario"))
        assertTrue(request.contains("HISTORICAL as of"))
        assertTrue(request.contains("not current targets"))
        assertTrue(request.contains("Saved fixture history"))
    }

    private fun settings() = ModelSettings(true, server.url("/").toString(), "qwen3:4b")

    private fun provider() = OllamaModelAnalysisProvider(clock = { NOW })

    private fun result(withNews: Boolean = false): AnalysisResult {
        return AnalysisResult(
            "MSFT", Horizon.TEN, Direction.UP, 70, "Test", NOW, NOW, 0, 1,
            Quote("MSFT", 100.0, NOW, "Test"), null, emptyList(), Recommendation.BUY,
            ProjectedPriceRange(96.0, 108.0), emptyList(), "Test analysis",
            if (withNews) NewsSentimentBatch("Test", NOW, listOf(
                TimestampedSentiment(0.5, "Current source", NOW.minusSeconds(600), "Current headline", null, "Test"),
                TimestampedSentiment(-0.5, "Old source", NOW.minusSeconds(25 * 60 * 60), "Stale headline", null, "Test"),
                TimestampedSentiment(0.5, "Future source", NOW.plusSeconds(60), "Future headline", null, "Test"),
            )) else null,
        )
    }

    private companion object { val NOW = Instant.parse("2026-08-11T15:00:00Z") }
}
