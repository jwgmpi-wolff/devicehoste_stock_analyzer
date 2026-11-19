package com.wolffentp.stockanalyzer.data

import com.wolffentp.stockanalyzer.domain.Candle
import com.wolffentp.stockanalyzer.domain.CandleSeries
import com.wolffentp.stockanalyzer.domain.NewsSentimentBatch
import com.wolffentp.stockanalyzer.domain.Quote
import com.wolffentp.stockanalyzer.domain.TimestampedSentiment
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request

class FinnhubMarketDataProvider(
    private val apiKey: String,
    client: OkHttpClient = OkHttpClient(),
    private val baseUrl: String = "https://finnhub.io/api/v1",
    private val clock: () -> Instant = Instant::now,
) : MarketDataProvider {
    override val displayName = "Finnhub"
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun getQuote(symbol: String): Quote {
        val quote = request<FinnhubQuoteResponse>("/quote?symbol=${symbol(symbol)}")
        if (!quote.c.isFinite() || quote.c <= 0 || quote.t <= 0)
            throw MarketDataException.InvalidResponse("Finnhub returned no valid timestamped quote for this symbol")
        return Quote(symbol, quote.c, Instant.ofEpochSecond(quote.t), displayName)
    }

    override suspend fun getIntradayCandles(symbol: String, intervalMinutes: Int, rangeMinutes: Int): CandleSeries {
        if (intervalMinutes !in listOf(1, 1_440) || rangeMinutes <= 0)
            throw MarketDataException.InvalidResponse("unsupported Finnhub candle range or interval")
        val now = clock()
        val to = now.epochSecond
        val range = maxOf(rangeMinutes, if (intervalMinutes == 1_440) 180 * 1_440 else 1_440)
        val from = to - range * 60L
        val resolution = if (intervalMinutes == 1_440) "D" else "1"
        val result = request<FinnhubCandleResponse>("/stock/candle?symbol=${symbol(symbol)}&resolution=$resolution&from=$from&to=$to")
        if (result.s == "no_data") throw MarketDataException.FinnhubAccess("Finnhub returned no candle data for this symbol and time range.")
        if (result.s != "ok" || result.t.isEmpty() ||
            listOf(result.o.size, result.h.size, result.l.size, result.c.size, result.v.size).any { it != result.t.size })
            throw MarketDataException.InvalidResponse("Finnhub candle arrays are empty or have mismatched lengths")
        val candles = result.t.mapIndexed { index, timestamp ->
            val candle = Candle(Instant.ofEpochSecond(timestamp), result.o[index], result.h[index], result.l[index], result.c[index], result.v[index])
            if (timestamp <= 0 || !listOf(candle.open, candle.high, candle.low, candle.close).all { it.isFinite() && it > 0 } ||
                candle.low > minOf(candle.open, candle.close) || candle.high < maxOf(candle.open, candle.close) ||
                result.v[index] < 0)
                throw MarketDataException.InvalidResponse("invalid Finnhub OHLCV candle")
            candle
        }
        return CandleSeries(displayName, clock(), intervalMinutes, candles)
    }

    override suspend fun getNewsOrSentiment(symbol: String): NewsSentimentBatch {
        val now = clock()
        val from = now.minusSeconds(7 * 86_400).atZone(ZoneOffset.UTC).toLocalDate()
        val to = now.atZone(ZoneOffset.UTC).toLocalDate()
        val articles = request<List<FinnhubNewsResponse>>("/company-news?symbol=${symbol(symbol)}&from=$from&to=$to")
        val items = articles.mapNotNull { article ->
            if (article.datetime <= 0 || article.headline.isBlank() || article.source.isBlank()) return@mapNotNull null
            TimestampedSentiment(
                score = HeadlineSentimentScorer.score(article.headline), source = article.source,
                publishedAt = Instant.ofEpochSecond(article.datetime), headline = article.headline,
                url = publicUrl(article.url), scoringMethod = "Deterministic headline lexicon",
            )
        }
        return NewsSentimentBatch(displayName, clock(), items)
    }

    private suspend inline fun <reified T> request(path: String): T = withContext(Dispatchers.IO) {
        if (apiKey.isBlank() || apiKey.any(Char::isISOControl))
            throw MarketDataException.FinnhubAccess("Finnhub requires your API key in Settings.")
        val request = Request.Builder().url(baseUrl.trimEnd('/') + path)
            .header("X-Finnhub-Token", apiKey.trim()).header("Accept", "application/json").build()
        try {
            client.newCall(request).execute().use { response ->
                when (response.code) {
                    401 -> throw MarketDataException.FinnhubAccess("Finnhub rejected the API key (401). Check the saved key.")
                    403 -> throw MarketDataException.FinnhubAccess("Finnhub access denied (403). Check your key, plan, and exchange/candle entitlements.")
                    429 -> throw MarketDataException.RateLimited()
                }
                if (!response.isSuccessful)
                    throw MarketDataException.FinnhubAccess("Finnhub returned HTTP ${response.code}. No replacement market values were generated.")
                val body = response.body?.string() ?: throw MarketDataException.InvalidResponse("empty Finnhub body")
                try {
                    val element = json.parseToJsonElement(body)
                    if (element is JsonObject && "error" in element)
                        throw MarketDataException.FinnhubAccess("Finnhub reported a provider error. Check account access and the requested symbol.")
                    json.decodeFromJsonElement(kotlinx.serialization.serializer<T>(), element)
                } catch (_: SerializationException) {
                    throw MarketDataException.InvalidResponse("malformed Finnhub response")
                }
            }
        } catch (_: IOException) {
            throw MarketDataException.NoInternet()
        }
    }

    private fun symbol(value: String): String {
        if (!value.matches(Regex("^[A-Z0-9.-]{1,10}$"))) throw MarketDataException.UnsupportedSymbol()
        return value
    }

    private fun publicUrl(value: String?): String? {
        val uri = try { value?.let(::URI) } catch (_: URISyntaxException) { return null }
        return uri?.takeIf { it.scheme == "https" && it.userInfo == null && it.host != null }?.let {
            URI(it.scheme, it.authority, it.path, null, null).toString()
        }
    }
}

@Serializable
private data class FinnhubQuoteResponse(val c: Double, val t: Long)

@Serializable
private data class FinnhubCandleResponse(
    val s: String,
    val t: List<Long> = emptyList(),
    val o: List<Double> = emptyList(),
    val h: List<Double> = emptyList(),
    val l: List<Double> = emptyList(),
    val c: List<Double> = emptyList(),
    val v: List<Long> = emptyList(),
)

@Serializable
private data class FinnhubNewsResponse(
    val datetime: Long = 0,
    val headline: String = "",
    val source: String = "",
    val url: String? = null,
)
