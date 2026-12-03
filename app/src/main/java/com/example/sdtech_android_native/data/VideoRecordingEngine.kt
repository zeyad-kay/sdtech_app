package com.example.sdtech_android_native.data

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "VideoRecordingEngine"

// The camera sensor only streams in its native (landscape) orientation.
// CAPTURE_* sizes the camera's own input; OUTPUT_* (its dimensions swapped)
// sizes the preview and encoder surfaces that receive CameraGlRenderer's
// portrait-oriented result (see its kdoc). This assumes the phone is always
// held upright.
private const val CAPTURE_WIDTH = 1280
private const val CAPTURE_HEIGHT = 720
private const val OUTPUT_WIDTH = CAPTURE_HEIGHT
private const val OUTPUT_HEIGHT = CAPTURE_WIDTH
private const val VIDEO_BIT_RATE = 4_000_000
private const val VIDEO_FRAME_RATE = 30
private const val VIDEO_I_FRAME_INTERVAL = 2 // seconds

// Raw scratch file record layout, one per encoded frame, written back-to-back:
// [8 bytes presentationTimeUs][1 byte isKeyFrame][4 bytes size][size bytes payload]
// Visible to Mp4Chunker (same module, same package), which tails this
// file and must parse the exact same layout.
internal const val VIDEO_RECORD_HEADER_SIZE = 8 + 1 + 4

/**
 * Records video via a raw Camera2 + [MediaCodec] pipeline (not CameraX's
 * high-level `Recorder`), so the encoded H.264 bitstream — and its SPS/PPS —
 * are available the instant the encoder starts producing output.
 *
 * The camera's only capture target is [CameraGlRenderer]'s own
 * camera-facing `SurfaceTexture` — not the live preview or the encoder
 * directly. [CameraGlRenderer] then renders each frame, via OpenGL, to both
 * the preview surface and the encoder's input surface, applying
 * `SurfaceTexture.getTransformMatrix()` explicitly for both. A raw Camera2
 * target surface (like the encoder's) gets no orientation/mirror correction
 * on its own — only a `TextureView` applies that automatically, as part of
 * its own rendering — so without this GL step the encoded video would come
 * out flipped relative to what the on-screen preview shows. CameraX's
 * `Preview` use case isn't used here since it only supports a single output
 * and doesn't expose a way to tap the raw encoded bitstream either.
 *
 * The phone is assumed to always be held upright (portrait). The camera
 * itself still streams at its native landscape size (see
 * [CAPTURE_WIDTH]/[CAPTURE_HEIGHT]), but [CameraGlRenderer]'s preview/encoder
 * output surfaces are sized portrait instead (see
 * [OUTPUT_WIDTH]/[OUTPUT_HEIGHT], the capture size with width/height swapped)
 * — see its kdoc for why no separate rotation step is needed on top of that.
 *
 * Every encoded frame is written to [currentVideoFile], one
 * continuously-growing raw scratch file for the whole session (see
 * [VIDEO_RECORD_HEADER_SIZE]) that [Mp4Chunker] tails byte-by-byte, cutting
 * it into the MP4 chunks [UploadEngine] uploads — so a dropped connection
 * just delays the upload instead of losing frames, with no in-memory frame
 * queue/cap needed. While [isBlanked], the camera keeps running but the
 * preview and encoder get black frames (see [CameraGlRenderer]), so the stream stays
 * continuous — a "pause" the server sees as black video, not a gap.
 * Nothing is kept on the phone: [finalizeRecording]
 * deletes the scratch file once the upload has finished.
 */
class VideoRecordingEngine(private val context: Context) {

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _isStarting = MutableStateFlow(false)
    val isStarting: StateFlow<Boolean> = _isStarting.asStateFlow()

    private val _isBlanked = MutableStateFlow(false)
    val isBlanked: StateFlow<Boolean> = _isBlanked.asStateFlow()

    /** The current session's raw video scratch file — see the class kdoc. Null until [startCapturing] creates it. */
    var currentVideoFile: File? = null

    /**
     * The encoder's output format (with SPS/PPS) for [currentVideoFile]'s
     * frames, known as soon as the encoder starts. Kept after
     * [stopCapturing] until [finalizeRecording], since [Mp4Chunker] may still
     * be muxing the scratch file's backlog by then.
     */
    @Volatile
    var currentVideoFormat: MediaFormat? = null
        private set

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var codec: MediaCodec? = null
    private var drainThread: Thread? = null
    private val shouldDrain = AtomicBoolean(false)

