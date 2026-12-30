package com.wolffentp.stockanalyzer.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun DashboardLayout(
    tableMode: Boolean,
    onTableModeChange: (Boolean) -> Unit,
    onShowTradingHours: () -> Unit,
    onImportFidelity: () -> Unit,
    importStatus: String?,
    modifier: Modifier = Modifier,
    controls: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val imeHeight = with(LocalDensity.current) { WindowInsets.ime.getBottom(this).toDp() }
        val windowHeight = maxHeight + imeHeight
        val compact = maxWidth > windowHeight || windowHeight < 480.dp
        var compactExpanded by rememberSaveable { mutableStateOf(false) }
        var portraitExpanded by rememberSaveable { mutableStateOf(true) }
        val expanded = if (compact) compactExpanded else portraitExpanded
        Column(Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = {
                    if (compact) compactExpanded = !expanded else portraitExpanded = !expanded
                }) { Text(if (expanded) "Hide controls" else "Show controls") }
                TextButton(onClick = onImportFidelity) { Text("Import Fidelity") }
                FilterChip(selected = !tableMode, onClick = { onTableModeChange(false) }, label = { Text("Cards") })
                FilterChip(selected = tableMode, onClick = { onTableModeChange(true) }, label = { Text("Table") })
                TextButton(onClick = onShowTradingHours) { Text("23/5 hours & risks") }
            }
            importStatus?.let { Text(it, color = Color(0xFF52625E), fontSize = 13.sp) }
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val controlsHeight = maxHeight * 0.4f
                Column(Modifier.fillMaxSize()) {
                    if (expanded) {
                        Column(
                            Modifier.fillMaxWidth().heightIn(max = controlsHeight)
                                .verticalScroll(rememberScrollState()).testTag("dashboard-controls"),
                        ) { controls() }
                        Spacer(Modifier.height(8.dp))
                    }
                    Box(Modifier.fillMaxWidth().weight(1f).testTag("dashboard-content")) { content() }
                }
            }
        }
    }
}
