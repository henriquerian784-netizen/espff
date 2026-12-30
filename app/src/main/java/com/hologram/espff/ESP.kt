package com.hologram.espff

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseLandmark
import com.google.mlkit.vision.pose.accurate.AccuratePoseDetectorOptions

class MainActivity : AppCompatActivity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#121212"))
            setPadding(64, 96, 64, 64)
        }
        val title = TextView(this).apply {
            text = "ESP SKELETON\nFREE FIRE MAX"
            setTextColor(Color.parseColor("#00FFAA"))
            textSize = 24f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 56)
        }
        val btn = Button(this).apply {
            text = "ATIVAR ESP"
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.parseColor("#00FFAA"))
        }
        status = TextView(this).apply {
            text = if (ESPService.running) "Status: ESP já ativo" else "Status: inativo"
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 56, 0, 0)
        }
        root.addView(title); root.addView(btn); root.addView(status)
        setContentView(root)

        btn.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                status.text = "Status: conceda sobreposição de tela"
                startActivityForResult(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")), 1
                )
            } else requestCapture()
        }
    }

    private fun requestCapture() {
        status.text = "Status: solicitando captura..."
        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(), 2)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            1 -> if (Settings.canDrawOverlays(this)) requestCapture()
                 else status.text = "Status: permissão de sobreposição negada"
            2 -> if (resultCode == RESULT_OK && data != null) {
                startForegroundService(
                    Intent(this, ESPService::class.java)
                        .putExtra("rc", resultCode)
                        .putExtra("data", data)
                )
                status.text = "Status: ESP ATIVO — abra o Free Fire Max"
                finish()
            } else status.text = "Status: captura recusada"
        }
    }
}

class ESPService : Service() {
    companion object { var running = false }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var wm: WindowManager? = null
    private var overlay: SkeletonOverlay? = null
    private var stopBtn: View? = null
    private var busy = false

    private val detector = PoseDetection.getClient(
        AccuratePoseDetectorOptions.Builder()
            .setDetectorMode(AccuratePoseDetectorOptions.STREAM_MODE)
            .build()
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running) return START_STICKY
        running = true
        startForegroundCompat()

        val rc = intent?.getIntExtra("rc", -1) ?: -1
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra("data")
        if (rc == -1 || data == null) { shutdown(); return START_NOT_STICKY }

        projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(rc, data)
        startCapture()
        startOverlay()
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel("esp", "ESP Skeleton", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif = NotificationCompat.Builder(this, "esp")
            .setContentTitle("ESP Skeleton ativo")
            .setContentText("Lendo a tela e desenhando esqueletos")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(42, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(42, notif)
        }
    }

    private fun startCapture() {
        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        display = projection?.createVirtualDisplay(
            "esp-cap", w, h, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader!!.surface, null, null
        )
        reader?.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            if (busy) { img.close(); return@setOnImageAvailableListener }
            busy = true
            detector.process(InputImage.fromMediaImage(img, 0))
                .addOnSuccessListener { pose -> overlay?.update(pose.allPoseLandmarks) }
                .addOnFailureListener { overlay?.clear() }
                .addOnCompleteListener { busy = false; img.close() }
        }, Handler(Looper.getMainLooper()))
    }

    private fun winParams(touchable: Boolean, size: Int): WindowManager.LayoutParams {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return WindowManager.LayoutParams(size, size, type, flags, PixelFormat.TRANSLUCENT)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun startOverlay() {
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        overlay = SkeletonOverlay(this)
        wm!!.addView(overlay, winParams(false, WindowManager.LayoutParams.MATCH_PARENT))

        stopBtn = TextView(this).apply {
            text = "✕"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#00FFAA"))
            }
            setOnClickListener { shutdown() }
        }
        val p = winParams(true, dp(52))
        p.gravity = Gravity.TOP or Gravity.END
        p.x = dp(12)
        p.y = dp(40)
        wm!!.addView(stopBtn, p)
    }

    private fun shutdown() {
        running = false
        display?.release()
        projection?.stop()
        reader?.close()
        overlay?.let { runCatching { wm?.removeView(it) } }
        stopBtn?.let { runCatching { wm?.removeView(it) } }
        stopSelf()
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }
}

class SkeletonOverlay(context: Context) : View(context) {
    private val glow = Paint().apply {
        color = Color.argb(60, 0, 255, 170)
        strokeWidth = 10f; style = Paint.Style.STROKE; isAntiAlias = true
    }
    private val bone = Paint().apply {
        color = Color.CYAN
        strokeWidth = 4f; style = Paint.Style.STROKE; isAntiAlias = true
    }
    private val joint = Paint().apply {
        color = Color.YELLOW
        style = Paint.Style.FILL; isAntiAlias = true
    }

    private var pts: List<PoseLandmark> = emptyList()

    private val bones = listOf(
        intArrayOf(PoseLandmark.LEFT_SHOULDER, PoseLandmark.RIGHT_SHOULDER),
        intArrayOf(PoseLandmark.LEFT_SHOULDER, PoseLandmark.LEFT_ELBOW),
        intArrayOf(PoseLandmark.LEFT_ELBOW, PoseLandmark.LEFT_WRIST),
        intArrayOf(PoseLandmark.RIGHT_SHOULDER, PoseLandmark.RIGHT_ELBOW),
        intArrayOf(PoseLandmark.RIGHT_ELBOW, PoseLandmark.RIGHT_WRIST),
        intArrayOf(PoseLandmark.LEFT_SHOULDER, PoseLandmark.LEFT_HIP),
        intArrayOf(PoseLandmark.RIGHT_SHOULDER, PoseLandmark.RIGHT_HIP),
        intArrayOf(PoseLandmark.LEFT_HIP, PoseLandmark.RIGHT_HIP),
        intArrayOf(PoseLandmark.LEFT_HIP, PoseLandmark.LEFT_KNEE),
        intArrayOf(PoseLandmark.LEFT_KNEE, PoseLandmark.LEFT_ANKLE),
        intArrayOf(PoseLandmark.RIGHT_HIP, PoseLandmark.RIGHT_KNEE),
        intArrayOf(PoseLandmark.RIGHT_KNEE, PoseLandmark.RIGHT_ANKLE)
    )

    fun update(all: List<PoseLandmark>) {
        val firm = all.filter { it.inImageLikelihood > 0.5f }
        pts = if (firm.size >= 4) firm else emptyList()
        postInvalidate()
    }

    fun clear() { pts = emptyList(); postInvalidate() }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        for (b in bones) {
            val a = pts.getOrNull(b[0]) ?: continue
            val z = pts.getOrNull(b[1]) ?: continue
            c.drawLine(a.position.x, a.position.y, z.position.x, z.position.y, glow)
            c.drawLine(a.position.x, a.position.y, z.position.x, z.position.y, bone)
        }
        for (p in pts) c.drawCircle(p.position.x, p.position.y, 6f, joint)
    }
}
