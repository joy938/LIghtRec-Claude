package com.joy.lightrec

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import android.widget.Toast
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecorderService : Service() {

    companion object {
        const val ACTION_STOP = "com.joy.lightrec.STOP"
        @Volatile var recording = false
        private const val CHANNEL = "rec"
        private const val NID = 1
        private const val RATE = 44100
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var vEnc: MediaCodec? = null
    private var aEnc: MediaCodec? = null
    private var surface: Surface? = null
    private var playRec: AudioRecord? = null
    private var micRec: AudioRecord? = null
    private var mux: Mux? = null
    private var pfd: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var vThread: Thread? = null
    private var aThread: Thread? = null

    @Volatile private var running = false
    private var baseUs = 0L
    private var vTrack = -1
    private var aTrack = -1
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        if (intent.action == ACTION_STOP) { stopRecording(); return START_NOT_STICKY }
        if (recording) return START_NOT_STICKY

        val code = intent.getIntExtra("code", 0)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>("data")
        val fps = intent.getIntExtra("fps", 30)
        val audio = intent.getIntExtra("audio", 0)
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        startFg(audio != 2)
        try {
            startRecording(code, data, fps, audio)
        } catch (e: Exception) {
            fail(e)
        }
        return START_NOT_STICKY
    }

    // ---------- ফোরগ্রাউন্ড নোটিফিকেশন ----------
    private fun startFg(useMic: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Recording", NotificationManager.IMPORTANCE_LOW))
        val stopPi = PendingIntent.getService(
            this, 0, Intent(this, RecorderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_pause), "⏹ থামান", stopPi
        ).build()
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_busy)
            .setContentTitle("রেকর্ড চলছে")
            .setContentText("থামাতে নিচের বাটন চাপুন")
            .setOngoing(true)
            .addAction(stopAction)
            .build()
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (useMic && Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        startForeground(NID, n, type)
    }

    // ---------- রেকর্ড শুরু ----------
    @SuppressLint("MissingPermission")
    private fun startRecording(code: Int, data: Intent, fps: Int, audio: Int) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val proj = mpm.getMediaProjection(code, data)
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopRecording() }
        }, main)

        // স্ক্রিনের মাপ (ছোট দিক সর্বোচ্চ 1080, ১৬-এর গুণিতক)
        val dm = realMetrics()
        val sc = minOf(1f, 1080f / minOf(dm.widthPixels, dm.heightPixels))
        val w = ((dm.widthPixels * sc).toInt() / 16 * 16).coerceAtLeast(16)
        val h = ((dm.heightPixels * sc).toInt() / 16 * 16).coerceAtLeast(16)

        // আউটপুট ফাইল: Movies/LightRec
        val name = "rec-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".mp4"
        val cv = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/LightRec")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val u = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
            ?: throw IllegalStateException("ফাইল বানানো যায়নি")
        uri = u
        val p = contentResolver.openFileDescriptor(u, "rw") ?: throw IllegalStateException("ফাইল খোলা যায়নি")
        pfd = p
        val muxer = MediaMuxer(p.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        mux = Mux(muxer, if (audio == 2) 1 else 2) { finishFile() }

        // ভিডিও এনকোডার (H.264)
        val vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, if (fps >= 60) 10_000_000 else 6_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            setFloat("max-fps-to-encoder", fps.toFloat())
        }
        val ve = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        ve.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        surface = ve.createInputSurface()
        ve.start()
        vEnc = ve

        // অডিও
        if (audio != 2) {
            val stereo = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val minStereo = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            playRec = AudioRecord.Builder()
                .setAudioFormat(stereo)
                .setAudioPlaybackCaptureConfig(cfg)
                .setBufferSizeInBytes(maxOf(minStereo * 2, 16384))
                .build()
            if (audio == 1) {
                val minMono = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                micRec = AudioRecord(
                    MediaRecorder.AudioSource.MIC, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minMono * 2, 8192)
                )
            }
            val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            val ae = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            ae.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            ae.start()
            aEnc = ae
        }

        baseUs = System.nanoTime() / 1000
        running = true
        display = proj.createVirtualDisplay(
            "lightrec", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null
        )
        vThread = Thread { drainVideo() }.also { it.start() }
        if (audio != 2) aThread = Thread { audioLoop() }.also { it.start() }
        recording = true
    }

    @Suppress("DEPRECATION")
    private fun realMetrics(): DisplayMetrics {
        val dm = DisplayMetrics()
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        wm.defaultDisplay.getRealMetrics(dm)
        return dm
    }

    // ---------- ভিডিও ডেটা ফাইলে লেখা ----------
    private fun drainVideo() {
        val ve = vEnc ?: return
        val m = mux ?: return
        val info = MediaCodec.BufferInfo()
        var first = -1L
        var offset = 0L
        var last = -1L
        try {
            while (true) {
                val i = ve.dequeueOutputBuffer(info, 10_000)
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    vTrack = m.addTrack(ve.outputFormat)
                } else if (i >= 0) {
                    val buf = ve.getOutputBuffer(i)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && buf != null && vTrack >= 0) {
                        if (first < 0) {
                            first = info.presentationTimeUs
                            offset = System.nanoTime() / 1000 - baseUs
                        }
                        var pts = info.presentationTimeUs - first + offset
                        if (pts <= last) pts = last + 1
                        last = pts
                        info.presentationTimeUs = pts
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        m.write(vTrack, buf, info)
                    }
                    ve.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } catch (_: Exception) {
        }
        m.trackDone()
    }

    // ---------- অডিও: ফোনের আওয়াজ (+ মাইক) মিক্স করে AAC ----------
    private fun audioLoop() {
        val ae = aEnc ?: return
        val m = mux ?: return
        val play = playRec ?: return
        val mic = micRec
        val frames = 1024
        val pcm = ShortArray(frames * 2)
        val micPcm = ShortArray(frames)
        val info = MediaCodec.BufferInfo()
        val chunkUs = frames * 1_000_000L / RATE
        var offsetUs = -1L
        var sent = 0L
        var lastPts = 0L
        try {
            play.startRecording()
            mic?.startRecording()
            while (running) {
                readFully(play, pcm)
                if (mic != null) {
                    readFully(mic, micPcm)
                    for (k in 0 until frames) {
                        val s = micPcm[k].toInt()
                        pcm[2 * k] = (pcm[2 * k] + s).coerceIn(-32768, 32767).toShort()
                        pcm[2 * k + 1] = (pcm[2 * k + 1] + s).coerceIn(-32768, 32767).toShort()
                    }
                }
                val wall = System.nanoTime() / 1000 - baseUs - chunkUs
                if (offsetUs < 0) offsetUs = wall
                var pts = offsetUs + sent * 1_000_000L / RATE
                if (wall - pts > 200_000) { offsetUs += wall - pts; pts = wall }
                sent += frames
                lastPts = pts

                drainAudio(ae, m, info, false)
                val idx = ae.dequeueInputBuffer(20_000)
                if (idx >= 0) {
                    val bb = ae.getInputBuffer(idx)!!
                    bb.clear()
                    bb.order(ByteOrder.LITTLE_ENDIAN)
                    bb.asShortBuffer().put(pcm)
                    ae.queueInputBuffer(idx, 0, pcm.size * 2, pts, 0)
                }
            }
        } catch (_: Exception) {
        }
        try { play.stop() } catch (_: Exception) { }
        try { mic?.stop() } catch (_: Exception) { }
        try {
            val idx = ae.dequeueInputBuffer(200_000)
            if (idx >= 0) ae.queueInputBuffer(idx, 0, 0, lastPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drainAudio(ae, m, info, true)
        } catch (_: Exception) {
        }
        m.trackDone()
    }

    private fun readFully(r: AudioRecord, buf: ShortArray) {
        var off = 0
        while (off < buf.size && running) {
            val n = r.read(buf, off, buf.size - off)
            if (n < 0) break
            if (n == 0) Thread.sleep(5) else off += n
        }
        if (off < buf.size) java.util.Arrays.fill(buf, off, buf.size, 0.toShort())
    }

    private fun drainAudio(ae: MediaCodec, m: Mux, info: MediaCodec.BufferInfo, untilEos: Boolean) {
        var waited = 0
        while (true) {
            val i = ae.dequeueOutputBuffer(info, if (untilEos) 10_000 else 0)
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                aTrack = m.addTrack(ae.outputFormat)
            } else if (i == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!untilEos) return
                if (++waited > 300) return
            } else if (i >= 0) {
                val b = ae.getOutputBuffer(i)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                if (info.size > 0 && b != null && aTrack >= 0) {
                    b.position(info.offset)
                    b.limit(info.offset + info.size)
                    m.write(aTrack, b, info)
                }
                ae.releaseOutputBuffer(i, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            }
        }
    }

    // ---------- থামানো ----------
    @Synchronized
    private fun stopRecording() {
        if (!recording) {
            if (!running) stopSelf()
            return
        }
        recording = false
        running = false
        Thread {
            safe { display?.release() }
            safe { projection?.stop() }
            safe { vEnc?.signalEndOfInputStream() }
            safe { vThread?.join(5000) }
            safe { aThread?.join(5000) }
            safe { vEnc?.stop() }; safe { vEnc?.release() }
            safe { aEnc?.stop() }; safe { aEnc?.release() }
            safe { surface?.release() }
            safe { playRec?.release() }; safe { micRec?.release() }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }.start()
    }

    private fun finishFile() {
        safe { pfd?.close() }
        safe {
            uri?.let {
                val cv = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                contentResolver.update(it, cv, null, null)
            }
        }
        main.post { Toast.makeText(applicationContext, "সেভ হয়েছে: Movies/LightRec", Toast.LENGTH_LONG).show() }
    }

    private fun fail(e: Exception) {
        main.post { Toast.makeText(applicationContext, "রেকর্ড শুরু করা যায়নি: " + e.message, Toast.LENGTH_LONG).show() }
        recording = false
        running = false
        safe { display?.release() }
        safe { projection?.stop() }
        safe { vEnc?.release() }
        safe { aEnc?.release() }
        safe { surface?.release() }
        safe { playRec?.release() }
        safe { micRec?.release() }
        safe { pfd?.close() }
        safe { uri?.let { contentResolver.delete(it, null, null) } }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private inline fun safe(block: () -> Unit) {
        try { block() } catch (_: Exception) { }
    }
}
