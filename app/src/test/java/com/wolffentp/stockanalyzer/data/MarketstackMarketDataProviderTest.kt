package com.wolffentp.stockanalyzer.data

import com.wolffentp.stockanalyzer.domain.Horizon
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MarketstackMarketDataProviderTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var server: MockWebServer
    private val now = Instant.parse("2026-08-12T08:00:00Z")
    private val testKey = "isolated-marketstack-test-key"
    private val payload = """
        {"pagination":{"count":2,"total":2,"offset":0},"data":[
          {"symbol":"MSFT","date":"2026-08-11T00:00:00+0000","open":100,"high":103,"low":99,"close":102,"volume":1000.0},
          {"symbol":"MSFT","date":"2026-08-10T00:00:00+0000","open":99,"high":102,"low":98,"close":100,"volume":900.0}
        ]}
    """.trimIndent()

    @Before fun setUp() { server = MockWebServer(); server.start() }
    @After fun tearDown() { server.shutdown() }
    private fun provider(key: String = testKey) = MarketstackMarketDataProvider(
        key, baseUrl = server.url("/v2").toString(), clock = { now },
    )

    @Test
    fun quoteAndCandlesShareOneRequestAndPreserveDailySourceDates() = runBlocking {
        server.enqueue(MockResponse().setBody(payload))
        val provider = provider()
        coroutineScope {
            val quote = async { provider.getQuote("MSFT") }
            val candles = async { provider.getIntradayCandles("MSFT", 1_440, 129_600) }
            assertEquals("Marketstack EOD", quote.await().provider)
            assertEquals(102.0, quote.await().price, 0.0)
            assertEquals(Instant.parse("2026-08-11T00:00:00Z"), quote.await().timestamp)
            assertEquals(2, candles.await().candles.size)
            assertEquals(1000L, candles.await().candles.last().volume)
        }
        assertEquals(1, server.requestCount)
        val request = server.takeRequest()
        assertEquals("/v2/eod", request.requestUrl?.encodedPath)
        assertEquals(testKey, request.requestUrl?.queryParameter("access_key"))
        assertEquals("1000", request.requestUrl?.queryParameter("limit"))
        assertNotNull(request.requestUrl?.queryParameter("date_from"))
        assertNull(request.getHeader("X-Finnhub-Token"))
    }

    @Test
    fun dailyHistoryFlowsIntoRepositoryAndBackfillWithoutInventedEvents() = runBlocking {
        server.enqueue(MockResponse().setBody(payload))
        val history = temporary.newFile()
        val repository = MarketAnalysisRepository(provider(), history = MarketHistoryStore(history), clock = { now })
        val analysis = repository.analyze("MSFT", Horizon.ONE_DAY)
        assertEquals("Marketstack EOD", analysis.provider)
        assertNull(analysis.news)
        val warning = repository.backfill("MSFT")
        assertTrue(warning.orEmpty().contains("does not collect news"))
        assertEquals(2, history.readLines().size)
        assertTrue(history.readLines().all { it.contains("\"kind\":\"candle\"") && it.contains("\"provider\":\"Marketstack EOD\"") })
        assertEquals(1, server.requestCount)
    }

    @Test
    fun unsupportedHorizonsAndMissingKeysFailBeforeNetworkCalls() = runBlocking {
        try {
            provider().getIntradayCandles("MSFT", 1, 120)
            fail("Intraday must not be synthesized from EOD prices")
        } catch (_: MarketDataException.MarketstackAccess) { }
        try {
            provider("").getQuote("MSFT")
            fail("Expected separate Marketstack key")
        } catch (_: MarketDataException.MarketstackAccess) { }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun errorsNeverEchoCredentialUrlsOrResponseBodies() = runBlocking {
        for ((status, code, fragment) in listOf(
            Triple(401, "", "401"), Triple(403, "", "403"), Triple(429, "", "429"),
            Triple(200, "invalid_access_key", "dashboard"), Triple(200, "function_access_restricted", "plan"),
            Triple(200, "usage_limit_reached", "quota"),
        )) {
            server.enqueue(MockResponse().setResponseCode(status).setBody("""{"error":{"code":"$code","message":"$testKey"}}"""))
            try {
                provider().getQuote("MSFT")
                fail("Expected explicit provider failure")
            } catch (error: MarketDataException) {
                assertTrue(error.message.orEmpty().contains(fragment))
                assertFalse(error.toString().contains(testKey))
                assertFalse(error.toString().contains("access_key="))
            }
        }
    }

    @Test
    fun missingPricesAreExcludedAndCoverageIsVisibleAndSaved() = runBlocking {
        server.enqueue(MockResponse().setBody(payload.replace("\"open\":100", "\"open\":null")))
        val history = temporary.newFile()
        val repository = MarketAnalysisRepository(provider(), history = MarketHistoryStore(history), clock = { now })
        val result = repository.analyze("MSFT", Horizon.ONE_DAY)
        assertTrue(result.warnings.any { it.contains("1 daily records") })
        assertTrue(repository.backfill("MSFT").orEmpty().contains("coverage is partial"))
        assertEquals(1, history.readLines().size)
        assertTrue(history.readText().contains("\"coverageWarning\":\"Marketstack coverage is partial"))
        assertFalse(history.readText().contains("\"open\":null"))
    }

    @Test
    fun partialMalformedAndInvalidDataAreNotConvertedToCleanResults() = runBlocking {
        for ((body, fragment) in listOf(
            payload.replace("\"total\":2", "\"total\":3") to "incomplete",
            payload.replace("\"open\":100", "\"open\":-1") to "OHLC",
            payload.replace("\"close\":", "\"unavailable_close\":") to "no completed",
            payload.replace("\"MSFT\"", "\"OTHER\"") to "different symbol",
            payload.replace("1000.0", "1000.5") to "volume",
            testKey to "response",
        )) {
            server.enqueue(MockResponse().setBody(body))
            try {
                provider().getQuote("MSFT")
                fail("Expected malformed or incomplete data failure")
            } catch (error: MarketDataException) {
                assertTrue("Expected '$fragment' in the redacted provider error.", error.message.orEmpty().contains(fragment))
                assertFalse(error.toString().contains(testKey))
            }
        }
    }

    @Test
    fun doesNotForwardQueryCredentialsToRedirectTargets() = runBlocking {
        val other = MockWebServer()
        other.start()
        try {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/redirect")))
            try {
                provider().getQuote("MSFT")
                fail("Must not follow redirect")
            } catch (_: MarketDataException.MarketstackAccess) { }
            assertNull(other.takeRequest(100, TimeUnit.MILLISECONDS))
        } finally { other.shutdown() }
    }
}
