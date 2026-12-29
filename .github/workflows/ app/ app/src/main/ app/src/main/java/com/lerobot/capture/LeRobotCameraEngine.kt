package com.lerobot.capture

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.*
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.view.Surface
import com.google.ar.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.EnumSet

class LeRobotCameraEngine(private val context: Context) {

    companion object {
        const val WIDTH = 1280
        const val HEIGHT = 720
        const val FPS = 30
        const val BITRATE = 12_000_000 // 12 Mbps
        const val KEYFRAME_INTERVAL_FRAMES = 2
    }

    private var arSession: Session? = null
    private var sharedCamera: SharedCamera? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null

    private var mediaCodec: MediaCodec? = null
    private var mediaMuxer: MediaMuxer? = null
    private var encoderSurface: Surface? = null
    private var videoTrackIndex = -1
    private var muxerStarted = false

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    @Volatile var isRecording = false
        private set

    private var frameIndex = 0
    private var startTimestampNs = 0L
    private val framesJson = JSONArray()
    private var currentEpisodeDir: File? = null

    fun startBackgroundThread() {
        backgroundThread = HandlerThread("LeRobotCamThread").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        backgroundThread?.join()
        backgroundThread = null
        backgroundHandler = null
    }

    @SuppressLint("MissingPermission")
    fun openCameraAndAR(previewSurface: Surface) {
        arSession = Session(context, EnumSet.of(Session.Feature.SHARED_CAMERA))
        sharedCamera = arSession!!.sharedCamera

        val config = Config(arSession).apply {
            focusMode = Config.FocusMode.FIXED // Lock focus
            updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
        }
        arSession!!.configure(config)

        // Force 1280x720 @ 30 FPS on primary back camera
        val filter = CameraConfigFilter(arSession).apply {
            targetFps = EnumSet.of(CameraConfig.TargetFps.TARGET_FPS_30)
            facingDirection = CameraConfig.FacingDirection.BACK
        }
        val selectedConfig = arSession!!.getSupportedCameraConfigs(filter).firstOrNull {
            it.imageSize.width == WIDTH && it.imageSize.height == HEIGHT
        }
        if (selectedConfig != null) {
            arSession!!.cameraConfig = selectedConfig
        }

        val cameraId = arSession!!.cameraConfig.cameraId
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

        val wrappedCallback = sharedCamera!!.createARDeviceStateCallback(
            object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    createCaptureSession(previewSurface)
                }
                override fun onDisconnected(device: CameraDevice) { device.close() }
                override fun onError(device: CameraDevice, error: Int) { device.close() }
            },
            backgroundHandler
        )

        cameraManager.openCamera(cameraId, wrappedCallback, backgroundHandler)
    }

    private fun createCaptureSession(previewSurface: Surface) {
        val surfaces = mutableListOf(previewSurface)
        surfaces.addAll(sharedCamera!!.arCoreSurfaces)
        encoderSurface?.let { surfaces.add(it) }

        val sessionCallback = sharedCamera!!.createARSessionStateCallback(
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    updateRepeatingRequest(previewSurface)
                    arSession?.resume()
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {}
            },
            backgroundHandler
        )

        cameraDevice?.createCaptureSession(surfaces, sessionCallback, backgroundHandler)
    }

    private fun updateRepeatingRequest(previewSurface: Surface) {
        val builder = cameraDevice?.createCaptureRequest(CameraDevice.TEMPLATE_RECORD) ?: return
        builder.addTarget(previewSurface)
        sharedCamera?.arCoreSurfaces?.forEach { builder.addTarget(it) }
        encoderSurface?.let { builder.addTarget(it) }

        // STRICT HARDWARE LOCKS FOR ROBOTICS DATA QUALITY
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(FPS, FPS)) // Locked 30 FPS CFR
        builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1.0f)                     // Locked 1.0x (No zoom/wide)
        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF) // Locked Focus
        builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, 1.5f)                    // Fixed ~0.65m workspace focus
        builder.set(CaptureRequest.CONTROL_AE_LOCK, true)                        // Locked Exposure
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, true)                       // Locked White Balance

        captureSession?.setRepeatingRequest(builder.build(), null, backgroundHandler)
    }

    fun startRecording(episodeDir: File, previewSurface: Surface) {
        currentEpisodeDir = episodeDir
        episodeDir.mkdirs()

        val videoDir = File(episodeDir, "videos/chunk-000/observation.images.phone").apply { mkdirs() }
        val videoFile = File(videoDir, "episode_000000.mp4")

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1) // Base 1s; we force keyframe every 2 frames below
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
        }

        mediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoderSurface = createInputSurface()
            start()
        }

        mediaMuxer = MediaMuxer(videoFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        videoTrackIndex = -1
        muxerStarted = false

        frameIndex = 0
        startTimestampNs = 0L
        while (framesJson.length() > 0) framesJson.remove(0)

        // Rebind session to include encoderSurface
        captureSession?.close()
        createCaptureSession(previewSurface)
        isRecording = true
    }

    fun pollFrameTelemetry() {
        if (!isRecording) return
        val session = arSession ?: return

        try {
            val frame = session.update()
            if (frame.camera.trackingState != TrackingState.TRACKING) return

            if (startTimestampNs == 0L) startTimestampNs = frame.timestamp
            val relTimeSec = (frame.timestamp - startTimestampNs) / 1_000_000_000.0

            // Force H.264 Keyframe (IDR) every 2 frames (Keyframe interval = 2)
            if (frameIndex % KEYFRAME_INTERVAL_FRAMES == 0) {
                val params = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                }
                mediaCodec?.setParameters(params)
            }

            drainEncoder(endOfStream = false)

            // Log 6-DoF Pose [x, y, z, qx, qy, qz, qw]
            val pose = frame.camera.pose
            val stateArray = JSONArray(listOf(
                pose.tx(), pose.ty(), pose.tz(),
                pose.qx(), pose.qy(), pose.qz(), pose.qw()
            ))

            framesJson.put(JSONObject().apply {
                put("episode_index", 0)
                put("frame_index", frameIndex)
                put("timestamp", relTimeSec)
                put("observation.state", stateArray)
            })
            frameIndex++
        } catch (_: Exception) {}
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val codec = mediaCodec ?: return
        val muxer = mediaMuxer ?: return
        if (endOfStream) codec.signalEndOfInputStream()

        val bufferInfo = MediaCodec.BufferInfo()
        while (true) {
            val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 0)
            if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) break
            } else if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                videoTrackIndex = muxer.addTrack(codec.outputFormat)
                muxer.start()
                muxerStarted = true
            } else if (outputIndex >= 0) {
                val encodedData = codec.getOutputBuffer(outputIndex) ?: continue
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    bufferInfo.size = 0
                }
                if (bufferInfo.size > 0 && muxerStarted) {
                    encodedData.position(bufferInfo.offset)
                    encodedData.limit(bufferInfo.offset + bufferInfo.size)
                    muxer.writeSampleData(videoTrackIndex, encodedData, bufferInfo)
                }
                codec.releaseOutputBuffer(outputIndex, false)
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            }
        }
    }


    fun stopRecording(taskName: String, previewSurface: Surface): File? {
if (!isRecording) return null
isRecording = false
drainEncoder(endOfStream = true)
mediaCodec?.stop()
mediaCodec?.release()
mediaCodec = null
if (muxerStarted) {
mediaMuxer?.stop()
}
mediaMuxer?.release()
mediaMuxer = null
encoderSurface = null
// Restart preview without encoder surface
captureSession?.close()
createCaptureSession(previewSurface)
val dir = currentEpisodeDir ?: return null
writeLeRobotMetadata(dir, taskName)
return dir
}
private fun writeLeRobotMetadata(episodeDir: File, taskName: String) {
// Compute delta actions: action[t] = state[t+1] - state[t]
for (i in 0 until framesJson.length()) {
val currObj = framesJson.getJSONObject(i)
val currState = currObj.getJSONArray("observation.state")
val nextState = if (i + 1 < framesJson.length()) {
framesJson.getJSONObject(i + 1).getJSONArray("observation.state")
} else {
currState
}
val actionArray = JSONArray()
for (j in 0 until 7) {
actionArray.put(nextState.getDouble(j) - currState.getDouble(j))
}
currObj.put("action", actionArray)
}
val intrinsics = try { arSession?.update()?.camera?.imageIntrinsics } catch (_: Exception) { null }
val metaDir = File(episodeDir, "meta").apply { mkdirs() }
val infoJson = JSONObject().apply {
put("codebase_version", "v3.0")
put("fps", FPS)
put("total_episodes", 1)
put("total_frames", frameIndex)
put("task", taskName)
put("video_encoding", JSONObject().apply {
put("codec", "avc1")
put("resolution", "${WIDTH}x${HEIGHT}")
put("keyframe_interval", KEYFRAME_INTERVAL_FRAMES)
put("cfr", true)
})
put("camera_intrinsics", JSONObject().apply {
put("fx", intrinsics?.focalLength?.get(0) ?: 0f)
put("fy", intrinsics?.focalLength?.get(1) ?: 0f)
put("cx", intrinsics?.principalPoint?.get(0) ?: 0f)
put("cy", intrinsics?.principalPoint?.get(1) ?: 0f)
})
}
File(metaDir, "info.json").writeText(infoJson.toString(2))
val dataDir = File(episodeDir, "data/chunk-000").apply { mkdirs() }
File(dataDir, "episode_000000_telemetry.json").writeText(framesJson.toString())
}
}


