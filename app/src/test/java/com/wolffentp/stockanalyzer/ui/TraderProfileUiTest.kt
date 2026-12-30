package com.wolffentp.stockanalyzer.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wolffentp.stockanalyzer.data.DataStoreModelSettingsStore
import com.wolffentp.stockanalyzer.data.ModelSettings
import com.wolffentp.stockanalyzer.data.ModelReview
import com.wolffentp.stockanalyzer.domain.Recommendation
import com.wolffentp.stockanalyzer.domain.Candle
import com.wolffentp.stockanalyzer.domain.Horizon
import com.wolffentp.stockanalyzer.domain.MarketSnapshot
import com.wolffentp.stockanalyzer.domain.Quote
import com.wolffentp.stockanalyzer.domain.ProjectedPriceRange
import com.wolffentp.stockanalyzer.domain.StockMovementAnalyzer
import java.time.Instant
import com.wolffentp.stockanalyzer.domain.TraderProfile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1000dp-h1000dp")
@ConscryptMode(ConscryptMode.Mode.OFF)
class TraderProfileUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun predictionColumnsUseExistingScoreAndRangeAndLabelSavedEstimates() {
        val at = Instant.parse("2026-08-11T15:00:00Z")
        val candles = (0 until 30).map { index ->
            val close = 100.0 + index
            Candle(at.minusSeconds((30L - index) * 60), close, close + 1, close - 1, close, 1000)
        }
        val result = StockMovementAnalyzer().analyze(
            MarketSnapshot("TEST", "Fixture", at, 1, Quote("TEST", 129.0, at, "Fixture"), candles),
            Horizon.TEN, at,
        ).copy(confidence = 42, projectedPriceRange = ProjectedPriceRange(90.0, 110.0))
        assertEquals("42%", predictionScoreText(result))
        assertEquals("$100.00 (10m)", priceTargetText(result))
        val saved = result.copy(historicalAsOf = at)
        assertEquals("42% (saved)", predictionScoreText(saved))
        assertEquals("$100.00 (10m, saved)", priceTargetText(saved))
        assertEquals("Unavailable", priceTargetText(result.copy(projectedPriceRange = null)))
        val unavailable = result.copy(recommendation = Recommendation.UNAVAILABLE)
        assertEquals("Unavailable", predictionScoreText(unavailable))
        assertEquals("Unavailable", priceTargetText(unavailable))
        assertEquals("Unavailable", predictionScoreText(null))
        assertEquals("Unavailable", priceTargetText(null))

        compose.setContent {
            MaterialTheme {
                StockTable(listOf(StockRowState("TEST", analysis = saved)), TraderProfile.DAY_TRADER, onSelect = {})
            }
        }
        compose.onNodeWithText("Prediction score").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("42% (saved)").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Est. price target").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("$100.00 (10m, saved)").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun everyTraderTypeCanBeSelectedAndSurvivesRecreation() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            var profile by rememberSaveable { mutableStateOf(TraderProfile.DAY_TRADER) }
            MaterialTheme { TraderProfileSelector(profile, onChange = { profile = it }) }
        }
        var current = TraderProfile.DAY_TRADER
        for (profile in listOf(TraderProfile.LONG_TERM, TraderProfile.NEAR_RETIREMENT, TraderProfile.DAY_TRADER)) {
            compose.onNodeWithText(current.label).performClick()
            compose.onNodeWithText(profile.label).performClick()
            compose.onNodeWithText(profile.label).assertIsDisplayed()
            restoration.emulateSavedInstanceStateRestore()
            compose.onNodeWithText(profile.label).assertIsDisplayed()
            current = profile
        }
    }

    @Test
    fun legacySettingsDefaultToDayTraderAndEveryProfilePersists() {
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val store = DataStoreModelSettingsStore(context)
            assertEquals(TraderProfile.DAY_TRADER, store.settings.first().traderProfile)
            for (profile in TraderProfile.entries) {
                val settings = ModelSettings(model = "isolated-fixture", traderProfile = profile)
                store.save(settings)
                assertEquals(settings, DataStoreModelSettingsStore(context).settings.first())
            }

            @Test
            fun expandedModelGuidanceShowsGeneratedTextAndRejectsAnOldProfile() {
                val profile = mutableStateOf(TraderProfile.NEAR_RETIREMENT)
                val guidance = "Review drawdown risk and confirm the daily trend before considering action."
                val row = StockRowState("TEST", modelReview = ModelReview(Recommendation.HOLD, 95.0, 105.0, "Fixture.",
                    "isolated-fixture", TraderProfile.NEAR_RETIREMENT, guidance))
                compose.setContent { MaterialTheme { ModelGuidanceSection(row, profile.value) } }
                compose.onNodeWithText("Model guidance · Near-retirement investor").assertIsDisplayed()
                compose.onNodeWithText(guidance, substring = true).assertIsDisplayed()
                compose.runOnIdle { profile.value = TraderProfile.DAY_TRADER }
                compose.onNodeWithText(guidance, substring = true).assertDoesNotExist()
                compose.onNodeWithText("Refresh for Day trader.", substring = true).assertIsDisplayed()
            }

            @Test
            fun historicalTableAdviceOpensDetailsWithSelectedProfileModelGuidance() {
                val at = Instant.parse("2025-01-02T15:00:00Z")
                val candles = (0 until 30).map { index ->
                    Candle(at.minusSeconds((30L - index) * 60), 100.0 + index, 101.0 + index, 99.0 + index, 100.0 + index, 1000)
                }
                val analysis = StockMovementAnalyzer().analyze(
                    MarketSnapshot("TEST", "Isolated fixture", at, 1, Quote("TEST", 129.0, at, "Isolated fixture"), candles), Horizon.TEN, at)
                    .copy(historicalAsOf = at)
                val guidance = "Day trader: this saved-price scenario requires fresh-price confirmation."
                val row = StockRowState("TEST", analysis = analysis, modelReview = ModelReview(Recommendation.HOLD, 120.0, 135.0,
                    "Fixture.", "isolated-fixture", TraderProfile.DAY_TRADER, guidance))
                compose.setContent {
                    var selected by rememberSaveable { mutableStateOf(false) }
                    MaterialTheme {
                        if (selected) AnalysisDetail(row, TraderProfile.DAY_TRADER, false, onRefresh = {}, onBack = { selected = false })
                        else Box(Modifier.horizontalScroll(rememberScrollState())) {
                            StockTable(listOf(row), TraderProfile.DAY_TRADER, onSelect = { selected = true }, modifier = Modifier.width(2200.dp))
                        }
                    }
                }
                compose.onNodeWithText("HISTORICAL BUY").performScrollTo().assertIsDisplayed().performClick()
                compose.onNodeWithText("Model guidance · Day trader").assertIsDisplayed()
                compose.onNodeWithText(guidance, substring = true).assertIsDisplayed()
            }
        }
    }
}
