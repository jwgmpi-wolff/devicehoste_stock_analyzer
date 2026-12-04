package com.wolffentp.stockanalyzer.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.wolffentp.stockanalyzer.domain.TraderProfile

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TraderProfileSelector(profile: TraderProfile, onChange: (TraderProfile) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = !expanded }) {
        OutlinedTextField(
            value = profile.label,
            onValueChange = {},
            readOnly = true,
            label = { Text("Trader type") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor(),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            TraderProfile.entries.forEach { option ->
                DropdownMenuItem(text = { Text(option.label) }, onClick = {
                    onChange(option)
                    expanded = false
                })
            }
        }
    }
}
