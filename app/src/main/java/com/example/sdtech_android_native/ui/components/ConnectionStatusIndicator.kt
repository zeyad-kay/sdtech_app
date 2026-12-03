package com.example.sdtech_android_native.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.example.sdtech_android_native.pairing.WifiConnectionState

private val ConnectedColor = Color(0xFF2ECC71)
private val ConnectingColor = Color(0xFFF1C40F)

/**
 * A WiFi icon showing the paired WiFi connection's live state: solid green
 * when connected, blinking yellow otherwise. [WifiConnectionState.Disconnected]
 * is treated the same as [WifiConnectionState.Connecting] rather than shown
 * as a separate (e.g. red) state — a reconnect attempt always starts
 * immediately after a disconnect (see [com.example.sdtech_android_native.pairing.WifiConnector]),
 * so a distinct disconnected state would only ever flash briefly and adds
 * nothing actionable.
 */
@Composable
fun ConnectionStatusIndicator(state: WifiConnectionState, modifier: Modifier = Modifier) {
    val isConnected = state is WifiConnectionState.Connected
    val isConnecting = !isConnected
    val color = if (isConnected) ConnectedColor else ConnectingColor

    val infiniteTransition = rememberInfiniteTransition(label = "connection-status-blink")
    val blinkAlpha by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 0.2f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 600, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "connection-status-blink-alpha",
    )

    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
        shadowElevation = 2.dp,
    ) {
        Icon(
            imageVector = Icons.Filled.Wifi,
            contentDescription = if (isConnected) "WiFi connected" else "WiFi connecting",
            tint = color,
            modifier = Modifier
                .padding(6.dp)
                .size(20.dp)
                .alpha(if (isConnecting) blinkAlpha else 1f),
        )
    }
}
