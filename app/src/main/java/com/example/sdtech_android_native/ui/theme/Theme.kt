package com.example.sdtech_android_native.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val RedAccent = Color(0xFFFF5252)
val Red = Color(0xFFF44336)
val Red900 = Color(0xFFB71C1C)
val SurfaceContainerHigh = Color(0xFF2B2930)
val BackgroundDark = Color(0xFF141218)

private val DarkColors = darkColorScheme(
    // White accents, to match the white-on-dark controls over the camera.
    primary = Color.White,
    onPrimary = Color.Black,
    secondary = Color(0xFFBDBDBD),
    onSecondary = Color.Black,
    surface = BackgroundDark,
    background = BackgroundDark,
    surfaceContainerHigh = SurfaceContainerHigh,
    error = Red,
)

@Composable
fun SdtechAndroidNativeTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = DarkColors,
        content = content,
    )
}
