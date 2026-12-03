package com.example.sdtech_android_native.ui.screens

import android.view.TextureView
import android.widget.Toast
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.ui.semantics.onClick
import kotlinx.coroutines.delay
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.sdtech_android_native.pairing.PairingInfo
import com.example.sdtech_android_native.pairing.WifiConnectionState
import com.example.sdtech_android_native.ui.components.ConnectionStatusIndicator
import com.example.sdtech_android_native.session.AppSessionService
import com.example.sdtech_android_native.session.StopOutcome
import com.example.sdtech_android_native.ui.theme.Red900
import com.example.sdtech_android_native.ui.theme.RedAccent
import kotlinx.coroutines.launch

private const val STOP_HOLD_MS = 3000L
private const val RING_DELAY_MS = 300L

/**
 * The app's one screen after pairing. Idle, it shows a play button that asks
 * the paired device for a session and, once it's granted, starts the
 * mic, camera and upload. During a session it shows the camera preview and
 * the controls: mute the mic, pause the video, pause both, and stop.
 * "Paused" audio/video keeps recording but uploads silence/black frames (see
 * [AppSessionService.setAudioPaused]), so the stream has no gaps.
 *
 * Camera and mic permissions are already granted: MainActivity doesn't show
 * this screen until they are.
 */
@Composable
fun StreamingScreen(
    pairing: PairingInfo,
    connectionState: WifiConnectionState,
    service: AppSessionService,
    textureView: TextureView,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // A session, not just the mic and camera running: only a session has an
    // upload for "Stop" to wait on.
    val isStreaming by service.isSessionActive.collectAsState()
    val lastStopOutcome by service.lastStopOutcome.collectAsState()
    val isAudioMuted by service.isAudioMuted.collectAsState()
    val isVideoBlanked by service.isVideoBlanked.collectAsState()
    val isCameraStarting by service.isVideoStarting.collectAsState()
    // Paused here means both are; pressing pause while only one is pauses the other too.
    val isPaused = isAudioMuted && isVideoBlanked

    var isRequestingSession by remember { mutableStateOf(false) }
    var isDraining by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    fun startStreaming() {
        errorMessage = null
        isRequestingSession = true
        scope.launch {
            val session = service.requestStartSession()
            isRequestingSession = false
            when {
                session == null ->
                    errorMessage = "Could not start session — the device didn't accept the request."
                !service.startAudioCapturing() ->
                    errorMessage = "Could not start the microphone."
                else -> {
                    service.startUpload(session)
                    textureView.surfaceTexture?.let { service.startVideoCapturing(it) }
                }
            }
        }
    }

    fun stopStreaming() {
        service.stopRecordingAndStream(
            onDraining = {
                isDraining = true
                Toast.makeText(
                    context,
                    "Don't close the app yet — finishing upload to the server.",
                    Toast.LENGTH_LONG,
                ).show()
            },
            onFinished = { outcome ->
                isDraining = false
                val text = if (outcome is StopOutcome.Confirmed && outcome.countsMatch) {
                    "Upload finished — safe to close the app."
                } else {
                    "Session ended with a problem — see the details on screen."
                }
                Toast.makeText(context, text, Toast.LENGTH_LONG).show()
            },
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // The preview fills the whole screen, behind the status and
        // navigation bars, cropped (not stretched) to fit. It's always laid
        // out — the TextureView needs its surface ready for when a session
        // starts the camera — but only visible during a session.
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .alpha(if (isStreaming) 1f else 0f)
                .background(Color.Black)
                .clipToBounds(),
        ) {
            val videoAspect = 9f / 16f
            val (width, height) = if (maxWidth / maxHeight > videoAspect) {
                maxWidth to maxWidth / videoAspect
            } else {
                maxHeight * videoAspect to maxHeight
            }
            AndroidView(
                modifier = Modifier.align(Alignment.Center).requiredSize(width, height),
                factory = { textureView },
            )
        }

        if (isStreaming) {
            if (isCameraStarting) {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center), color = Color.White)
            }


            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(32.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ToggleIcon(
                    icon = if (isAudioMuted) Icons.Filled.MicOff else Icons.Filled.Mic,
                    description = if (isAudioMuted) "Unmute audio" else "Mute audio",
                    off = isAudioMuted,
                    onClick = { service.setAudioPaused(!isAudioMuted) },
                )
                PauseStopButton(
                    paused = isPaused,
                    onTogglePause = {
                        service.setAudioPaused(!isPaused)
                        service.setVideoPaused(!isPaused)
                    },
                    onStop = { stopStreaming() },
                )
                ToggleIcon(
                    icon = if (isVideoBlanked) Icons.Filled.VideocamOff else Icons.Filled.Videocam,
                    description = if (isVideoBlanked) "Resume video" else "Pause video",
                    off = isVideoBlanked,
                    onClick = { service.setVideoPaused(!isVideoBlanked) },
                )
            }
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .align(Alignment.Center)
                    .safeDrawingPadding()
                    .padding(24.dp),
            ) {
                CircleButton(
                    onClick = { startStreaming() },
                    enabled = !isRequestingSession && !isDraining,
                    size = 72.dp,
                ) {
                    if (isRequestingSession || isDraining) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            color = Color.White,
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = "Start streaming",
                            tint = Color.White,
                            modifier = Modifier.size(36.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                when {
                    isDraining -> Text(
                        text = "Finishing upload to the server — don't close the app.",
                        color = Color.White.copy(alpha = 0.8f),
                        textAlign = TextAlign.Center,
                    )

                    errorMessage != null -> Text(
                        text = errorMessage!!,
                        color = RedAccent,
                        textAlign = TextAlign.Center,
                    )

                    lastStopOutcome != null -> StopOutcomeText(lastStopOutcome!!)
                }
            }
        }

        // The REC badge and the WiFi indicator share one row, centered on
        // the same line; its minimum height keeps the indicator from moving
        // when the badge appears.
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(top = 12.dp, start = 16.dp, end = 16.dp)
                .heightIn(min = 36.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isStreaming) StatusBadge(paused = isPaused)
            Spacer(modifier = Modifier.weight(1f))
            ConnectionStatusIndicator(state = connectionState)
        }
    }
}

