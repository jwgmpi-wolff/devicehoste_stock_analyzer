package com.wolffentp.stockanalyzer.data

import com.wolffentp.stockanalyzer.domain.Candle
import com.wolffentp.stockanalyzer.domain.CandleSeries
import com.wolffentp.stockanalyzer.domain.NewsSentimentBatch
import com.wolffentp.stockanalyzer.domain.Quote
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl

class MarketstackMarketDataProvider(
    private val apiKey: String,
    client: OkHttpClient = OkHttpClient(),
    private val baseUrl: String = "https://api.marketstack.com/v2",
    private val clock: () -> Instant = Instant::now,
) : MarketDataProvider {
    override val displayName = "Marketstack EOD"
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()
    private var cached: Pair<String, CandleSeries>? = null

    override suspend fun getQuote(symbol: String): Quote {
        val latest = dailySeries(symbol).candles.last()
        return Quote(symbol, latest.close, latest.timestamp, displayName)
    }

    override suspend fun getIntradayCandles(symbol: String, intervalMinutes: Int, rangeMinutes: Int): CandleSeries {
        if (intervalMinutes != 1_440 || rangeMinutes <= 0)
            throw MarketDataException.MarketstackAccess("Marketstack EOD supports 1/5/10-day horizons, not intraday predictions.")
        return dailySeries(symbol)
    }

    override suspend fun getNewsOrSentiment(symbol: String): NewsSentimentBatch =
        throw MarketDataException.MarketstackAccess("Marketstack EOD prices are not live quotes. This adapter does not collect news/events; import sourced events separately.")

    private suspend fun dailySeries(symbol: String): CandleSeries = mutex.withLock {
        cached?.takeIf { it.first == symbol && Duration.between(it.second.retrievedAt, clock()).seconds in 0..60 }
            ?.let { return@withLock it.second }
        val series = fetchDaily(symbol)
        cached = symbol to series
        series
    }

    private suspend fun fetchDaily(symbol: String): CandleSeries = withContext(Dispatchers.IO) {
        if (!symbol.matches(Regex("^[A-Z0-9.-]{1,10}$"))) throw MarketDataException.UnsupportedSymbol()
        if (apiKey.isBlank() || apiKey.any(Char::isISOControl))
            throw MarketDataException.MarketstackAccess("Marketstack requires its own access key, not a Finnhub key.")
        val now = clock()
        val from = now.atZone(ZoneOffset.UTC).toLocalDate().minusDays(180)
        val providerSymbol = symbol.replace('.', '-')
        val url = (baseUrl.trimEnd('/') + "/eod").toHttpUrl().newBuilder()
            .addQueryParameter("symbols", providerSymbol).addQueryParameter("date_from", from.toString())
            .addQueryParameter("date_to", now.atZone(ZoneOffset.UTC).toLocalDate().toString())
            .addQueryParameter("sort", "ASC").addQueryParameter("limit", "1000")
            .addQueryParameter("access_key", apiKey.trim()).build()
        val request = Request.Builder().url(url).header("Accept", "application/json").build()
        val payload = try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw MarketDataException.MarketstackAccess(errorMessage(response.code, null))
                val body = response.body?.string() ?: throw MarketDataException.InvalidResponse("empty Marketstack response")
                try {
                    val root = json.parseToJsonElement(body)
                    if (root !is JsonObject) throw MarketDataException.InvalidResponse("invalid Marketstack response shape")
                    if ("error" in root) {
                        val code = ((root["error"] as? JsonObject)?.get("code") as? JsonPrimitive)?.content
                        throw MarketDataException.MarketstackAccess(errorMessage(response.code, code))
                    }
                    json.decodeFromJsonElement(MarketstackResponse.serializer(), root)
                } catch (_: SerializationException) {
                    throw MarketDataException.InvalidResponse("malformed Marketstack response; response details are redacted")
                }
            }
        } catch (_: IOException) {
            throw MarketDataException.MarketstackAccess("Marketstack could not be reached. Request details are redacted.")
        }
        val page = payload.pagination
        if (page.count != payload.data.size || page.offset != 0 || page.total < page.count)
            throw MarketDataException.InvalidResponse("invalid Marketstack pagination")
        if (page.total > page.count)
            throw MarketDataException.InvalidResponse("incomplete Marketstack paginated history; no partial dataset was substituted")
        val collectedAt = clock()
        var missingPrices = 0
        val candles = payload.data.mapNotNull { row ->
            if (!row.symbol.equals(providerSymbol, ignoreCase = true))
                throw MarketDataException.InvalidResponse("Marketstack returned a different symbol")
            val date = row.date.replace(Regex("([+-]\\d{2})(\\d{2})$"), "$1:$2")
            val timestamp = try { Instant.parse(date) } catch (_: java.time.format.DateTimeParseException) {
                throw MarketDataException.InvalidResponse("invalid Marketstack source timestamp")
            }
            if (timestamp < from.atStartOfDay(ZoneOffset.UTC).toInstant() || timestamp.plusSeconds(86_400) > collectedAt)
                return@mapNotNull null
            val prices = listOf(row.open, row.high, row.low, row.close)
            if (prices.any { it == null }) {
                missingPrices++
                return@mapNotNull null
            }
            if (prices.any { it != null && (!it.isFinite() || it <= 0) })
                throw MarketDataException.InvalidResponse("unavailable or invalid Marketstack OHLC prices")
            val open = row.open ?: throw MarketDataException.InvalidResponse("missing Marketstack open")
            val high = row.high ?: throw MarketDataException.InvalidResponse("missing Marketstack high")
            val low = row.low ?: throw MarketDataException.InvalidResponse("missing Marketstack low")
            val close = row.close ?: throw MarketDataException.InvalidResponse("missing Marketstack close")
            if (low > minOf(open, close) || high < maxOf(open, close))
                throw MarketDataException.InvalidResponse("invalid Marketstack OHLC bounds")
            val volume = row.volume?.takeUnless { it == JsonNull }?.let {
                try {
                    if (it.isString) throw NumberFormatException()
                    it.content.toBigDecimal().longValueExact().also { value -> if (value < 0) throw NumberFormatException() }
                } catch (_: NumberFormatException) {
                    throw MarketDataException.InvalidResponse("invalid Marketstack volume")
                } catch (_: ArithmeticException) {
                    throw MarketDataException.InvalidResponse("invalid Marketstack volume")
                }
            }
            Candle(timestamp, open, high, low, close, volume)
        }.sortedBy { it.timestamp }
        if (candles.isEmpty()) throw MarketDataException.MarketstackAccess("Marketstack returned no completed daily prices for this symbol and range.")
        if (candles.map { it.timestamp }.distinct().size != candles.size)
            throw MarketDataException.InvalidResponse("ambiguous duplicate Marketstack daily prices")
        CandleSeries(displayName, collectedAt, 1_440, candles, dataWarning = if (missingPrices == 0) null else
            "Marketstack coverage is partial: $missingPrices daily records with missing OHLC prices were excluded. No missing prices were filled; horizons use complete observed bars.")
    }

    private fun errorMessage(status: Int, code: String?): String = when (code) {
        "invalid_access_key", "missing_access_key", "inactive_user" ->
            "Marketstack rejected the access key. Use an active key from the Marketstack dashboard, not Finnhub."
        "function_access_restricted", "https_access_restricted" ->
            "Marketstack denied this endpoint for the account plan. Check subscription and EOD access; HTTPS is required."
        "usage_limit_reached", "rate_limit_reached" ->
            "Marketstack quota or rate limit reached. Keep automatic refresh off and check dashboard usage."
        else -> when (status) {
            401 -> "Marketstack rejected the access key (401). Check the Marketstack dashboard."
            403 -> "Marketstack access denied (403). Check your key, plan, and endpoint permissions."
            429 -> "Marketstack quota or rate limit reached (429). Check dashboard usage."
            else -> "Marketstack returned a provider error (HTTP $status). Request and response details are redacted."
        }
    }
}

@Serializable
private data class MarketstackResponse(val pagination: MarketstackPagination, val data: List<MarketstackBar>)

@Serializable
private data class MarketstackPagination(val count: Int, val total: Int, val offset: Int)

@Serializable
private data class MarketstackBar(
    val symbol: String,
    val date: String,
    val open: Double? = null,
    val high: Double? = null,
    val low: Double? = null,
    val close: Double? = null,
    val volume: JsonPrimitive? = null,
)
