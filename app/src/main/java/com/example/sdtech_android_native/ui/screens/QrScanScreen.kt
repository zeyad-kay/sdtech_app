package com.example.sdtech_android_native.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.sdtech_android_native.pairing.PairingInfo
import com.example.sdtech_android_native.pairing.QrCodeAnalyzer
import com.example.sdtech_android_native.pairing.WifiConnectionState
import com.example.sdtech_android_native.ui.components.ConnectionStatusIndicator
import com.example.sdtech_android_native.ui.theme.RedAccent
import kotlinx.coroutines.delay
import java.util.concurrent.Executors

private sealed interface PairingStatus {
    data object Scanning : PairingStatus
    data object Connecting : PairingStatus
    data class Error(val message: String) : PairingStatus
}

/**
 * Shown on every app launch before the main app: scans a pairing QR code
 * (JSON with ssid/passwd/deviceid/pubkey), asks [onConnect] to connect to
 * that WiFi network, then calls [onPaired] with the parsed info once
 * [connectionState] first reports [WifiConnectionState.Connected].
 *
 * The actual WiFi connection is owned by a foreground service (not this
 * screen) — see [WifiConnectionState] — so it survives this screen being
 * backgrounded/torn down.
 */
@Composable
fun QrScanScreen(
    connectionState: WifiConnectionState,
    onConnect: (ssid: String, passphrase: String) -> Unit,
    onPaired: (PairingInfo) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> hasCameraPermission = granted }

    var status by remember { mutableStateOf<PairingStatus>(PairingStatus.Scanning) }
    var scannedInfo by remember { mutableStateOf<PairingInfo?>(null) }

    val previewView = remember { PreviewView(context) }
    val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
    val analyzer = remember {
        QrCodeAnalyzer { raw ->
            val info = PairingInfo.parse(raw)
            if (info == null) {
                status = PairingStatus.Error("QR code is not a valid pairing code.")
            } else {
                scannedInfo = info
                status = PairingStatus.Connecting
                onConnect(info.ssid, info.passwd)
            }
        }
    }

    // Reacts to the foreground service's connection outcome once a QR code
    // has been scanned (scannedInfo != null guards against the service's
    // initial Idle/stale state before any scan happened).
    LaunchedEffect(connectionState, scannedInfo) {
        val info = scannedInfo ?: return@LaunchedEffect
        when (val state = connectionState) {
            is WifiConnectionState.Connected -> onPaired(info)
            is WifiConnectionState.Disconnected -> status = PairingStatus.Error(state.message)
            else -> {}
        }
    }

    // Auto-retry a few seconds after a scan/connect failure so the user can
    // just re-present the QR code without tapping anything.
    LaunchedEffect(status) {
        if (status is PairingStatus.Error) {
            delay(2500)
            status = PairingStatus.Scanning
            scannedInfo = null
            analyzer.rearm()
        }
    }

    // This screen is swapped out for good once pairing succeeds (see
    // MainActivity.onPaired) — without explicitly unbinding then, CameraX
    // keeps thinking it owns the back camera. When VideoRecordingEngine later
    // opens that same camera via the raw Camera2 API, the camera service
    // force-closes CameraX's lingering session out from under it; CameraX
    // then spends 5s retrying/timing out trying to reconfigure a camera it no
    // longer has, and its QR ImageAnalysis spins forever waiting on frames
    // that never arrive. That churn on the single physical camera is what
    // was keeping the live video preview from ever receiving frames.
    //
    // Only this screen's own use cases are unbound, not unbindAll(): if the
    // Activity is recreated (e.g. a configuration change right at launch),
    // the old screen is disposed *after* the new one has bound the camera,
    // and unbindAll() there would close the new screen's camera, leaving its
    // preview black. Unbinding the last use cases still closes the camera.
    val preview = remember {
        Preview.Builder().build().apply { setSurfaceProvider(previewView.surfaceProvider) }
    }
    val imageAnalysis = remember {
        ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .apply { setAnalyzer(analyzerExecutor, analyzer) }
    }
    DisposableEffect(Unit) {
        onDispose {
            ProcessCameraProvider.getInstance(context).get().unbind(preview, imageAnalysis)
            analyzerExecutor.shutdown()
        }
    }

    LaunchedEffect(hasCameraPermission) {
        if (!hasCameraPermission) return@LaunchedEffect
        val cameraProvider = ProcessCameraProvider.getInstance(context).get()
        cameraProvider.unbind(preview, imageAnalysis)
        cameraProvider.bindToLifecycle(
            lifecycleOwner,
            CameraSelector.DEFAULT_BACK_CAMERA,
            preview,
            imageAnalysis,
        )
    }

    // Same look as the streaming screen: the camera fills the screen and
    // everything else is white-on-dark overlaid on it.
    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        if (hasCameraPermission) {
            AndroidView(modifier = Modifier.fillMaxSize(), factory = { previewView })
        }

        Text(
            text = "Pair Device",
            color = Color.White,
            fontWeight = FontWeight.SemiBold,
            fontSize = 16.sp,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 12.dp)
                .overlayPill(),
        )

        if (hasCameraPermission) {
            // Where to hold the QR code; turns red when a scan or connection fails.
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(260.dp)
                    .border(
                        width = 2.dp,
                        color = if (status is PairingStatus.Error) RedAccent else Color.White.copy(alpha = 0.9f),
                        shape = RoundedCornerShape(24.dp),
                    ),
            )
        }

        when {
            !hasCameraPermission -> Column(
                modifier = Modifier.align(Alignment.Center).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    imageVector = Icons.Filled.CameraAlt,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(48.dp),
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "Camera permission is required to scan the pairing QR code.",
                    textAlign = TextAlign.Center,
                    color = Color.White,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                    Text("Grant Permission")
                }
            }

            status is PairingStatus.Connecting -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.6f)),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                ConnectionStatusIndicator(
                    state = WifiConnectionState.Connecting,
                    modifier = Modifier.size(48.dp),
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = scannedInfo?.let { "Connecting to \"${it.ssid}\"..." } ?: "Connecting...",
                    color = Color.White,
                    textAlign = TextAlign.Center,
                )
            }

            else -> {
                val error = status as? PairingStatus.Error
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(start = 32.dp, end = 32.dp, bottom = 48.dp)
                        .overlayPill(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = error?.message
                            ?: "Scan the QR code provided with your device to pair it and connect to its network.",
                        textAlign = TextAlign.Center,
                        color = if (error != null) RedAccent else Color.White,
                        fontWeight = if (error != null) FontWeight.SemiBold else FontWeight.Normal,
                        fontSize = 13.sp,
                    )
                    if (error != null) {
                        Text("Retrying...", color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

/** A translucent dark pill behind overlay text, so it reads over the camera. */
private fun Modifier.overlayPill(): Modifier = this
    .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
    .padding(horizontal = 14.dp, vertical = 8.dp)
