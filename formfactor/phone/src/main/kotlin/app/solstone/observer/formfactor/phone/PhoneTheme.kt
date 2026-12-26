// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

val LocalThemeVariant = staticCompositionLocalOf<ThemeVariant?> { null }

/** The app's colors as they are now, for a window that isn't drawn with Compose. */
fun shellColors(context: Context): ColorScheme {
    val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    val contrast = if (Build.VERSION.SDK_INT >= 34) context.getSystemService(UiModeManager::class.java)?.contrast ?: 0f else 0f
    return SolstoneColorSchemes.scheme(themeVariant(dark, classifyContrast(Build.VERSION.SDK_INT, contrast)))
}

@Composable
fun PhoneTheme(content: @Composable () -> Unit) {
    val variant = themeVariant(isSystemInDarkTheme(), rememberContrastBucket())
    PhoneTheme(variant, content)
}

@Composable
fun PhoneTheme(variant: ThemeVariant, content: @Composable () -> Unit) {
    val scheme = SolstoneColorSchemes.scheme(variant)
    ApplySystemBarPolarity(variant)
    CompositionLocalProvider(
        LocalThemeVariant provides variant,
        LocalStatusOnGreen provides statusOnGreen(variant),
    ) {
        // The type pairing is applied here, at the one theme every surface passes
        // through, for the same reason iOS applies its ground at the single shell
        // destination container: a pane added later cannot then quietly arrive in the
        // platform default face.
        val resolvedLocale = app.solstone.core.i18n.phoneLocale()
        val korean = remember(LocalConfiguration.current.locales, resolvedLocale) {
            resolvedLocale.language == "ko"
        }
        MaterialTheme(
            colorScheme = scheme,
            typography = solstoneTypography(korean),
            content = content,
        )
    }
}

@Composable
private fun ApplySystemBarPolarity(variant: ThemeVariant) {
    val view = LocalView.current
    val activity = LocalActivity.current
    val lightBars = variant.isLightGround
    val backgroundArgb = SolstoneColorSchemes.scheme(variant).background.toArgb()
    if (view.isInEditMode || activity == null) return
    DisposableEffect(activity, view, lightBars, backgroundArgb) {
        val controller = WindowCompat.getInsetsController(activity.window, view)
        // isAppearanceLightStatusBars names the BAR, not the icons:
        // true → light bar → dark icons → correct on cream.
        // Settled from AOSP APPEARANCE_LIGHT_STATUS_BARS.
        controller.isAppearanceLightStatusBars = lightBars
        controller.isAppearanceLightNavigationBars = lightBars
        // Paint the window background with the applied ground so the
        // padded host does not reveal XML Theme.Material.Light
        // in the system-bar region. Not an inset read.
        activity.window.setBackgroundDrawable(ColorDrawable(backgroundArgb))
        onDispose {}
    }
}
