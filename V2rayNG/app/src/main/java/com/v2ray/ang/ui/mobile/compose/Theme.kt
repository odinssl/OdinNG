package com.v2ray.ang.ui.mobile.compose

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.AppNotificationManager
import com.v2ray.ang.handler.MmkvManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private val LightColor = lightColorScheme(
    primary = Color(0xFF007AFF),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD8ECFF),
    onPrimaryContainer = Color(0xFF00244D),
    secondary = Color(0xFF0099CC),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCFF4FF),
    onSecondaryContainer = Color(0xFF002D3D),
    tertiary = Color(0xFF0EA66E),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFC8F7E3),
    onTertiaryContainer = Color(0xFF002B1A),
    error = Color(0xFFD9304F),
    errorContainer = Color(0xFFFFD9DF),
    onError = Color(0xFFFFFFFF),
    onErrorContainer = Color(0xFF470011),
    background = Color(0xFFF2F5FA),
    onBackground = Color(0xFF0B1220),
    surface = Color(0xFFF2F5FA),
    onSurface = Color(0xFF0B1220),
    surfaceVariant = Color(0xFFE4EAF4),
    onSurfaceVariant = Color(0xFF52627A),
    outline = Color(0xFF9AA8BE),
    outlineVariant = Color(0xFFD9E2EF),
    inverseSurface = Color(0xFF101724),
    inverseOnSurface = Color(0xFFF0F4FA),
    inversePrimary = Color(0xFF66B3FF),
    scrim = Color(0xFF000000),
    surfaceTint = Color(0xFF007AFF),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFAFCFF),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFEDF2F8),
    surfaceContainerHighest = Color(0xFFE2E9F3),
)

private val DarkColor = darkColorScheme(
    primary = Color(0xFF0A84FF),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF0E294A),
    onPrimaryContainer = Color(0xFF99D6FF),
    secondary = Color(0xFF00D1FF),
    onSecondary = Color(0xFF001E29),
    secondaryContainer = Color(0xFF083244),
    onSecondaryContainer = Color(0xFFB3F2FF),
    tertiary = Color(0xFF22D399),
    onTertiary = Color(0xFF00291B),
    tertiaryContainer = Color(0xFF0A3427),
    onTertiaryContainer = Color(0xFFA8F5D8),
    error = Color(0xFFFF5A6E),
    errorContainer = Color(0xFF4A0D19),
    onError = Color(0xFFFFFFFF),
    onErrorContainer = Color(0xFFFFD6DC),
    background = Color(0xFF070A10),
    onBackground = Color(0xFFF2F6FC),
    surface = Color(0xFF070A10),
    onSurface = Color(0xFFF2F6FC),
    surfaceVariant = Color(0xFF182233),
    onSurfaceVariant = Color(0xFF8C9BB5),
    outline = Color(0xFF394861),
    outlineVariant = Color(0xFF1E283A),
    inverseSurface = Color(0xFFE9EFF8),
    inverseOnSurface = Color(0xFF0B101A),
    inversePrimary = Color(0xFF005BB5),
    scrim = Color(0xFF000000),
    surfaceTint = Color(0xFF0A84FF),
    surfaceContainerLowest = Color(0xFF05070C),
    surfaceContainerLow = Color(0xFF0D121C),
    surfaceContainer = Color(0xFF121824),
    surfaceContainerHigh = Color(0xFF192233),
    surfaceContainerHighest = Color(0xFF222E42),
)

// Semantic Colors
val colorPing = Color(0xFF22D399)
val colorPingRed = Color(0xFFFF5A6E)
val colorConfigType = Color(0xFF38BDF8)
val colorFabActive = Color(0xFF00C896)
val colorFabInactiveLight = Color(0xFF007AFF)
val colorFabInactiveDark = Color(0xFF0A84FF)
val dividerColorLight = Color(0xFFD9E2EF)
val dividerColorDark = Color(0xFF1E283A)
val colorOdinCyan = Color(0xFF00D1FF)
val colorOdinBlue = Color(0xFF0A84FF)
val colorOdinActiveDot = Color(0xFFFACC15)

private const val ODINSSL_THEME_MIGRATION_KEY = "odinssl_dark_brand_theme_v1_migrated"

object ThemeManager {
    init {
        migrateOdinThemeDefaultsOnce()
    }

    private val _themeMode = MutableStateFlow(
        MmkvManager.decodeSettingsString(AppConfig.PREF_UI_MODE_NIGHT, "2") ?: "2"
    )
    val themeMode: StateFlow<String> = _themeMode.asStateFlow()

    private val _dynamicColorEnabled = MutableStateFlow(
        MmkvManager.decodeSettingsBool(AppConfig.PREF_DYNAMIC_COLOR, false)
    )
    val dynamicColorEnabled: StateFlow<Boolean> = _dynamicColorEnabled.asStateFlow()

    private fun migrateOdinThemeDefaultsOnce() {
        if (MmkvManager.decodeSettingsBool(ODINSSL_THEME_MIGRATION_KEY, false)) return
        MmkvManager.encodeSettings(AppConfig.PREF_UI_MODE_NIGHT, "2")
        MmkvManager.encodeSettings(AppConfig.PREF_DYNAMIC_COLOR, false)
        MmkvManager.encodeSettings(ODINSSL_THEME_MIGRATION_KEY, true)
    }

    fun setThemeMode(mode: String) {
        MmkvManager.encodeSettings(AppConfig.PREF_UI_MODE_NIGHT, mode)
        _themeMode.value = mode
    }

    fun setDynamicColorEnabled(enabled: Boolean) {
        MmkvManager.encodeSettings(AppConfig.PREF_DYNAMIC_COLOR, enabled)
        _dynamicColorEnabled.value = enabled
    }

    fun refresh() {
        _themeMode.value =
            MmkvManager.decodeSettingsString(AppConfig.PREF_UI_MODE_NIGHT, "2") ?: "2"
        _dynamicColorEnabled.value =
            MmkvManager.decodeSettingsBool(AppConfig.PREF_DYNAMIC_COLOR, false)
    }
}

@Composable
fun resolveDarkTheme(): Boolean {
    val mode by ThemeManager.themeMode.collectAsState()
    return when (mode) {
        "1" -> false
        "2" -> true
        else -> isSystemInDarkTheme()
    }
}

val LocalDarkTheme = compositionLocalOf { true }

@Composable
fun AppTheme(
    darkTheme: Boolean = resolveDarkTheme(),
    content: @Composable () -> Unit
) {
    val dynamicColor by ThemeManager.dynamicColorEnabled.collectAsState()
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }

        darkTheme -> DarkColor
        else -> LightColor
    }
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val activity = view.context as? Activity ?: return@SideEffect
            val window = activity.window
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !darkTheme
                isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }

    CompositionLocalProvider(
        LocalDarkTheme provides darkTheme,
        LocalAppNotification provides AppNotificationManager
    ) {
        MaterialTheme(
            colorScheme = colorScheme
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                AppNotificationBridge()
                content()
            }
        }
    }
}
