package com.toffaha.uebersetzen

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors

/**
 * 🇩🇪 Übersetzen — share a German voice message or screenshot → English / العربية.
 * UI = assets/www (WebView), this class = share intake + native bridge "Ad". Heavy work runs on [work].
 */
class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private val io = Executors.newSingleThreadExecutor()
    private val work = Executors.newSingleThreadExecutor()
    @Volatile private var pageReady = false
    @Volatile private var pending: Uri? = null
    @Volatile private var pendingMime: String? = null
    @Volatile private var pendingText: String? = null
    private var player: MediaPlayer? = null
    private var lastAudio: File? = null

    companion object { @Volatile var instance: MainActivity? = null }

    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { u -> if (u != null) handle(u, "image/*") }
    private val pickAudio = registerForActivityResult(ActivityResultContracts.GetContent()) { u -> if (u != null) handle(u, "audio/*") }

    // ---------------- 🇩🇪 screen translation (floating button over other apps) ----------------
    private var wantScreen = false
    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val d = r.data
        if (r.resultCode == RESULT_OK && d != null) {
            val i = Intent(this, ScreenService::class.java).putExtra(ScreenService.EXTRA_CODE, r.resultCode).putExtra(ScreenService.EXTRA_DATA, d)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
            js("App.onScreen(true)")
            moveTaskToBack(true)          // go back to the German app, the 🇩🇪 button is waiting there
        } else js("App.onScreen(false)")
    }
    private fun startScreen() {
        if (Build.VERSION.SDK_INT >= 23 && !android.provider.Settings.canDrawOverlays(this)) {
            wantScreen = true
            js("App.onInstallMsg(${JSONObject.quote("👉 Erlaube „Über anderen Apps einblenden“ für Übersetzen, dann zurück")})")
            runCatching { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
            return
        }
        val mpm = getSystemService(android.media.projection.MediaProjectionManager::class.java)
        capture.launch(mpm.createScreenCaptureIntent())
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#111111")) }
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.textZoom = 100
            isVerticalScrollBarEnabled = false
            overScrollMode = WebView.OVER_SCROLL_NEVER
            setBackgroundColor(Color.TRANSPARENT)
            addJavascriptInterface(Bridge(), "Ad")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(v: WebView, req: WebResourceRequest): Boolean {
                    if (req.url.scheme == "file") return false
                    try { startActivity(Intent(Intent.ACTION_VIEW, req.url)) } catch (e: ActivityNotFoundException) { }
                    return true
                }
            }
        }
        root.addView(web)
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, ins ->
            val b = ins.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom); WindowInsetsCompat.CONSUMED
        }
        web.loadUrl("file:///android_asset/www/index.html")
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { web.evaluateJavascript("App.back()") { r -> if (r != "true") finish() } }
        })
        if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        UpdateWorker.schedule(this)
        takeShare(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); takeShare(intent) }
    override fun onResume() {
        super.onResume(); Prefs.inForeground = true
        if (wantScreen && (Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(this))) { wantScreen = false; startScreen() }
        js("App.onScreen(${ScreenService.running})")
    }
    override fun onPause() { super.onPause(); Prefs.inForeground = false }
    override fun onStop() { super.onStop(); UpdateWorker.now(this) }
    override fun onDestroy() { player?.release(); if (instance === this) instance = null; super.onDestroy() }

    fun js(code: String) = runOnUiThread { runCatching { web.evaluateJavascript(code, null) } }
    fun installMsg(m: String) = js("App.onInstallMsg(${JSONObject.quote(m)})")
    private fun ev(name: String, o: JSONObject) = js("App.$name(${JSONObject.quote(o.toString())})")
    private fun step(s: String, p: Float = -1f, extra: String = "") = ev("onStep", JSONObject().put("step", s).put("p", p.toDouble()).put("x", extra))

    // ---------------- 📥 share intake ----------------
    private fun takeShare(i: Intent?) {
        if (i == null) return
        when (i.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION") val u = (if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableExtra(Intent.EXTRA_STREAM)) as Uri?
                if (u != null) queue(u, i.type) else i.getStringExtra(Intent.EXTRA_TEXT)?.let { queueText(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION") val list = if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                list?.firstOrNull()?.let { queue(it, i.type) }
            }
            else -> return
        }
        i.action = null   // don't redo after rotation
    }
    private fun queue(u: Uri, mime: String?) { if (pageReady) handle(u, mime) else { pending = u; pendingMime = mime } }
    private fun queueText(t: String) { if (pageReady) runText(t) else pendingText = t }

    // ---------------- ⚙️ pipeline ----------------
    private fun kindOf(file: File, mime: String?): String {
        val m = (mime ?: "").lowercase(); val n = file.name.lowercase()
        return when {
            m.startsWith("image/") || Regex("\\.(png|jpe?g|webp|heic|gif|bmp)$").containsMatchIn(n) -> "image"
            m.startsWith("audio/") || m.startsWith("video/") || m == "application/ogg" || Regex("\\.(opus|ogg|oga|m4a|mp3|aac|amr|wav|3gp|mp4|flac|weba|webm)$").containsMatchIn(n) -> "audio"
            m.startsWith("text/") || n.endsWith(".txt") -> "text"
            else -> if (m.isBlank() || m == "*/*") sniff(file) else "unknown"
        }
    }
    private fun sniff(f: File): String {
        val b = ByteArray(12); f.inputStream().use { it.read(b) }
        val h = String(b, Charsets.ISO_8859_1)
        return when { h.startsWith("OggS") || h.startsWith("ID3") || h.substring(4, 8) == "ftyp" || h.startsWith("RIFF") || h.startsWith("#!AMR") -> "audio"
            h.startsWith("\u0089PNG") || b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() -> "image"; else -> "unknown" }
    }

    private fun copyIn(u: Uri): File {
        var name = "shared"
        runCatching { contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) name = c.getString(0) ?: name } }
        val dir = File(cacheDir, "in").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        val f = File(dir, name.replace(Regex("[^\\w.\\-]+"), "_").take(80).ifBlank { "shared" })
        (contentResolver.openInputStream(u) ?: throw Exception("Datei nicht lesbar")).use { i -> f.outputStream().use { o -> i.copyTo(o) } }
        return f
    }

    private fun targets(): List<String> = when (Prefs.get(this, "target", "en")) { "ar" -> listOf("ar"); "both" -> listOf("en", "ar"); else -> listOf("en") }
    private fun model(): Engine.Model = Engine.MODELS[Prefs.get(this, "quality", "base")] ?: Engine.MODELS.getValue("base")

    fun handle(u: Uri, mime: String?) = work.execute {
        try {
            step("open")
            val f = copyIn(u)
            val k = kindOf(f, contentResolver.getType(u) ?: mime)
            ev("onSource", JSONObject().put("kind", k).put("name", f.name).put("thumb", if (k == "image") thumb(f) else ""))
            val de = when (k) {
                "image" -> { step("ocr"); Engine.readImage(this, Uri.fromFile(f)) }
                "audio" -> {
                    lastAudio = f
                    val m = model()
                    if (!Engine.hasModel(this, m)) { step("download", 0f, m.mb.toString()); Engine.downloadModel(this, m) { p -> step("download", p, m.mb.toString()) } }
                    step("listen", 0f)
                    Engine.transcribe(this, f, m) { p -> step("listen", p) }
                }
                "text" -> f.readText()
                else -> throw Exception("Dieses Format kann ich nicht lesen — teile eine Sprachnachricht oder einen Screenshot.")
            }
            if (de.isBlank()) throw Exception(if (k == "image") "Kein Text im Bild gefunden" else "Keine Sprache erkannt")
            translateAll(de, k)
        } catch (e: Throwable) {
            ev("onError", JSONObject().put("msg", e.message ?: e.javaClass.simpleName))
        }
    }
    private fun runText(t: String) = work.execute {
        try { ev("onSource", JSONObject().put("kind", "text").put("name", "").put("thumb", "")); translateAll(t, "text") }
        catch (e: Throwable) { ev("onError", JSONObject().put("msg", e.message ?: e.javaClass.simpleName)) }
    }
    private fun translateAll(de: String, kind: String) {
        val out = JSONObject().put("de", de).put("kind", kind)
        for (t in targets()) out.put(t, Engine.translate(de, t) { s -> step(if (s == "model") "trmodel" else "translate", -1f, t) })
        ev("onResult", out)
    }

    private fun thumb(f: File): String = runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(f.absolutePath, o)
        var s = 1; while (o.outWidth / s > 900 || o.outHeight / s > 1600) s *= 2
        val bm = BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = s }) ?: return ""
        val bo = ByteArrayOutputStream(); bm.compress(Bitmap.CompressFormat.JPEG, 75, bo)
        "data:image/jpeg;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP)
    }.getOrDefault("")

    inner class Bridge {
        /** page loaded → run whatever was shared before it was ready */
        @JavascriptInterface fun ready() {
            pageReady = true
            pending?.let { u -> pending = null; handle(u, pendingMime) }
            pendingText?.let { t -> pendingText = null; runText(t) }
        }
        @JavascriptInterface fun pick(kind: String) = runOnUiThread { if (kind == "audio") pickAudio.launch("audio/*") else pickImage.launch("image/*") }
        @JavascriptInterface fun translateText(text: String) { if (text.isNotBlank()) work.execute {
            try { translateAll(text, "text") } catch (e: Throwable) { ev("onError", JSONObject().put("msg", e.message ?: "")) } } }
        @JavascriptInterface fun hasModel(q: String): Boolean = Engine.MODELS[q]?.let { Engine.hasModel(this@MainActivity, it) } ?: false
        @JavascriptInterface fun downloadModel(q: String) { val m = Engine.MODELS[q] ?: return; work.execute {
            try { Engine.downloadModel(this@MainActivity, m) { p -> step("download", p, m.mb.toString()) }; step("modelready", 1f, q) }
            catch (e: Throwable) { ev("onError", JSONObject().put("msg", "Download: " + (e.message ?: ""))) } } }
        @JavascriptInterface fun play() = runOnUiThread {
            val f = lastAudio ?: return@runOnUiThread
            player?.let { if (it.isPlaying) { it.stop(); it.release(); player = null; js("App.onPlay(false)"); return@runOnUiThread } }
            player = runCatching { MediaPlayer().apply { setDataSource(f.absolutePath); prepare(); setOnCompletionListener { js("App.onPlay(false)") }; start() } }.getOrNull()
            js("App.onPlay(${player != null})")
        }
        @JavascriptInterface fun share(text: String) = runOnUiThread {
            runCatching { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Teilen")) }
        }
        @JavascriptInterface fun copy(text: String) = runOnUiThread {
            getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("Übersetzen", text))
        }

        @JavascriptInterface fun screenStart() = runOnUiThread { startScreen() }
        @JavascriptInterface fun screenStop() = runOnUiThread { ScreenService.stop(this@MainActivity) }
        @JavascriptInterface fun screenOn(): Boolean = ScreenService.running

        @JavascriptInterface fun version(): String = BuildConfig.VERSION_NAME
        @JavascriptInterface fun versionCode(): Int = BuildConfig.VERSION_CODE
        @JavascriptInterface fun getPref(k: String, d: String): String = Prefs.get(this@MainActivity, k, d)
        @JavascriptInterface fun setPref(k: String, v: String) = Prefs.set(this@MainActivity, k, v)
        @JavascriptInterface fun checkUpdate() = io.execute {
            val r = runCatching { Updater.latest() }.getOrNull()
            js("App.onUpdate(${JSONObject.quote(r?.json() ?: "")})")
        }
        @JavascriptInterface fun installUpdate(url: String) = io.execute {
            val ctx = this@MainActivity
            if (!Updater.canInstall(ctx)) { installMsg("🔐 Bitte „Apps installieren“ für Übersetzen erlauben"); Updater.askInstallPermission(ctx); return@execute }
            try { val f = Updater.download(ctx, url) { }; Updater.install(ctx, f) } catch (e: Exception) { installMsg("⚠️ ${e.message}") }
        }
        @JavascriptInterface fun openUrl(url: String) = runOnUiThread {
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (e: ActivityNotFoundException) { }
        }
    }
}
