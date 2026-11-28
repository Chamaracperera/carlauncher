package com.example.carlauncher

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import android.media.AudioManager
import android.media.ToneGenerator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.CompositingStrategy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import androidx.core.content.edit
import kotlinx.coroutines.delay

/* ---------------- STATE ---------------- */

@Stable
class LauncherState(val prefs: SharedPreferences) {
    var carId by mutableStateOf(prefs.getString("car", "orange") ?: "orange"); private set
    var ownerName by mutableStateOf(prefs.getString("owner_name", "Demo") ?: "Demo"); private set
    var night by mutableStateOf(prefs.getBoolean("night", true)); private set
    var styleId by mutableStateOf(prefs.getString("style", "demo") ?: "demo"); private set
    var animating by mutableStateOf(prefs.getBoolean("animating", true)); private set

    var showSettings by mutableStateOf(false); private set
    var showApps by mutableStateOf(false); private set
    var pickRadio by mutableStateOf(false); private set

    fun toggleNight() { night = !night; prefs.edit { putBoolean("night", night) } }
    fun toggleAnimating() { animating = !animating; prefs.edit { putBoolean("animating", animating) } }
    fun setCar(id: String) { carId = id; prefs.edit { putString("car", id) } }
    fun setStyle(id: String) { styleId = id; prefs.edit { putString("style", id) } }
    fun updateOwnerName(name: String) { ownerName = name; prefs.edit { putString("owner_name", name) } }
    fun saveRadioPackage(pkg: String) { prefs.edit { putString("radio_pkg", pkg) } }

    fun toggleSettings() { showSettings = !showSettings }
    fun closeSettings() { showSettings = false }
    fun openApps(pickRadio: Boolean = false) { this.pickRadio = pickRadio; showApps = true }
    fun closeOverlays() { showApps = false; showSettings = false; pickRadio = false }
}

@Composable
fun rememberLauncherState(): LauncherState {
    val ctx = LocalContext.current
    return remember { LauncherState(ctx.getSharedPreferences("launcher", Context.MODE_PRIVATE)) }
}

/* ---------------- HOST ---------------- */

private val FrameShape = RoundedCornerShape(28.dp)

@Composable
fun LauncherApp() {
    val ctx = LocalContext.current
    val state = rememberLauncherState()
    var showBoot by remember { mutableStateOf(!BootState.played) }

    val style = DashboardStyles.byId(state.styleId)
    val theme = remember(state.carId, state.night) {
        buildTheme(CarColors.firstOrNull { it.id == state.carId } ?: CarColors.first(), state.night)
    }
    // Background modifier is rebuilt only when the style or colours change.
    val background = remember(style, theme) { style.background(theme) }

    val telemetry = remember { Telemetry(ctx) }
    val media = remember { MediaState(ctx) }
    val env = remember {
        DashboardEnv(
            state = state,
            telemetry = telemetry,
            media = media,
            onRadio = {
                if (!launchRadio(ctx, state.prefs)) {
                    Toast.makeText(ctx, "Radio app not found. Please choose it from the list.", Toast.LENGTH_LONG).show()
                    state.openApps(pickRadio = true)
                }
            },
            onRadioLong = { state.openApps(pickRadio = true) },
            onApps = { state.openApps() },
            onSettings = state::toggleSettings
        )
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) telemetry.start() }

    LaunchedEffect(Unit) {
        permLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
        media.start()
    }
    DisposableEffect(Unit) { onDispose { telemetry.stop(); media.stop() } }
    LaunchedEffect(Unit) {
        while (true) { media.tick(); telemetry.checkStale(); delay(1000) }
    }

    // Weather: retry every 15 s until it works, then every 30 min. Last good values stay on failure.
    LaunchedEffect(Unit) {
        while (true) {
            val result = fetchWeather(WEATHER_LAT, WEATHER_LON)
            if (result is WeatherState.Ok || env.weather !is WeatherState.Ok) env.weather = result
            delay(if (result is WeatherState.Ok) 30 * 60 * 1000L else 15_000L)
        }
    }

    BackHandler(enabled = state.showApps || state.showSettings) { state.closeOverlays() }

    Box(Modifier.fillMaxSize().background(Color.Black).padding(10.dp)) {
        Box(
            Modifier
                .fillMaxSize()
                .shadow(24.dp, FrameShape, ambientColor = theme.glow, spotColor = theme.glow)
                .clip(FrameShape)
                .background(theme.background)
                .then(background)
                .border(BorderStroke(2.dp, theme.glow), FrameShape)
                .padding(18.dp)
        ) {
            if (!showBoot) {
                if (state.showApps) {
                    AppDrawer(
                        theme = theme,
                        title = if (state.pickRadio) "Choose your radio app" else "All apps",
                        onPick = if (state.pickRadio) { pkg ->
                            state.saveRadioPackage(pkg)
                            state.closeOverlays()
                            ctx.packageManager.getLaunchIntentForPackage(pkg)?.let { ctx.startSafely(it) }
                        } else null,
                        onClose = state::closeOverlays
                    )
                } else {
                    style.Content(theme, env)

                    if (state.showSettings) {
                        SettingsPopup(
                            theme = theme,
                            state = state,
                            onClose = state::closeSettings,
                            modifier = Modifier.align(Alignment.TopEnd).padding(top = 64.dp, end = 10.dp)
                        )
                    }
                }
            }

            if (showBoot) {
                BootIntro(theme, state.ownerName) { showBoot = false }
            }
        }
    }
}
/* ---------------- BOOT INTRO ---------------- */

