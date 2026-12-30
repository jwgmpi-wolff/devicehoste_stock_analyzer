package com.wolffentp.stockanalyzer.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1000dp-h1000dp")
// Layout tests do not need Conscrypt's native TLS provider, which is unavailable on Windows ARM64.
@ConscryptMode(ConscryptMode.Mode.OFF)
class DashboardLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun landscapeControlsCollapseAndScrollWithoutDisplacingTableOrCards() {
        render(mutableStateOf(DpSize(720.dp, 360.dp)))
        compose.onNodeWithTag("dashboard-controls").assertDoesNotExist()
        assertContentFraction(0.8f)
        compose.onNodeWithText("Table").performClick()
        compose.onNodeWithText("Table view").assertIsDisplayed()
        compose.onNodeWithText("Show controls").performClick()
        assertContentFraction(0.45f)
        compose.onNodeWithText("Control 23").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("test-rows").performScrollToIndex(100)
        compose.onNodeWithText("Row 99").assertIsDisplayed()
        compose.onNodeWithText("Hide controls").performClick()
        assertContentFraction(0.8f)
        compose.onNodeWithText("Cards").performClick()
        compose.onNodeWithTag("test-rows").performScrollToIndex(0)
        compose.onNodeWithText("Cards view").assertIsDisplayed()
    }

    @Test
    fun portraitControlsAreBoundedAndEveryControlRemainsReachable() {
        render(mutableStateOf(DpSize(360.dp, 700.dp)))
        compose.onNodeWithText("Hide controls").assertIsDisplayed()
        assertContentFraction(0.45f)
        val controls = compose.onNodeWithTag("dashboard-controls").fetchSemanticsNode().boundsInRoot
        val root = compose.onNodeWithTag("dashboard-root").fetchSemanticsNode().boundsInRoot
        assertTrue("Expanded controls must occupy no more than 40% of the dashboard.", controls.height <= root.height * 0.4f)
        compose.onNodeWithText("Control 23").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Hide controls").performClick()
        assertContentFraction(0.8f)
    }

    @Test
    fun resizingAndRecreationPreserveIndependentOrientationChoicesAndViewSelection() {
        val size = mutableStateOf(DpSize(360.dp, 700.dp))
        val restoration = StateRestorationTester(compose)
        render(size, restoration)
        compose.onNodeWithText("Table").performClick()
        compose.runOnIdle { size.value = DpSize(720.dp, 360.dp) }
        compose.onNodeWithTag("dashboard-controls").assertDoesNotExist()
        compose.onNodeWithText("Table view").assertIsDisplayed()
        compose.onNodeWithText("Show controls").performClick()
        compose.runOnIdle { size.value = DpSize(360.dp, 700.dp) }
        compose.onNodeWithText("Hide controls").performClick()
        compose.runOnIdle { size.value = DpSize(720.dp, 360.dp) }
        compose.onNodeWithText("Hide controls").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Hide controls").assertIsDisplayed()
        compose.onNodeWithText("Table view").assertIsDisplayed()
        assertContentFraction(0.45f)
    }

    @Test
    fun shortPortraitWindowAlsoDefaultsToCollapsedControls() {
        render(mutableStateOf(DpSize(360.dp, 400.dp)))
        compose.onNodeWithTag("dashboard-controls").assertDoesNotExist()
        compose.onNodeWithText("Cards view").assertIsDisplayed()
        assertContentFraction(0.8f)
    }

    @Test
    fun fidelityImportAndStatusRemainVisibleWhenControlsAreCollapsed() {
        var imports = 0
        render(mutableStateOf(DpSize(320.dp, 400.dp)), importStatus = "Import complete", onImportFidelity = { imports++ })
        compose.onNodeWithTag("dashboard-controls").assertDoesNotExist()
        compose.onNodeWithText("Import Fidelity").assertIsDisplayed().performClick()
        compose.onNodeWithText("Import complete").assertIsDisplayed()
        compose.onNodeWithText("Show controls").performClick()
        compose.onNodeWithText("Import Fidelity").assertIsDisplayed()
        compose.onNodeWithText("Import complete").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, imports) }
    }

    private fun render(
        size: MutableState<DpSize>,
        restoration: StateRestorationTester? = null,
        importStatus: String? = null,
        onImportFidelity: () -> Unit = {},
    ) {
        val content: @androidx.compose.runtime.Composable () -> Unit = {
            var tableMode by rememberSaveable { mutableStateOf(false) }
            MaterialTheme {
                DashboardLayout(
                    tableMode = tableMode,
                    onTableModeChange = { tableMode = it },
                    onShowTradingHours = {},
                    onImportFidelity = onImportFidelity,
                    importStatus = importStatus,
                    modifier = Modifier.requiredSize(size.value.width, size.value.height).testTag("dashboard-root"),
                    controls = {
                        Column { repeat(24) { Text("Control $it", Modifier.height(48.dp)) } }
                    },
                ) {
                    LazyColumn(Modifier.fillMaxSize().testTag("test-rows")) {
                        item { Text(if (tableMode) "Table view" else "Cards view", Modifier.height(48.dp)) }
                        items(100) { Text("Row $it", Modifier.height(48.dp)) }
                    }
                }
            }
        }
        if (restoration == null) compose.setContent(content) else restoration.setContent(content)
    }

    private fun assertContentFraction(minimum: Float) {
        val root = compose.onNodeWithTag("dashboard-root").fetchSemanticsNode().boundsInRoot
        val content = compose.onNodeWithTag("dashboard-content").fetchSemanticsNode().boundsInRoot
        assertTrue("Content must retain at least ${minimum * 100}% of the dashboard height.", content.height >= root.height * minimum)
        assertTrue("Content must stay within the available viewport.", content.bottom <= root.bottom)
    }
}
