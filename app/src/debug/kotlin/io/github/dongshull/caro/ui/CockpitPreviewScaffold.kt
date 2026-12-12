package io.github.dongshull.caro.ui

import androidx.compose.runtime.Composable
import io.github.dongshull.caro.IdentityLoader
import io.github.dongshull.caro.connection.ConnectionUiState
import io.github.dongshull.caro.core.common.identity.AuthServiceIdentity
import io.github.dongshull.caro.core.common.identity.HostIdentity
import io.github.dongshull.caro.core.common.identity.IdentityAssets
import io.github.dongshull.caro.core.common.identity.NearbyKeyMaterial
import io.github.dongshull.caro.wireless.WirelessUiState

// UI fixture only. HomePreview supplies inert actions and never passes this to a backend.
private val previewIdentity = IdentityLoader.Result.Loaded(
    IdentityAssets(
        host = HostIdentity("000000", "00", "CarO", "CarO Preview"),
        nearbyKeys = NearbyKeyMaterial(ByteArray(5), ByteArray(5), ByteArray(5)),
        authService = AuthServiceIdentity("io.github.dongshull.caro.preview", "preview"),
        authEnvelopeVersion = "preview",
    ),
)

/**
 * Shared wrapper for the cockpit previews.
 * Kept free of @Preview so that each preview file renders exactly one page in the Preview panel.
 */
@Composable
internal fun HomePreview(
    wireless: WirelessUiState = WirelessUiState(),
    wired: ConnectionUiState = ConnectionUiState(),
    plugged: Boolean = false,
) {
    CaroTheme {
        HomeScreen(
            wired = wired,
            wireless = wireless,
            identity = previewIdentity,
            actions = HomeActions({}, {}, {}, {}, {}, phonePlugged = { plugged }),
            wirelessActions = WirelessActions({}, {}, {}, {}, {}, {}, {}),
            onShowProjection = {},
            onOpenSettings = {},
        )
    }
}
