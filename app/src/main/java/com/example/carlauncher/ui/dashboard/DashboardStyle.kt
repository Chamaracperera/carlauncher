package com.example.carlauncher.ui.dashboard

import com.example.carlauncher.core.LauncherState
import com.example.carlauncher.map.Telemetry
import com.example.carlauncher.media.MediaState
import com.example.carlauncher.radio.RadioState
import com.example.carlauncher.ui.theme.CarTheme
import com.example.carlauncher.weather.WeatherState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector

/** One dashboard theme: its own layout and background. */
interface DashboardStyle {
    /** Saved in SharedPreferences. Keep this ID stable between releases. */
    val id: String
    val label: String
    val description: String
    val icon: ImageVector

    /** Full-frame background for this style. */
    fun background(theme: CarTheme): Modifier

    /** Dashboard content for this style. */
    @Composable
    fun Content(theme: CarTheme, env: DashboardEnv)
}

/** Shared state and callbacks available to every dashboard style. */
@Stable
class DashboardEnv(
    val state: LauncherState,
    val telemetry: Telemetry,
    val media: MediaState,
    val radio: RadioState,
    val onRadio: () -> Unit,
    val onRadioLong: () -> Unit,
    val onRadioSetup: () -> Unit,
    val onApps: () -> Unit,
    val onSettings: () -> Unit
) {
    /** Drawing state from the calibrated vehicle signal (or a temporary image-only test).
     * UNKNOWN input is drawn unlit; see VehicleLightsController.reading for real signal status.
     * Never derive this flag from LauncherState.night or the dashboard theme name.
     */
    var vehicleLightsOn by mutableStateOf(false)

    var weather by mutableStateOf<WeatherState>(WeatherState.Loading)
}

object DashboardStyles {
    /** First style is the fallback for an unknown saved ID. */
    val all: List<DashboardStyle> = listOf(DefaultStyle, CockpitStyle, AuroraStyle)

    fun byId(id: String): DashboardStyle = all.firstOrNull { it.id == id } ?: all.first()
}
