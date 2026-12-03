package com.example.sdtech_android_native.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicNone
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import com.example.sdtech_android_native.session.AppSessionService
import com.example.sdtech_android_native.ui.theme.DeepPurple
import com.example.sdtech_android_native.ui.theme.DeepPurple200
import com.example.sdtech_android_native.ui.theme.DeepPurple300
import com.example.sdtech_android_native.ui.theme.DeepPurple900
import com.example.sdtech_android_native.ui.theme.Red
import com.example.sdtech_android_native.ui.theme.Red900
import com.example.sdtech_android_native.ui.theme.RedAccent
import com.example.sdtech_android_native.ui.theme.SurfaceContainerHigh

/**
 * The session's audio. Recording is started and stopped from the Streaming
 * tab; while a session is active, this tab can "pause" it — the mic keeps
 * recording but silence is uploaded in its place (see
 * [AppSessionService.setAudioPaused]). Without a session there's nothing to
 * control, so no button is shown.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AudioCaptureScreen(service: AppSessionService) {
    val isSessionActive by service.isSessionActive.collectAsState()
    val isMicRunning by service.isAudioRecording.collectAsState()
    val isMuted by service.isAudioMuted.collectAsState()
    val isRecording = isSessionActive && isMicRunning
    val isLive = isRecording && !isMuted

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Live Audio Capture") })
        },
    ) { paddingValues ->
        Column(modifier = Modifier.padding(paddingValues)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
                    .background(
                        color = if (isLive) Red.copy(alpha = 0.15f) else SurfaceContainerHigh,
                        shape = RoundedCornerShape(20.dp),
                    )
                    .border(
                        width = if (isLive) 2.5.dp else 1.dp,
                        color = if (isLive) Red else DeepPurple300,
                        shape = RoundedCornerShape(20.dp),
                    )
                    .padding(vertical = 24.dp, horizontal = 16.dp),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Box(
                            modifier = Modifier
                                .size(90.dp)
                                .background(
                                    color = if (isLive) Red900.copy(alpha = 0.4f) else DeepPurple900.copy(alpha = 0.3f),
                                    shape = CircleShape,
                                ),
                        )
                        Icon(
                            imageVector = when {
                                isLive -> Icons.Filled.Mic
                                isRecording -> Icons.Filled.MicOff
                                else -> Icons.Filled.MicNone
                            },
                            contentDescription = null,
                            modifier = Modifier.size(48.dp),
                            tint = if (isLive) RedAccent else DeepPurple200,
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Text(
                        text = when {
                            isLive -> "Capturing Audio Live"
                            isRecording -> "Audio Paused"
                            else -> "No Active Session"
                        },
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    if (isLive) {
                        Row(
                            modifier = Modifier
                                .background(
                                    color = Red900.copy(alpha = 0.6f),
                                    shape = RoundedCornerShape(20.dp),
                                )
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.FiberManualRecord,
                                contentDescription = null,
                                tint = RedAccent,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "REC",
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp,
                            )
                        }
                    } else if (!isRecording) {
                        Text(
                            text = "Start a session from the Streaming tab to record audio.",
                            color = Color.Gray,
                            fontSize = 13.sp,
                            textAlign = TextAlign.Center,
                        )
                    }

                    if (isRecording) {
                        Spacer(modifier = Modifier.height(20.dp))

                        FloatingActionButton(
                            onClick = { service.setAudioPaused(!isMuted) },
                            containerColor = if (isMuted) DeepPurple else Red,
                        ) {
                            Icon(
                                imageVector = if (isMuted) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                                contentDescription = if (isMuted) "Resume audio" else "Pause audio",
                                tint = Color.White,
                            )
                        }
                    }
                }
            }
        }
    }
}
