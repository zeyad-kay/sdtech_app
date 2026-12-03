package com.example.sdtech_android_native.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.graphics.SurfaceTexture
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.example.sdtech_android_native.R
import com.example.sdtech_android_native.data.AudioRecordingEngine
import com.example.sdtech_android_native.data.UploadEngine
import com.example.sdtech_android_native.data.VideoRecordingEngine
import com.example.sdtech_android_native.pairing.ServerRefusedException
import com.example.sdtech_android_native.pairing.ServerSession
import com.example.sdtech_android_native.pairing.SessionClient
import com.example.sdtech_android_native.pairing.WifiConnectionState
import com.example.sdtech_android_native.pairing.WifiConnector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "AppSessionService"
private const val CHANNEL_ID = "app_session"
private const val NOTIFICATION_ID = 1
private const val STOP_SESSION_ATTEMPTS = 5
private const val STOP_SESSION_WIFI_WAIT_MS = 30_000L

/**
 * One foreground service hosting everything that needs to keep running
 * independent of the Activity's lifecycle: the paired WiFi connection, and
 * audio/video capture. The platform revokes mic/camera access — and tears
 * down WifiNetworkSpecifier connections — once an app leaves the foreground
 * (e.g. on screen timeout), so all three live here behind one persistent
 * notification rather than tied to the Activity or split across several
 * services (which would mean several notifications for what is really one
 * ongoing session).
 */
class AppSessionService : LifecycleService() {

    private val binder = LocalBinder()

    private lateinit var wifiConnector: WifiConnector
    private lateinit var audioEngine: AudioRecordingEngine
    private lateinit var videoEngine: VideoRecordingEngine
    private lateinit var uploadEngine: UploadEngine

    // The session being recorded/uploaded, from startUpload until it has been stopped on the server.
    private var activeSession: ServerSession? = null

    private val _wifiState = MutableStateFlow<WifiConnectionState>(WifiConnectionState.Idle)
    val wifiState: StateFlow<WifiConnectionState> = _wifiState.asStateFlow()

    // How the last session's stop on the server went; null while one is being recorded/uploaded, or before the first.
    private val _lastStopOutcome = MutableStateFlow<StopOutcome?>(null)
    val lastStopOutcome: StateFlow<StopOutcome?> = _lastStopOutcome.asStateFlow()

    // True from startUpload until the user stops the session: what the UI's
    // start/stop and pause/resume controls go by, rather than whether the
    // mic and camera happen to be running.
    private val _isSessionActive = MutableStateFlow(false)
    val isSessionActive: StateFlow<Boolean> = _isSessionActive.asStateFlow()

    val isAudioRecording: StateFlow<Boolean> get() = audioEngine.isRecording
    val isAudioMuted: StateFlow<Boolean> get() = audioEngine.isMuted

    val isVideoRecording: StateFlow<Boolean> get() = videoEngine.isRecording
    val isVideoStarting: StateFlow<Boolean> get() = videoEngine.isStarting
    val isVideoBlanked: StateFlow<Boolean> get() = videoEngine.isBlanked

    inner class LocalBinder : Binder() {
        fun getService(): AppSessionService = this@AppSessionService
    }

