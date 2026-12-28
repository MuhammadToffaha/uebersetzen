package com.toffaha.uebersetzen

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.widget.TextViewCompat
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * 🇩🇪 Screen translation for apps that only speak German.
 * A floating 🇩🇪 button sits over every app. Tap → the current screen is captured (MediaProjection),
 * German text is read (ML Kit), translated on the phone and laid over the original text. Tap the overlay to close.
 * Long-press the button (or the notification) to stop.
 */
class ScreenService : Service() {
    companion object {
        const val CHANNEL = "screen"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "stop"
        @Volatile var running = false
        fun stop(ctx: Context) = ctx.startService(Intent(ctx, ScreenService::class.java).setAction(ACTION_STOP))
    }

    private lateinit var wm: WindowManager
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var bubble: TextView? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    private var overlay: View? = null
    private val main = Handler(Looper.getMainLooper())
    private val imgThread = HandlerThread("cap").apply { start() }
    private val work = Executors.newSingleThreadExecutor()
    private var translator: Translator? = null
    private var trLang = ""
    private var busy = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java) else intent?.getParcelableExtra(EXTRA_DATA)
        startForegroundNow()
        if (projection == null && data != null) {
            try { startCapture(code, data) } catch (e: Exception) { toast("⚠️ ${e.message}"); stopSelf(); return START_NOT_STICKY }
        }
        if (bubble == null) showBubble()
        running = true
        return START_STICKY
    }

    private fun startForegroundNow() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, "Bildschirm übersetzen", NotificationManager.IMPORTANCE_LOW))
        val stopPi = PendingIntent.getService(this, 1, Intent(this, ScreenService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val openPi = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("🇩🇪 Übersetzen ist bereit")
            .setContentText("Tippe den 🇩🇪-Knopf in einer App zum Übersetzen")
            .setContentIntent(openPi).setOngoing(true)
            .addAction(0, "Stopp", stopPi).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(7, n)
    }

    private fun metrics(): DisplayMetrics {
        val dm = DisplayMetrics()
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds; dm.widthPixels = b.width(); dm.heightPixels = b.height(); dm.densityDpi = resources.displayMetrics.densityDpi
        } else { @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm) }
        return dm
    }

    private fun startCapture(code: Int, data: Intent) {
        wm = getSystemService(WindowManager::class.java)
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = mpm.getMediaProjection(code, data) ?: throw Exception("Keine Bildschirm-Freigabe")
        p.registerCallback(object : MediaProjection.Callback() { override fun onStop() { main.post { stopSelf() } } }, main)
        val m = metrics()
        val r = ImageReader.newInstance(m.widthPixels, m.heightPixels, PixelFormat.RGBA_8888, 2)
        display = p.createVirtualDisplay("uebersetzen", m.widthPixels, m.heightPixels, m.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, Handler(imgThread.looper))
        projection = p; reader = r
    }

    private fun overlayType() = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    // ---------------- 🇩🇪 floating button ----------------
    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        if (!::wm.isInitialized) wm = getSystemService(WindowManager::class.java)
        val size = dp(56f).toInt()
        val b = TextView(this).apply {
            text = "🇩🇪"; gravity = Gravity.CENTER; setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#EE111111")); setStroke(dp(2f).toInt(), Color.parseColor("#FFCE00")) }
            elevation = dp(6f)
        }
        val lp = WindowManager.LayoutParams(size, size, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            x = Prefs.get(this@ScreenService, "bx", "0").toIntOrNull() ?: 0
            y = Prefs.get(this@ScreenService, "by", (resources.displayMetrics.heightPixels / 3).toString()).toIntOrNull() ?: 400
        }
        var dx = 0f; var dy = 0f; var sx = 0; var sy = 0; var moved = false; var downAt = 0L
        b.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; sx = lp.x; sy = lp.y; moved = false; downAt = System.currentTimeMillis() }
                MotionEvent.ACTION_MOVE -> {
                    val mx = (e.rawX - dx).toInt(); val my = (e.rawY - dy).toInt()
                    if (abs(mx) > 12 || abs(my) > 12) moved = true
                    if (moved) { lp.x = sx + mx; lp.y = sy + my; runCatching { wm.updateViewLayout(b, lp) } }
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) { Prefs.set(this, "bx", lp.x.toString()); Prefs.set(this, "by", lp.y.toString()) }
                    else if (System.currentTimeMillis() - downAt > 700) { toast("🇩🇪 Übersetzen gestoppt"); stopSelf() }
                    else translateScreen()
                }
            }
            true
        }
        wm.addView(b, lp); bubble = b; bubbleLp = lp
    }

    // ---------------- 📸 capture → read → translate → overlay ----------------
    private fun translateScreen() {
        if (busy) return
        if (overlay != null) { closeOverlay(); return }
        val r = reader ?: run { toast("⚠️ Bildschirm-Freigabe fehlt – in der App neu starten"); return }
        busy = true
        bubble?.visibility = View.INVISIBLE
        main.postDelayed({
            val bmp = runCatching { grab(r) }.getOrNull()
            bubble?.visibility = View.VISIBLE
            if (bmp == null) { busy = false; toast("⚠️ Bild nicht bereit, nochmal tippen"); return@postDelayed }
            bubble?.text = "⏳"
            work.execute {
                try {
                    val blocks = read(bmp)
                    if (blocks.isEmpty()) { main.post { toast("Kein Text gefunden") }; return@execute }
                    val tr = trans()
                    val out = blocks.map { (box, txt) -> box to runCatching { Engine.await(tr.translate(txt)) }.getOrDefault(txt) }
                    main.post { showOverlay(out) }
                } catch (e: Exception) {
                    main.post { toast("⚠️ ${e.message}") }
                } finally {
                    main.post { busy = false; bubble?.text = "🇩🇪" }
                }
            }
        }, 220)
    }

    private fun grab(r: ImageReader): Bitmap? {
        val img = r.acquireLatestImage() ?: return null
        try {
            val pl = img.planes[0]; val ps = pl.pixelStride; val rs = pl.rowStride; val w = img.width; val h = img.height
            val full = Bitmap.createBitmap(w + (rs - ps * w) / ps, h, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(pl.buffer)
            return if (full.width == w) full else Bitmap.createBitmap(full, 0, 0, w, h)
        } finally { img.close() }
    }

    private fun read(bmp: Bitmap): List<Pair<Rect, String>> {
        val rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            val t = Engine.await(rec.process(InputImage.fromBitmap(bmp, 0)))
            val bubbleBox = bubbleLp?.let { Rect(it.x, it.y, it.x + it.width, it.y + it.height) }
            return t.textBlocks.mapNotNull { b ->
                val box = b.boundingBox ?: return@mapNotNull null
                val txt = b.lines.joinToString(" ") { it.text }.trim()
                if (txt.length < 2 || !txt.any { it.isLetter() } || (bubbleBox != null && Rect.intersects(bubbleBox, box) && txt.length < 4)) null else box to txt
            }
        } finally { rec.close() }
    }

    private fun trans(): Translator {
        val lang = if (Prefs.get(this, "target", "en") == "ar") TranslateLanguage.ARABIC else TranslateLanguage.ENGLISH
        translator?.let { if (trLang == lang) return it }
        translator?.close()
        val t = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(TranslateLanguage.GERMAN).setTargetLanguage(lang).build())
        main.post { bubble?.text = "⬇️" }
        Engine.await(t.downloadModelIfNeeded(DownloadConditions.Builder().build()))
        translator = t; trLang = lang
        return t
    }

    private fun showOverlay(items: List<Pair<Rect, String>>) {
        closeOverlay()
        val rtl = trLang == TranslateLanguage.ARABIC
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#22000000")); setOnClickListener { closeOverlay() } }
        for ((box, txt) in items) {
            val tv = TextView(this).apply {
                text = txt; setTextColor(Color.parseColor("#111111")); setPadding(dp(3f).toInt(), 0, dp(3f).toInt(), 0)
                gravity = Gravity.CENTER_VERTICAL or if (rtl) Gravity.END else Gravity.START
                textDirection = if (rtl) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
                background = GradientDrawable().apply { cornerRadius = dp(4f); setColor(Color.parseColor("#F7FFFDF0")); setStroke(1, Color.parseColor("#55FFCE00")) }
                TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 7, 22, 1, TypedValue.COMPLEX_UNIT_SP)
            }
            val h = box.height().coerceAtLeast(dp(18f).toInt())
            root.addView(tv, FrameLayout.LayoutParams(box.width().coerceAtLeast(dp(40f).toInt()), h).apply { leftMargin = box.left; topMargin = box.top })
        }
        // hint bar
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            background = GradientDrawable().apply { cornerRadius = dp(20f); setColor(Color.parseColor("#EE111111")) }
            setPadding(dp(16f).toInt(), dp(8f).toInt(), dp(16f).toInt(), dp(8f).toInt())
            addView(TextView(this@ScreenService).apply { text = "🇩🇪 → " + (if (rtl) "العربية" else "English") + "   ·   Tippen zum Schließen"; setTextColor(Color.WHITE); textSize = 13f })
        }
        root.addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; bottomMargin = dp(90f).toInt() })
        val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        wm.addView(root, lp); overlay = root
        // keep the button on top of the overlay
        bubble?.let { b -> runCatching { wm.removeView(b); wm.addView(b, bubbleLp) } }
    }

    private fun closeOverlay() { overlay?.let { runCatching { wm.removeView(it) } }; overlay = null }

    private fun toast(m: String) = main.post { android.widget.Toast.makeText(this, m, android.widget.Toast.LENGTH_SHORT).show() }

    override fun onDestroy() {
        running = false
        closeOverlay()
        bubble?.let { runCatching { wm.removeView(it) } }; bubble = null
        runCatching { display?.release() }; runCatching { reader?.close() }; runCatching { projection?.stop() }
        translator?.close(); imgThread.quitSafely()
        MainActivity.instance?.js("App.onScreen(false)")
        super.onDestroy()
    }
}