// Plays only once per app process, so returning to Home later doesn't replay it
object BootState { var played = false }

@Composable
fun BootIntro(theme: CarTheme, ownerName: String, onFinished: () -> Unit) {
    val carX = remember { Animatable(-1.3f) }
    val textX = remember { Animatable(1.3f) }
    val textAlpha = remember { Animatable(0f) }
    val glow = remember { Animatable(0f) }
    val fade = remember { Animatable(1f) }
    var finished by remember { mutableStateOf(false) }

    fun finish() {
        if (!finished) { finished = true; BootState.played = true; onFinished() }
    }

    LaunchedEffect(Unit) {
        // Create the tone generator off the main thread
        val tone = withContext(Dispatchers.Default) {
            try { ToneGenerator(AudioManager.STREAM_MUSIC, 60) } catch (_: Exception) { null }
        }
        try {
            // Warm-up: let the first frames upload the car image to the GPU
            withFrameNanos { }
            withFrameNanos { }

            launch(Dispatchers.Default) { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 150) }
            launch { glow.animateTo(1f, tween(2200)) }
            launch { carX.animateTo(0f, tween(2200, easing = FastOutSlowInEasing)) }
            delay(1500)

            launch { textAlpha.animateTo(1f, tween(600)) }
            launch { textX.animateTo(0f, tween(900, easing = FastOutSlowInEasing)) }
            delay(700)
            launch(Dispatchers.Default) { tone?.startTone(ToneGenerator.TONE_PROP_ACK, 200) }
            delay(1800)

            fade.animateTo(0f, tween(500))
            finish()
        } finally {
            tone?.release()
        }
    }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                alpha = fade.value
                // fade each element directly, no offscreen buffer
                compositingStrategy = CompositingStrategy.ModulateAlpha
            }
            .background(theme.background)
            .pointerInput(Unit) { detectTapGestures(onTap = { finish() }) }
    ) {
        val widthPx = constraints.maxWidth.toFloat()
        val carHeight = maxHeight * 0.38f

        // Glow: brush is built once, only the layer alpha animates
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = glow.value }
                .drawWithCache {
                    val brush = Brush.radialGradient(
                        listOf(theme.accent.copy(alpha = 0.35f), Color.Transparent),
                        center = Offset(size.width / 2f, size.height * 0.45f),
                        radius = size.width * 0.5f
                    )
                    onDrawBehind { drawRect(brush) }
                }
        )

        Column(
            Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Image(
                painter = painterResource(theme.carImage),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth(0.45f)
                    .height(carHeight)
                    .graphicsLayer { translationX = carX.value * widthPx }
            )

            Box(
                Modifier
                    .fillMaxWidth(0.6f)
                    .height(3.dp)
                    .graphicsLayer { alpha = glow.value }
                    .background(
                        Brush.horizontalGradient(
                            listOf(Color.Transparent, theme.accent, Color.Transparent)
                        )
                    )
            )

            Spacer(Modifier.height(22.dp))

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.graphicsLayer {
                    translationX = textX.value * widthPx
                    alpha = textAlpha.value
                }
            ) {
                Text(
                    if (ownerName.isNotBlank()) "Hello, $ownerName" else "Hello",
                    color = theme.text,
                    fontSize = 40.sp,
                    fontWeight = FontWeight.Light
                )
                Spacer(Modifier.height(4.dp))
                Text("Welcome back", color = theme.subText, fontSize = 16.sp, letterSpacing = 2.sp)
            }
        }
    }
}