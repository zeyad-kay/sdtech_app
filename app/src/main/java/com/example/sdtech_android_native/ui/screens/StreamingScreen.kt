package com.example.sdtech_android_native.ui.screens

import android.view.TextureView
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.sdtech_android_native.pairing.PairingInfo
import com.example.sdtech_android_native.session.AppSessionService
import com.example.sdtech_android_native.session.StopOutcome
import com.example.sdtech_android_native.ui.theme.DeepPurple
import com.example.sdtech_android_native.ui.theme.DeepPurple400
import com.example.sdtech_android_native.ui.theme.Red
import com.example.sdtech_android_native.ui.theme.Red900
import com.example.sdtech_android_native.ui.theme.RedAccent
import kotlinx.coroutines.launch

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
fun StreamingScreen(pairing: PairingInfo, service: AppSessionService, textureView: TextureView) {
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

    Scaffold { paddingValues ->
        Column(
            modifier = Modifier.padding(paddingValues).fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(start = 12.dp, end = 12.dp, top = 48.dp, bottom = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                // The preview is always laid out — the TextureView needs its
                // surface ready for when a session starts the camera — but
                // only visible during a session.
                Box(
                    modifier = Modifier
                        .aspectRatio(9f / 16f)
                        .fillMaxSize()
                        .alpha(if (isStreaming) 1f else 0f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black)
                        .border(
                            width = if (isStreaming && !isVideoBlanked) 3.dp else 1.5.dp,
                            color = if (isStreaming && !isVideoBlanked) Red else DeepPurple400,
                            shape = RoundedCornerShape(16.dp),
                        ),
                ) {
                    AndroidView(modifier = Modifier.fillMaxSize(), factory = { textureView })

                    if (isCameraStarting) {
                        CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                    }

                    StatusBadge(
                        paused = isPaused,
                        modifier = Modifier.align(Alignment.TopStart).padding(12.dp),
                    )
                }

                if (!isStreaming) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(24.dp),
                    ) {
                        if (isRequestingSession || isDraining) {
                            FloatingActionButton(onClick = {}, containerColor = DeepPurple) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(24.dp),
                                    color = Color.White,
                                    strokeWidth = 2.dp,
                                )
                            }
                        } else {
                            FloatingActionButton(onClick = { startStreaming() }, containerColor = DeepPurple) {
                                Icon(Icons.Filled.PlayArrow, contentDescription = "Start streaming", tint = Color.White)
                            }
                        }

                        Spacer(modifier = Modifier.height(16.dp))

                        when {
                            isDraining -> Text(
                                text = "Finishing upload to the server — don't close the app.",
                                color = DeepPurple,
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
            }

            if (isStreaming) {
                Row(
                    modifier = Modifier.padding(bottom = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ControlButton(
                        icon = if (isAudioMuted) Icons.Filled.MicOff else Icons.Filled.Mic,
                        description = if (isAudioMuted) "Unmute audio" else "Mute audio",
                        off = isAudioMuted,
                        onClick = { service.setAudioPaused(!isAudioMuted) },
                    )
                    ControlButton(
                        icon = if (isVideoBlanked) Icons.Filled.VideocamOff else Icons.Filled.Videocam,
                        description = if (isVideoBlanked) "Resume video" else "Pause video",
                        off = isVideoBlanked,
                        onClick = { service.setVideoPaused(!isVideoBlanked) },
                    )
                    ControlButton(
                        icon = if (isPaused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                        description = if (isPaused) "Resume audio and video" else "Pause audio and video",
                        off = false,
                        onClick = {
                            service.setAudioPaused(!isPaused)
                            service.setVideoPaused(!isPaused)
                        },
                    )
                    FloatingActionButton(onClick = { stopStreaming() }, containerColor = RedAccent) {
                        Icon(Icons.Filled.Stop, contentDescription = "Stop streaming", tint = Color.White)
                    }
                }
            }
        }
    }
}

/** A session control: purple while what it controls is live, gray while it's paused. */
@Composable
private fun ControlButton(icon: ImageVector, description: String, off: Boolean, onClick: () -> Unit) {
    FloatingActionButton(onClick = onClick, containerColor = if (off) Color.DarkGray else DeepPurple) {
        Icon(icon, contentDescription = description, tint = Color.White)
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