/**
 * Pause and stop in one button. A tap pauses or resumes audio and video.
 * Holding it for [STOP_HOLD_MS] stops the session — it can't be undone, so it
 * takes a deliberate hold: after [RING_DELAY_MS] a red ring starts filling
 * and a "Hold to stop" label appears, and letting go before the ring is full
 * cancels without pausing. The delay keeps ordinary taps from flashing the
 * ring.
 */
@Composable
private fun PauseStopButton(paused: Boolean, onTogglePause: () -> Unit, onStop: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val progress = remember { Animatable(0f) }
    var isHolding by remember { mutableStateOf(false) }
    val currentOnTogglePause by rememberUpdatedState(onTogglePause)
    val currentOnStop by rememberUpdatedState(onStop)

    Box(contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.45f))
                .border(1.dp, Color.White.copy(alpha = 0.25f), CircleShape)
                .semantics {
                    contentDescription = if (paused) "Resume audio and video" else "Pause audio and video"
                    onClick { currentOnTogglePause(); true }
                    onLongClick(label = "Stop streaming") { currentOnStop(); true }
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onPress = {
                            val hold = scope.launch {
                                delay(RING_DELAY_MS)
                                isHolding = true
                                progress.animateTo(
                                    1f,
                                    tween((STOP_HOLD_MS - RING_DELAY_MS).toInt(), easing = LinearEasing),
                                )
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                currentOnStop()
                            }
                            val released = tryAwaitRelease()
                            val wasTap = !isHolding && hold.isActive
                            hold.cancel()
                            isHolding = false
                            if (wasTap && released) currentOnTogglePause()
                            scope.launch { progress.animateTo(0f, tween(150)) }
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(
                progress = { progress.value },
                modifier = Modifier.size(50.dp),
                color = RedAccent,
                strokeWidth = 3.dp,
                trackColor = Color.Transparent,
            )
            Icon(
                imageVector = if (paused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(28.dp),
            )
        }

        if (isHolding) {
            Text(
                text = "Hold to stop",
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .wrapContentSize(unbounded = true)
                    .offset(y = (-48).dp)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(20.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }
}

/**
 * A round, translucent dark button with a white icon: it reads over both the
 * video and the app's dark background, in the same white-on-dark style as the
 * other overlay icons.
 */
@Composable
private fun CircleButton(
    onClick: () -> Unit,
    enabled: Boolean = true,
    size: Dp = 56.dp,
    content: @Composable () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        color = Color.Black.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f)),
        modifier = Modifier.size(size),
    ) {
        Box(contentAlignment = Alignment.Center) { content() }
    }
}

/**
 * A bare icon, styled like the WiFi indicator, that toggles the mic or the
 * camera: white while live, red (with its "off" icon) while paused.
 */
@Composable
private fun ToggleIcon(icon: ImageVector, description: String, off: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = if (off) RedAccent else Color.White,
            modifier = Modifier.size(24.dp),
        )
    }
}

/** "REC", or "PAUSED" once both audio and video are paused. */
@Composable
private fun StatusBadge(paused: Boolean, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .background(
                color = if (paused) Color.Black.copy(alpha = 0.7f) else Red900.copy(alpha = 0.8f),
                shape = RoundedCornerShape(20.dp),
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (paused) Icons.Filled.Pause else Icons.Filled.FiberManualRecord,
            contentDescription = null,
            tint = if (paused) Color.White else RedAccent,
            modifier = Modifier.size(14.dp),
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = if (paused) "PAUSED" else "REC",
            color = Color.White,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp,
        )
    }
}

/** Shown only when the last session didn't end cleanly: why. Nothing is shown when the server confirmed everything. */
@Composable
private fun StopOutcomeText(outcome: StopOutcome) {
    val text = when (outcome) {
        is StopOutcome.Confirmed -> {
            if (outcome.countsMatch) return
            "The session ended, but the server didn't receive everything this phone uploaded."
        }
        is StopOutcome.Refused ->
            "Server refused to stop session ${outcome.sessionId} (HTTP ${outcome.status}): ${outcome.message}"
        is StopOutcome.Unreachable ->
            "Couldn't reach the server to stop session ${outcome.sessionId} after ${outcome.attempts} tries. " +
                "Its uploads are complete; the server will end it when the next session starts."
        StopOutcome.NoSession -> "Recording stopped — no server session was running."
    }
    Text(text = text, color = RedAccent, textAlign = TextAlign.Center)
}
