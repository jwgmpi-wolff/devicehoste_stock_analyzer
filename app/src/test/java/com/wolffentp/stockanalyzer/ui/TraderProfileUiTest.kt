package com.wolffentp.stockanalyzer.ui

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
import com.wolffentp.stockanalyzer.data.DataStoreModelSettingsStore
import com.wolffentp.stockanalyzer.data.ModelSettings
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
        }
    }
}