    // Owns the EGL context that corrects orientation/mirroring before both
    // the preview and the encoder ever see a frame — see CameraGlRenderer's
    // kdoc. All GL/EGL calls for glRenderer happen on this thread.
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var glRenderer: CameraGlRenderer? = null

    @SuppressLint("MissingPermission") // caller verifies CAMERA before calling
    fun startCapturing(previewSurfaceTexture: SurfaceTexture) {
        if (_isRecording.value || _isStarting.value) return
        _isStarting.value = true

        try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.first()

            previewSurfaceTexture.setDefaultBufferSize(OUTPUT_WIDTH, OUTPUT_HEIGHT)
            val previewSurface = Surface(previewSurfaceTexture)

            val encoder = createEncoder()
            codec = encoder
            val encoderSurface = encoder.createInputSurface()
            encoder.start()

            currentVideoFormat = null
            _isBlanked.value = false
            val scratchFile = generateVideoScratchFile()
            currentVideoFile = scratchFile

            shouldDrain.set(true)
            drainThread = Thread({ runDrainLoop(encoder, scratchFile) }, "VideoDrainThread").apply { start() }

            val cameraSurface = startGlRenderer(previewSurface, encoderSurface)

            cameraThread = HandlerThread("VideoCameraThread").apply { start() }
            cameraHandler = Handler(cameraThread!!.looper)

            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        cameraDevice = camera
                        openCaptureSession(camera, cameraSurface)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        cameraDevice = null
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.e(TAG, "Camera error: $error")
                        camera.close()
                        cameraDevice = null
                        _isStarting.value = false
                    }
                },
                cameraHandler,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error starting video recording", e)
            stopCapturing()
        }
    }

    /**
     * Spins up [glThread]/[glRenderer] and returns the camera-facing
     * [Surface] the camera should actually target — see [CameraGlRenderer]'s
     * kdoc. Synchronous (blocks up to 2s) because the caller needs that
     * surface before it can open the camera.
     */
    private fun startGlRenderer(previewSurface: Surface, encoderSurface: Surface): Surface {
        val thread = HandlerThread("VideoGlThread").apply { start() }
        glThread = thread
        val handler = Handler(thread.looper)
        glHandler = handler

        val latch = CountDownLatch(1)
        var initError: Exception? = null
        var cameraSurface: Surface? = null
        handler.post {
            try {
                val renderer = CameraGlRenderer(
                    previewSurface,
                    encoderSurface,
                    cameraWidth = CAPTURE_WIDTH,
                    cameraHeight = CAPTURE_HEIGHT,
                    outputWidth = OUTPUT_WIDTH,
                    outputHeight = OUTPUT_HEIGHT,
                    blankOutput = { _isBlanked.value },
                )
                glRenderer = renderer
                renderer.cameraSurfaceTexture.setOnFrameAvailableListener({ renderer.drawFrame() }, handler)
                cameraSurface = renderer.cameraInputSurface
            } catch (e: Exception) {
                initError = e
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(2, TimeUnit.SECONDS)) throw IllegalStateException("Timed out initializing GL renderer")
        initError?.let { throw it }
        return cameraSurface ?: throw IllegalStateException("GL renderer did not produce a camera surface")
    }

    private fun openCaptureSession(camera: CameraDevice, cameraSurface: Surface) {
        try {
            camera.createCaptureSession(
                listOf(cameraSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(cameraSurface)
                        }
                        session.setRepeatingRequest(request.build(), null, cameraHandler)
                        _isRecording.value = true
                        _isStarting.value = false
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "Camera capture session configuration failed")
                        _isStarting.value = false
                    }
                },
                cameraHandler,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error creating capture session", e)
            _isStarting.value = false
        }
    }

    fun stopCapturing() {
        try {
            captureSession?.stopRepeating()
        } catch (_: Exception) {
        }
        captureSession?.close()
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null

        shouldDrain.set(false)
        drainThread?.join(2_000)
        drainThread = null

        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null

        stopGlRenderer()

        _isRecording.value = false
        _isStarting.value = false
        _isBlanked.value = false
    }

    /** Sends black frames in place of the camera's while [blanked], without stopping it. */
    fun setBlanked(blanked: Boolean) {
        _isBlanked.value = blanked
    }

    /**
     * Discards [currentVideoFile] — call once nothing else needs to read it
     * (i.e. once [UploadEngine] has confirmed it finished uploading it; see
     * [AudioRecordingEngine.finalizeRecording], which this mirrors).
     */
    fun finalizeRecording() {
        currentVideoFile?.delete()
        currentVideoFile = null
        currentVideoFormat = null
    }

    /** Releases [glRenderer] on [glThread] itself — EGL/GL calls must happen on the thread that owns the context — then tears the thread down. */
    private fun stopGlRenderer() {
        val handler = glHandler
        if (handler != null) {
            val latch = CountDownLatch(1)
            handler.post {
                try {
                    glRenderer?.release()
                } catch (e: Exception) {
                    Log.e(TAG, "Error releasing GL renderer", e)
                } finally {
                    glRenderer = null
                    latch.countDown()
                }
            }
            latch.await(2, TimeUnit.SECONDS)
        }
        glThread?.quitSafely()
        glThread = null
        glHandler = null
    }

    private fun createEncoder(): MediaCodec {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, OUTPUT_WIDTH, OUTPUT_HEIGHT).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BIT_RATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, VIDEO_FRAME_RATE)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, VIDEO_I_FRAME_INTERVAL)
            // Requests the encoder not reorder frames (no B-frames) — needed so
            // decode order matches presentation order on the consuming side
            // (e.g. feeding frames to a neural net in order as they arrive),
            // not just for low latency.
            setInteger(MediaFormat.KEY_LATENCY, 1)
        }
        return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
    }

    /**
     * Runs on [drainThread]: pulls encoded output from the encoder, writes it
     * to [scratchFile] for [Mp4Chunker] to tail live.
     */
    private fun runDrainLoop(encoder: MediaCodec, scratchFile: File) {
        val bufferInfo = MediaCodec.BufferInfo()

        try {
            DataOutputStream(BufferedOutputStream(FileOutputStream(scratchFile))).use { rawOut ->
                while (shouldDrain.get()) {
                    val outputIndex = try {
                        encoder.dequeueOutputBuffer(bufferInfo, 10_000)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error dequeuing encoder output — stopping capture", e)
                        failCapture()
                        break
                    }

                    when {
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            currentVideoFormat = encoder.outputFormat
                        }

                        outputIndex >= 0 -> {
                            if (bufferInfo.size > 0 && bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                val outputBuffer = encoder.getOutputBuffer(outputIndex)
                                if (outputBuffer != null) {
                                    val isKeyFrame = bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                                    outputBuffer.position(bufferInfo.offset)
                                    outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                                    val frameBytes = ByteArray(bufferInfo.size)
                                    outputBuffer.get(frameBytes)

                                    writeRawFrame(rawOut, frameBytes, bufferInfo.presentationTimeUs, isKeyFrame)
                                }
                            }
                            encoder.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error writing video scratch file", e)
        }
    }

    /** Appends one [VIDEO_RECORD_HEADER_SIZE]-prefixed record to the scratch file — flushed immediately so [Mp4Chunker]'s concurrent tailing reader sees it promptly. */
    private fun writeRawFrame(out: DataOutputStream, frameBytes: ByteArray, presentationTimeUs: Long, isKeyFrame: Boolean) {
        out.writeLong(presentationTimeUs)
        out.writeBoolean(isKeyFrame)
        out.writeInt(frameBytes.size)
        out.write(frameBytes)
        out.flush()
    }

    /**
     * Called from [drainThread] itself when the encoder output queue dies
     * unexpectedly. Without this, the drain thread would just exit while the
     * camera session, encoder, and [CameraGlRenderer] stay alive — the
     * encoder's now-undrained input surface fills up, which stalls
     * [CameraGlRenderer.drawFrame]'s `eglSwapBuffers` to it, which in turn
     * stops it calling `updateTexImage()` on the camera-facing
     * `SurfaceTexture` — and that backs up all the way to the camera's own
     * capture request, freezing the live preview too, with no way to recover
     * short of restarting the app. Runs [stopCapturing] on a fresh thread
     * since it joins [drainThread], which would deadlock if called from the
     * drain thread itself.
     */
    private fun failCapture() {
        if (!shouldDrain.compareAndSet(true, false)) return
        Thread({ stopCapturing() }, "VideoCaptureFailureThread").start()
    }

    private fun generateVideoScratchFile(): File {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return File(context.filesDir, "video_scratch_$timestamp.raw")
    }
}
