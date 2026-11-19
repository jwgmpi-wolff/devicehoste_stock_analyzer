package com.wolffentp.stockanalyzer.data

import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.wolffentp.stockanalyzer.domain.Horizon

class FinnhubMarketDataProviderTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var server: MockWebServer
    private val now = Instant.parse("2026-01-02T15:00:00Z")
    private val timestamp = now.minusSeconds(120).epochSecond
    private val testKey = "isolated-test-key"

    @Before fun setUp() { server = MockWebServer(); server.start() }
    @After fun tearDown() { server.shutdown() }

    private fun provider(key: String = testKey) = FinnhubMarketDataProvider(
        apiKey = key, baseUrl = server.url("/api/v1").toString(), clock = { now },
    )

    @Test
    fun usesTokenHeaderAndDecodesQuoteCandlesAndEvents() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"c":101.0,"t":$timestamp}"""))
        server.enqueue(MockResponse().setBody("""{"s":"ok","t":[$timestamp],"o":[100],"h":[102],"l":[99],"c":[101],"v":[1000]}"""))
        server.enqueue(MockResponse().setBody("""[{"datetime":$timestamp,"headline":"Test growth event","source":"Fixture","url":"https://example.com/event?tracking=value"}]"""))
        val source = provider()
        val quote = source.getQuote("MSFT")
        val candles = source.getIntradayCandles("MSFT", 1_440, 129_600)
        val news = source.getNewsOrSentiment("MSFT")
        assertEquals("Finnhub", quote.provider)
        assertEquals(101.0, quote.price, 0.0)
        assertNull(quote.overnightPrice)
        assertEquals(1_440, candles.intervalMinutes)
        assertEquals(1000L, candles.candles.single().volume)
        assertEquals("Finnhub", news.provider)
        assertEquals(Instant.ofEpochSecond(timestamp), news.items.single().publishedAt)
        assertEquals("https://example.com/event", news.items.single().url)
        assertEquals("Deterministic headline lexicon", news.items.single().scoringMethod)
        repeat(3) { index ->
            val request = server.takeRequest()
            assertEquals(testKey, request.getHeader("X-Finnhub-Token"))
            assertFalse(request.path.orEmpty().contains(testKey))
            assertNull(request.requestUrl?.queryParameter("token"))
            if (index == 1) assertEquals("D", request.requestUrl?.queryParameter("resolution"))
        }
    }

    @Test
    fun explicitPlanDenialsRateLimitsAndProviderErrorsDoNotLeakKeys() = runBlocking {
        for ((status, message) in listOf(401 to "401", 403 to "entitlements", 429 to "rate limit")) {
            server.enqueue(MockResponse().setResponseCode(status).setBody(testKey))
            try {
                provider().getQuote("MSFT")
                fail("Expected provider failure")
            } catch (error: MarketDataException) {
                assertTrue(error.message.orEmpty().contains(message, ignoreCase = true))
                assertFalse(error.toString().contains(testKey))
            }
        }
        server.enqueue(MockResponse().setBody("""{"error":"$testKey"}"""))
        try {
            provider().getQuote("MSFT")
            fail("Expected explicit provider error")
        } catch (error: MarketDataException) {
            assertFalse(error.toString().contains(testKey))
        }
    }

    @Test
    fun rejectsMissingKeysAndDoesNotForwardCredentialsOnRedirect() = runBlocking {
        try {
            provider("").getQuote("MSFT")
            fail("Expected configuration failure")
        } catch (_: MarketDataException.FinnhubAccess) { }
        assertEquals(0, server.requestCount)
        val other = MockWebServer()
        other.start()
        try {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/redirect")))
            try {
                provider().getQuote("MSFT")
                fail("Redirect must not be followed")
            } catch (_: MarketDataException.FinnhubAccess) { }
            assertNull(other.takeRequest(100, TimeUnit.MILLISECONDS))
        } finally { other.shutdown() }
    }

    @Test
    fun distinguishesEmptyDataFromMalformedCandles() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"s":"no_data"}"""))
        try {
            provider().getIntradayCandles("MSFT", 1, 120)
            fail("Expected unavailable data")
        } catch (error: MarketDataException.FinnhubAccess) {
            assertTrue(error.message.orEmpty().contains("no candle data"))
        }
        server.enqueue(MockResponse().setBody("""{"s":"ok","t":[$timestamp],"o":[],"h":[],"l":[],"c":[],"v":[]}"""))
        try {
            provider().getIntradayCandles("MSFT", 1, 120)
            fail("Expected invalid array error")
        } catch (_: MarketDataException.InvalidResponse) { }
    }

    @Test
    fun selectedFinnhubEvidencePersistsThroughRepositoryAndBackfill() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(when {
                request.path.orEmpty().contains("/stock/candle") ->
                    """{"s":"ok","t":[$timestamp],"o":[100],"h":[102],"l":[99],"c":[101],"v":[1000]}"""
                request.path.orEmpty().contains("/company-news") ->
                    """[{"datetime":$timestamp,"headline":"Test event","source":"Fixture"}]"""
                else -> """{"c":101.0,"t":$timestamp}"""
            })
        }
        val historyFile = temporary.newFile()
        val repository = MarketAnalysisRepository(provider(), history = MarketHistoryStore(historyFile), clock = { now })
        val result = repository.analyze("MSFT", Horizon.TEN)
        assertEquals("Finnhub", result.provider)
        repository.backfill("MSFT")
        assertTrue(historyFile.readLines().all { it.contains("\"provider\":\"Finnhub\"") })
        assertTrue(historyFile.readLines().any { it.contains("\"kind\":\"event\"") })
        assertTrue(historyFile.readLines().any { it.contains("\"kind\":\"candle\"") })
    }
}
