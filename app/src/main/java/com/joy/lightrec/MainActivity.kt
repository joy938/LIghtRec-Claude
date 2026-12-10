package com.joy.lightrec

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var rgFps: RadioGroup
    private lateinit var rgAudio: RadioGroup
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var tvStatus: TextView
    private val ui = Handler(Looper.getMainLooper())

    private val reqPerm = 1
    private val reqCapture = 2

    // 0 = শুধু ফোনের আওয়াজ, 1 = ফোন + মাইক, 2 = আওয়াজ ছাড়া
    private fun audioMode(): Int = when (rgAudio.checkedRadioButtonId) {
        R.id.aBoth -> 1
        R.id.aNone -> 2
        else -> 0
    }

    private fun fps(): Int = if (rgFps.checkedRadioButtonId == R.id.fps60) 60 else 30

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        rgFps = findViewById(R.id.rgFps)
        rgAudio = findViewById(R.id.rgAudio)
        btnStart = findViewById(R.id.btnStart)
        btnStop = findViewById(R.id.btnStop)
        tvStatus = findViewById(R.id.tvStatus)

        btnStart.setOnClickListener { begin() }
        btnStop.setOnClickListener {
            startService(Intent(this, RecorderService::class.java).setAction(RecorderService.ACTION_STOP))
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            val rec = RecorderService.recording
            btnStart.isEnabled = !rec
            btnStop.isEnabled = rec
            ui.postDelayed(this, 500)
        }
    }

    override fun onResume() { super.onResume(); ui.post(poll) }
    override fun onPause() { super.onPause(); ui.removeCallbacks(poll) }

    private fun begin() {
        val need = ArrayList<String>()
        if (audioMode() != 2 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), reqPerm) else askCapture()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code != reqPerm) return
        if (audioMode() != 2 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "আওয়াজ রেকর্ডের জন্য মাইক্রোফোনের অনুমতি লাগবে", Toast.LENGTH_LONG).show()
            return
        }
        askCapture()
    }

    private fun askCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != reqCapture) return
        if (resultCode == RESULT_OK && data != null) {
            val i = Intent(this, RecorderService::class.java)
                .putExtra("code", resultCode)
                .putExtra("data", data)
                .putExtra("fps", fps())
                .putExtra("audio", audioMode())
            startForegroundService(i)
            moveTaskToBack(true)
        } else {
            Toast.makeText(this, "স্ক্রিন রেকর্ডের অনুমতি দেওয়া হয়নি", Toast.LENGTH_SHORT).show()
        }
    }
}
