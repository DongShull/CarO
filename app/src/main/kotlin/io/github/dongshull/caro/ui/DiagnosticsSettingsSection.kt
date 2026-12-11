package io.github.dongshull.caro.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import io.github.dongshull.caro.R

@Composable
internal fun DiagnosticsSettingsSection() {
    SettingsGroup(stringResource(R.string.settings_group_diagnostics)) {
        LastBootDiagnosticRow()
        AacFallbackDiagnostics()
    }
}
