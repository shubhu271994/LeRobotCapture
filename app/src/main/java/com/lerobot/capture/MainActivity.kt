package com.lerobot.capture

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : AppCompatActivity() {

    private lateinit var cameraEngine: LeRobotCameraEngine
    private lateinit var surfaceView: SurfaceView
    private lateinit var recordBtn: Button
    private lateinit var statusText: TextView
    private lateinit var taskInput: EditText

    private val uiHandler = Handler(Looper.getMainLooper())
    private val telemetryLoop = object : Runnable {
        override fun run() {
            if (cameraEngine.isRecording) {
                cameraEngine.pollFrameTelemetry()
            }
            uiHandler.postDelayed(this, 10)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cameraEngine = LeRobotCameraEngine(this)

        val root = FrameLayout(this)

        surfaceView = SurfaceView(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(Color.parseColor("#66000000"))
        }

        statusText = TextView(this).apply {
            text = "LOCKED: 1280x720 | 30 FPS CFR | H.264 (avc1) | GOP=2 | 1.0x"
            setTextColor(Color.GREEN)
            textSize = 14f
        }

        taskInput = EditText(this).apply {
            setText("Pick and place object")
            setTextColor(Color.WHITE)
            hint = "Enter task description"
        }

        recordBtn = Button(this).apply {
            text = "START RECORDING"
            setBackgroundColor(Color.parseColor("#1976D2"))
            setTextColor(Color.WHITE)
            setOnClickListener { toggleRecording() }
        }

        overlay.addView(statusText)
        overlay.addView(taskInput)
        overlay.addView(recordBtn)

        val overlayParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        )
        root.addView(overlay, overlayParams)
        setContentView(root)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 100)
        } else {
            setupSurface()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            setupSurface()
        }
    }

    private fun setupSurface() {
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                cameraEngine.startBackgroundThread()
                cameraEngine.openCameraAndAR(holder.surface)
                uiHandler.post(telemetryLoop)
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                uiHandler.removeCallbacks(telemetryLoop)
                cameraEngine.stopBackgroundThread()
            }
        })
    }

    private fun toggleRecording() {
        val surface = surfaceView.holder.surface
        if (!cameraEngine.isRecording) {
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outDir = File(getExternalFilesDir(null), "lerobot_episodes/ep_$timestamp")
            cameraEngine.startRecording(outDir, surface)
            recordBtn.text = "STOP & SAVE EPISODE"
            recordBtn.setBackgroundColor(Color.RED)
            statusText.text = "RECORDING... Keep workspace in view"
        } else {
            val savedDir = cameraEngine.stopRecording(taskInput.text.toString(), surface)
            recordBtn.text = "START RECORDING"
            recordBtn.setBackgroundColor(Color.parseColor("#1976D2"))
            statusText.text = "SAVED: ${savedDir?.absolutePath}"
            Toast.makeText(this, "Saved LeRobot episode!", Toast.LENGTH_LONG).show()
        }
    }
}
