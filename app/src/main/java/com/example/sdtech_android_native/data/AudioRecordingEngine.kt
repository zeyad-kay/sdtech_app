package com.example.sdtech_android_native.data

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "AudioRecordingEngine"
private const val SAMPLE_RATE = 16000
private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
private const val AUDIO_ENCODING = AudioFormat.ENCODING_PCM_16BIT

/**
 * Captures audio continuously to a single raw-PCM scratch file for the whole
 * recording session (one [AudioRecord] stream, running uninterrupted from
 * start to stop), for [AdtsAacEncoder] to encode for upload as it grows.
 * While [isMuted], the microphone keeps running but silence is written in
 * place of what it hears, so the stream stays continuous and in step with
 * the video (a "pause" the server sees as silence, not a gap).
 *
 * Nothing is kept on the phone: [stopCapturing] only stops the microphone,
 * since [UploadEngine] may still be encoding and uploading the backlog, and
 * [finalizeRecording] deletes the scratch file once it has finished.
 *
 * Hosted by [com.example.sdtech_android_native.session.AppSessionService]
 * (a foreground service) rather than a ViewModel, so capture keeps running
 * independent of the Activity's lifecycle — background mic access is
 * otherwise revoked by the platform once the app leaves the foreground.
 */
class AudioRecordingEngine(private val context: Context) {

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _isMuted = MutableStateFlow(false)
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    /** The current session's raw-PCM scratch file, set for the lifetime of one recording, for [AdtsAacEncoder] to tail. */
    var currentPcmFile: File? = null
        private set

    private var captureThread: Thread? = null
    private val shouldRecord = AtomicBoolean(false)

    @SuppressLint("MissingPermission") // caller verifies RECORD_AUDIO before calling
    fun startCapturing(): Boolean {
        if (_isRecording.value) return true

        val minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_ENCODING)
        if (minBufferSize <= 0) {
            Log.e(TAG, "AudioRecord.getMinBufferSize failed: $minBufferSize")
            return false
        }

        val audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            CHANNEL_CONFIG,
            AUDIO_ENCODING,
            minBufferSize * 4,
        )
        if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialize")
            audioRecord.release()
            return false
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val pcmFile = File(context.filesDir, "audio_scratch_$timestamp.pcm")

        currentPcmFile = pcmFile
        _isMuted.value = false
        shouldRecord.set(true)
        audioRecord.startRecording()

        captureThread = Thread({ runCaptureLoop(audioRecord, minBufferSize, pcmFile) }, "AudioCaptureThread").apply {
            start()
        }

        _isRecording.value = true
        return true
    }

    /** Writes silence in place of what the microphone hears while [muted], without stopping it. */
    fun setMuted(muted: Boolean) {
        _isMuted.value = muted
    }

    /** Stops the microphone. The scratch file stays on disk — call [finalizeRecording] once nothing else needs to read it. */
    fun stopCapturing() {
        shouldRecord.set(false)
        captureThread?.join(2_000)
        captureThread = null
        _isRecording.value = false
        _isMuted.value = false
    }

    /** Deletes the scratch file. Call once recording has stopped and [UploadEngine] has finished with it. */
    fun finalizeRecording() {
        if (_isRecording.value) return
        currentPcmFile?.delete()
        currentPcmFile = null
    }

    /** Runs on [captureThread]: owns the single continuous [AudioRecord] stream for the whole session, streaming raw PCM straight to [pcmFile]. */
    private fun runCaptureLoop(audioRecord: AudioRecord, minBufferSize: Int, pcmFile: File) {
        val readBuffer = ByteArray(minBufferSize)

        try {
            BufferedOutputStream(FileOutputStream(pcmFile)).use { out ->
                while (shouldRecord.get()) {
                    val read = audioRecord.read(readBuffer, 0, readBuffer.size)
                    if (read <= 0) {
                        if (read < 0) Log.e(TAG, "AudioRecord.read error code: $read")
                        continue
                    }
                    // Still read while muted, so the stream keeps real time; just write zeros.
                    if (_isMuted.value) readBuffer.fill(0, 0, read)
                    out.write(readBuffer, 0, read)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in audio capture loop", e)
        } finally {
            try {
                audioRecord.stop()
            } catch (_: Exception) {
            }
            audioRecord.release()
        }
    }
}