    override fun onCreate() {
        super.onCreate()
        wifiConnector = WifiConnector(this, lifecycleScope)
        audioEngine = AudioRecordingEngine(this)
        videoEngine = VideoRecordingEngine(this)
        uploadEngine = UploadEngine(lifecycleScope, wifiState, filesDir)
        startForeground(NOTIFICATION_ID, buildNotification("Waiting to pair..."))
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    fun connectWifi(ssid: String, passphrase: String) {
        wifiConnector.connect(ssid, passphrase) { state ->
            _wifiState.value = state
            updateNotification(
                when (state) {
                    is WifiConnectionState.Idle -> "Waiting to pair..."
                    is WifiConnectionState.Connecting -> "Connecting to \"$ssid\"..."
                    is WifiConnectionState.Connected -> "Connected to \"$ssid\""
                    is WifiConnectionState.Disconnected -> "Disconnected — retrying..."
                },
            )
        }
    }

    fun startAudioCapturing(): Boolean = audioEngine.startCapturing()

    /**
     * "Pauses" (or resumes) the session's audio: the mic keeps recording but
     * silence is uploaded in its place, so the stream has no gap. Ignored
     * without an active session.
     */
    fun setAudioPaused(paused: Boolean) {
        if (_isSessionActive.value) audioEngine.setMuted(paused)
    }

    fun startVideoCapturing(surfaceTexture: SurfaceTexture) = videoEngine.startCapturing(surfaceTexture)

    /**
     * "Pauses" (or resumes) the session's video: the camera keeps recording
     * but black frames are uploaded in its place, so the stream has no gap.
     * Ignored without an active session.
     */
    fun setVideoPaused(paused: Boolean) {
        if (_isSessionActive.value) videoEngine.setBlanked(paused)
    }

    /**
     * Sends `POST /sessions` to the HTTP API on port 8000 of the paired
     * network's own gateway (the hotspot's IP), and returns the session the
     * server started — null otherwise (not connected, unreachable, or the
     * server declined). Callers must not start recording/uploading unless
     * this returns non-null.
     */
    suspend fun requestStartSession(): ServerSession? {
        val network = connectedNetworkOrNull() ?: return null
        val hotspotIp = hotspotIpOrNull(network) ?: return null
        return SessionClient.startSession(network, hotspotIp)
            .onFailure { Log.e(TAG, "Could not start a session", it) }
            .getOrNull()
    }

    /** Starts uploading the current recording to [session]. Call only once audio capture has actually started (needs its PCM file) — video capture, by contrast, is allowed to start later, since [UploadEngine] polls for its scratch file. */
    fun startUpload(session: ServerSession) {
        val pcmFile = audioEngine.currentPcmFile ?: return
        activeSession = session
        _isSessionActive.value = true
        _lastStopOutcome.value = null
        uploadEngine.start(session, pcmFile, { videoEngine.currentVideoFile }, { videoEngine.currentVideoFormat })
    }

    /**
     * Stops recording immediately (the mic/camera stop right away), then lets
     * the already-recorded audio/video finish uploading to the server, and
     * only then stops the session there (`POST /sessions/<id>/stop`) — so
     * nothing captured gets lost even if the connection was mid-outage when
     * the user pressed stop. [onDraining] fires as soon as recording has
     * stopped (e.g. to warn the user not to close the app yet), and
     * [onFinished] (on the main thread) with how stopping the session on the
     * server went, once it's safe to leave.
     */
    fun stopRecordingAndStream(onDraining: () -> Unit, onFinished: (StopOutcome) -> Unit) {
        _isSessionActive.value = false
        videoEngine.stopCapturing()
        audioEngine.stopCapturing()
        if (activeSession == null) {
            // Nothing is uploading (it never started), so there's nothing to
            // wait for: just discard the scratch files.
            audioEngine.finalizeRecording()
            videoEngine.finalizeRecording()
            _lastStopOutcome.value = StopOutcome.NoSession
            onFinished(StopOutcome.NoSession)
            return
        }
        onDraining()
        uploadEngine.finishAndAwaitDrain {
            lifecycleScope.launch {
                val audioUploaded = uploadEngine.audioReceived
                val videoUploaded = uploadEngine.videoReceived
                withContext(Dispatchers.IO) {
                    uploadEngine.stop()
                    audioEngine.finalizeRecording()
                    videoEngine.finalizeRecording()
                }
                val outcome = activeSession?.let { stopServerSession(it, audioUploaded, videoUploaded) }
                    ?: StopOutcome.NoSession
                activeSession = null
                _lastStopOutcome.value = outcome
                onFinished(outcome)
            }
        }
    }

    /**
     * Stops [session] on the server, retrying while it can't be reached, and
     * checks what it holds against what was uploaded. Gives up after
     * [STOP_SESSION_ATTEMPTS] tries, or at once if the server refuses (it
     * doesn't know the session, or another one has started since). Returns
     * how it went, for the UI.
     */
    private suspend fun stopServerSession(session: ServerSession, audioUploaded: Long, videoUploaded: Int): StopOutcome {
        repeat(STOP_SESSION_ATTEMPTS) { attempt ->
            val connected = withTimeoutOrNull(STOP_SESSION_WIFI_WAIT_MS) {
                wifiState.first { it is WifiConnectionState.Connected } as WifiConnectionState.Connected
            }
            if (connected != null) {
                val result = SessionClient.stopSession(connected.network, session)
                val stopped = result.getOrNull()
                if (stopped != null) {
                    val outcome = StopOutcome.Confirmed(
                        sessionId = session.sessionId,
                        audioReceived = stopped.audioReceived,
                        videoReceived = stopped.videoReceived,
                        audioUploaded = audioUploaded,
                        videoUploaded = videoUploaded,
                    )
                    if (outcome.countsMatch) {
                        Log.i(TAG, "Session ${session.sessionId} stopped: $audioUploaded audio bytes, $videoUploaded video chunks")
                    } else {
                        Log.w(TAG, "Session ${session.sessionId} stopped holding ${stopped.audioReceived} audio bytes / ${stopped.videoReceived} video chunks; uploaded $audioUploaded / $videoUploaded")
                    }
                    return outcome
                }
                val error = result.exceptionOrNull()
                if (error is ServerRefusedException) {
                    Log.e(TAG, "Server refused to stop session ${session.sessionId}", error)
                    return StopOutcome.Refused(session.sessionId, error.status, error.message.orEmpty())
                }
                Log.w(TAG, "Could not stop session ${session.sessionId} (attempt ${attempt + 1})", error)
            }
            delay(1_000L shl minOf(attempt, 3))
        }
        Log.e(TAG, "Gave up stopping session ${session.sessionId}")
        return StopOutcome.Unreachable(session.sessionId, STOP_SESSION_ATTEMPTS)
    }

    private fun connectedNetworkOrNull(): Network? =
        (wifiState.value as? WifiConnectionState.Connected)?.network

    private fun hotspotIpOrNull(network: Network): String? {
        val connectivityManager = getSystemService(ConnectivityManager::class.java)
        return connectivityManager.getLinkProperties(network)
            ?.routes
            ?.firstOrNull { it.isDefaultRoute }
            ?.gateway
            ?.hostAddress
    }

    override fun onDestroy() {
        uploadEngine.stop()
        wifiConnector.release()
        audioEngine.stopCapturing()
        audioEngine.finalizeRecording()
        videoEngine.stopCapturing()
        videoEngine.finalizeRecording()
        super.onDestroy()
    }

    private fun buildNotification(text: String): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Device Session", NotificationManager.IMPORTANCE_LOW),
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("sdtech session active")
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
    }
}
