package com.example.invaderwatcher

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class CaptureService : Service() {
    companion object {
        const val SCALE = 0.5f          // downscale for speed (templates are scaled the same)
        const val THRESHOLD = 0.80      // raise if false alarms, lower if it misses
        const val INTERVAL_MS = 1000L   // how often to check the screen
        const val COOLDOWN_MS = 30_000L // per-invader cooldown
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private val thread = HandlerThread("capture").apply { start() }
    private val handler by lazy { Handler(thread.looper) }
    private val client = OkHttpClient()
    private val lastAlert = mutableMapOf<String, Long>()
    private val templates = mutableMapOf<String, Mat>()
    private var running = false
    private var webhookUrl = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannels()
        startForeground(
            1,
            Notification.Builder(this, "status")
                .setContentTitle("Invader Watcher running")
                .setContentText("Watching your screen for invaders")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .build(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )
        if (intent == null) { stopSelf(); return START_NOT_STICKY }

        OpenCVLoader.initLocal()
        webhookUrl = getSharedPreferences("cfg", Context.MODE_PRIVATE).getString("webhook", "") ?: ""
        loadTemplates()

        val code = intent.getIntExtra("code", 0)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>("data") ?: run { stopSelf(); return START_NOT_STICKY }
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(code, data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, handler)

        val dm = resources.displayMetrics
        val w = (dm.widthPixels * SCALE).toInt()
        val h = (dm.heightPixels * SCALE).toInt()
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        display = projection?.createVirtualDisplay(
            "invader-capture", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, handler
        )

        running = true
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (!running) return
                try { checkFrame() } catch (e: Exception) { e.printStackTrace() }
                handler.postDelayed(this, INTERVAL_MS)
            }
        }, INTERVAL_MS)
        return START_NOT_STICKY
    }

    private fun loadTemplates() {
        templates.values.forEach { it.release() }
        templates.clear()
        File(filesDir, "templates").listFiles()?.forEach { f ->
            val bmp = BitmapFactory.decodeFile(f.path) ?: return@forEach
            val scaled = Bitmap.createScaledBitmap(
                bmp, maxOf(1, (bmp.width * SCALE).toInt()), maxOf(1, (bmp.height * SCALE).toInt()), true
            )
            val rgba = Mat(); Utils.bitmapToMat(scaled, rgba)
            val gray = Mat(); Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            rgba.release()
            templates[f.nameWithoutExtension] = gray
        }
    }

    private fun checkFrame() {
        val image = reader?.acquireLatestImage() ?: return
        val bmp: Bitmap
        try {
            val plane = image.planes[0]
            val rowPadding = plane.rowStride - plane.pixelStride * image.width
            val padded = Bitmap.createBitmap(
                image.width + rowPadding / plane.pixelStride, image.height, Bitmap.Config.ARGB_8888
            )
            padded.copyPixelsFromBuffer(plane.buffer)
            bmp = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
        } finally {
            image.close()
        }

        val rgba = Mat(); Utils.bitmapToMat(bmp, rgba)
        val gray = Mat(); Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
        rgba.release()

        for ((name, tpl) in templates) {
            if (tpl.cols() > gray.cols() || tpl.rows() > gray.rows()) continue
            val result = Mat()
            Imgproc.matchTemplate(gray, tpl, result, Imgproc.TM_CCOEFF_NORMED)
            val score = Core.minMaxLoc(result).maxVal
            result.release()
            val now = System.currentTimeMillis()
            if (score >= THRESHOLD && now - (lastAlert[name] ?: 0L) > COOLDOWN_MS) {
                lastAlert[name] = now
                onInvader(name, bmp)
            }
        }
        gray.release()
    }

    private fun onInvader(name: String, screenshot: Bitmap) {
        // Local phone notification
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(
            name.hashCode(),
            Notification.Builder(this, "alerts")
                .setContentTitle("Invader spawned!")
                .setContentText(name)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setAutoCancel(true)
                .build()
        )

        // Discord webhook with screenshot (optional)
        if (webhookUrl.isBlank()) return
        val out = ByteArrayOutputStream()
        screenshot.compress(Bitmap.CompressFormat.JPEG, 70, out)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("content", "⚠️ **Invader spawned: $name**")
            .addFormDataPart(
                "file", "invader.jpg",
                out.toByteArray().toRequestBody("image/jpeg".toMediaType())
            )
            .build()
        client.newCall(Request.Builder().url(webhookUrl).post(body).build())
            .enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { e.printStackTrace() }
                override fun onResponse(call: Call, response: Response) { response.close() }
            })
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("status", "Status", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel("alerts", "Invader alerts", NotificationManager.IMPORTANCE_HIGH))
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        display?.release()
        reader?.close()
        projection?.stop()
        templates.values.forEach { it.release() }
        thread.quitSafely()
        super.onDestroy()
    }
}
