package com.example.sdtech_android_native

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import com.example.sdtech_android_native.pairing.PairingInfo
import com.example.sdtech_android_native.pairing.WifiConnectionState
import com.example.sdtech_android_native.session.AppSessionService
import com.example.sdtech_android_native.ui.screens.QrScanScreen
import com.example.sdtech_android_native.ui.screens.StreamingScreen
import com.example.sdtech_android_native.ui.components.ConnectionStatusIndicator
import com.example.sdtech_android_native.ui.theme.SdtechAndroidNativeTheme
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SdtechAndroidNativeTheme {
                val context = LocalContext.current

                var permissionsGranted by remember {
                    mutableStateOf(
                        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
                            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    )
                }

                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) { result ->
                    permissionsGranted = result.values.all { it }
                }

                LaunchedEffect(Unit) {
                    if (!permissionsGranted) {
                        permissionLauncher.launch(
                            arrayOf(
                                Manifest.permission.CAMERA,
                                Manifest.permission.RECORD_AUDIO
                            )
                        )
                    }
                }

                if (!permissionsGranted) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(24.dp)
                        ) {
                            Text("Camera and Microphone permissions are required to run this app.")
                            Spacer(modifier = Modifier.padding(8.dp))
                            Button(onClick = {
                                permissionLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.CAMERA,
                                        Manifest.permission.RECORD_AUDIO
                                    )
                                )
                            }) {
                                Text("Grant Permissions")
                            }
                        }
                    }
                } else {
                    // The WiFi connection and audio/video capture are all owned
                    // by one foreground service (not this Activity/Composable),
                    // so they survive the Activity backgrounding — e.g. on
                    // screen timeout — see AppSessionService's kdoc.
                    var session by remember { mutableStateOf<AppSessionService?>(null) }
                    DisposableEffect(Unit) {
                        val intent = Intent(context, AppSessionService::class.java)
                        val connection = object : ServiceConnection {
                            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                                session = (binder as AppSessionService.LocalBinder).getService()
                            }

                            override fun onServiceDisconnected(name: ComponentName?) {
                                session = null
                            }
                        }
                        ContextCompat.startForegroundService(context, intent)
                        context.bindService(intent, connection, BIND_AUTO_CREATE)
                        onDispose {
                            context.unbindService(connection)
                            context.stopService(intent)
                        }
                    }

                    val service = session
                    val fallbackWifiState = remember { MutableStateFlow<WifiConnectionState>(WifiConnectionState.Idle) }
                    val connectionState by (service?.wifiState ?: fallbackWifiState).collectAsState()

                    // Pairing is required on every launch (in-memory only, not
                    // persisted), so this is re-prompted each time the process
                    // starts rather than just once per install. Once paired, the
                    // app stays on the main screens even if the WiFi connection
                    // later drops — connectionState keeps updating live and is
                    // reflected by the connection indicator instead.
                    var pairedInfo by remember { mutableStateOf<PairingInfo?>(null) }

                    val paired = pairedInfo
                    if (service == null) {
                        // Binding is same-process and effectively instant; nothing to show meaningfully here.
                    } else if (paired == null) {
                        QrScanScreen(
                            connectionState = connectionState,
                            onConnect = { ssid, passphrase -> service.connectWifi(ssid, passphrase) },
                            onPaired = { info -> pairedInfo = info },
                        )
                    } else {
                        MainNavigationScreen(
                            pairing = paired,
                            connectionState = connectionState,
                            service = service,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun MainNavigationScreen(
    pairing: PairingInfo,
    connectionState: WifiConnectionState,
    service: AppSessionService,
) {
    // Kept across recompositions: the camera renders into this view's surface.
    val context = LocalContext.current
    val textureView = remember { TextureView(context) }

    Box(modifier = Modifier.fillMaxSize()) {
        StreamingScreen(pairing = pairing, service = service, textureView = textureView)

        ConnectionStatusIndicator(
            state = connectionState,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .zIndex(2f)
                .statusBarsPadding()
                .padding(top = 12.dp, end = 16.dp),
        )
    }
}
