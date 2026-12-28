package com.toffaha.uebersetzen

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import kotlin.math.abs
import kotlin.math.min

/**
 * 🇩🇪 Übersetzen engine — everything runs on the phone:
 *  🎧 voice message → PCM 16 kHz → Whisper (sherpa-onnx, model downloaded once) → German text
 *  📸 screenshot   → ML Kit text recognition → German text
 *  🌍 German text  → ML Kit on-device translation → English / Arabic
 */
object Engine {

    // ---------------- 🎧 speech (Whisper) ----------------
    data class Model(val id: String, val repo: String, val prefix: String, val mb: Int)
    val MODELS = mapOf(
        "base" to Model("base", "csukuangfj/sherpa-onnx-whisper-base", "base", 160),
        "small" to Model("small", "csukuangfj/sherpa-onnx-whisper-small", "small", 375),
    )
    private fun files(m: Model) = listOf("${m.prefix}-encoder.int8.onnx", "${m.prefix}-decoder.int8.onnx", "${m.prefix}-tokens.txt")
    fun modelDir(ctx: Context, m: Model) = File(ctx.filesDir, "whisper-${m.id}")
    fun hasModel(ctx: Context, m: Model) = files(m).all { File(modelDir(ctx, m), it).let { f -> f.exists() && f.length() > 0 } }

    /** downloads the 3 model files from Hugging Face; progress 0..1 */
    fun downloadModel(ctx: Context, m: Model, progress: (Float) -> Unit) {
        val dir = modelDir(ctx, m).apply { mkdirs() }
        val names = files(m)
        val sizes = LongArray(names.size); val done = LongArray(names.size)
        names.forEachIndexed { i, n ->
            val out = File(dir, n); if (out.exists() && out.length() > 0) { sizes[i] = out.length(); done[i] = sizes[i]; return@forEachIndexed }
            val tmp = File(dir, "$n.part")
            var c = URL("https://huggingface.co/${m.repo}/resolve/main/$n").openConnection() as HttpURLConnection
            c.instanceFollowRedirects = true; c.connectTimeout = 20000; c.readTimeout = 60000
            c.setRequestProperty("User-Agent", "Uebersetzen-Android")
            var hops = 0
            while (c.responseCode in 300..399 && hops++ < 5) {                       // HF → CDN redirect (other host)
                val loc = c.getHeaderField("Location"); c.disconnect()
                c = URL(URL("https://huggingface.co/"), loc).openConnection() as HttpURLConnection
                c.connectTimeout = 20000; c.readTimeout = 60000
            }
            if (c.responseCode !in 200..299) throw Exception("HTTP ${c.responseCode} ($n)")
            sizes[i] = c.contentLengthLong.coerceAtLeast(1)
            c.inputStream.use { inp -> FileOutputStream(tmp).use { o ->
                val buf = ByteArray(1 shl 16); var r: Int; var last = 0L
                while (inp.read(buf).also { r = it } > 0) {
                    o.write(buf, 0, r); done[i] += r
                    val now = System.currentTimeMillis()
                    if (now - last > 300) { last = now; progress(done.sum().toFloat() / (sizes.sum().coerceAtLeast(1) + estimateRest(m, i, sizes))) }
                }
            } }
            if (!tmp.renameTo(out)) { tmp.copyTo(out, true); tmp.delete() }
        }
        progress(1f)
    }
    private fun estimateRest(m: Model, i: Int, sizes: LongArray): Long =
        if (i < 2) ((m.mb * 1_048_576L) - sizes.sum()).coerceAtLeast(0) else 0

    @Volatile private var rec: OfflineRecognizer? = null
    @Volatile private var recId = ""
    private fun recognizer(ctx: Context, m: Model): OfflineRecognizer {
        rec?.let { if (recId == m.id) return it }
        rec?.release(); rec = null
        val d = modelDir(ctx, m)
        val cfg = OfflineRecognizerConfig(
            modelConfig = OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = File(d, "${m.prefix}-encoder.int8.onnx").absolutePath,
                    decoder = File(d, "${m.prefix}-decoder.int8.onnx").absolutePath,
                    language = "de", task = "transcribe",
                ),
                tokens = File(d, "${m.prefix}-tokens.txt").absolutePath,
                numThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4),
                modelType = "whisper",
            ),
        )
        return OfflineRecognizer(null, cfg).also { rec = it; recId = m.id }
    }

    /** 🎧 audio file → German text. progress 0..1 */
    fun transcribe(ctx: Context, file: File, m: Model, progress: (Float) -> Unit): String {
        val pcm = decodeTo16k(file)
        if (pcm.size < 1600) throw Exception("Audio leer / zu kurz")
        val r = recognizer(ctx, m)
        val chunks = chunk(pcm)
        val out = StringBuilder()
        chunks.forEachIndexed { i, c ->
            val s = r.createStream()
            try { s.acceptWaveform(c, 16000); r.decode(s); out.append(r.getResult(s).text.trim()).append(' ') } finally { s.release() }
            progress((i + 1f) / chunks.size)
        }
        return out.toString().replace(Regex("\\s+"), " ").trim()
    }

    /** Whisper hears max 30 s: cut at quiet moments between 18 and 28 s */
    private fun chunk(x: FloatArray): List<FloatArray> {
        val sr = 16000; val out = mutableListOf<FloatArray>(); var start = 0
        while (x.size - start > 28 * sr) {
            val lo = start + 18 * sr; val hi = start + 28 * sr; val win = sr / 10
            var best = hi; var bestE = Double.MAX_VALUE; var p = lo
            while (p + win <= hi) { var e = 0.0; for (k in p until p + win) e += abs(x[k]); if (e < bestE) { bestE = e; best = p + win / 2 }; p += win / 2 }
            out += x.copyOfRange(start, best); start = best
        }
        out += x.copyOfRange(start, x.size)
        return out
    }

    /** any Android-decodable audio (WhatsApp/Telegram .opus/.ogg, m4a, mp3, amr…) → mono float 16 kHz */
    fun decodeTo16k(file: File): FloatArray {
        val ex = MediaExtractor(); ex.setDataSource(file.absolutePath)
        val ti = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            ?: throw Exception("Keine Audiospur")
        ex.selectTrack(ti)
        val fmt = ex.getTrackFormat(ti)
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, null, null, 0); codec.start()
        var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE); var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val mono = FloatArrayBuilder()
        val info = MediaCodec.BufferInfo(); var inDone = false; var outDone = false
        while (!outDone) {
            if (!inDone) {
                val ii = codec.dequeueInputBuffer(10000)
                if (ii >= 0) {
                    val buf = codec.getInputBuffer(ii)!!
                    val n = ex.readSampleData(buf, 0)
                    if (n < 0) { codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                    else { codec.queueInputBuffer(ii, 0, n, ex.sampleTime, 0); ex.advance() }
                }
            }
            val oi = codec.dequeueOutputBuffer(info, 10000)
            if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val of = codec.outputFormat; rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else if (oi >= 0) {
                val ob = codec.getOutputBuffer(oi)!!.order(ByteOrder.LITTLE_ENDIAN)
                ob.position(info.offset); ob.limit(info.offset + info.size)
                val sb = ob.asShortBuffer(); val frames = sb.remaining() / ch.coerceAtLeast(1)
                for (f in 0 until frames) { var s = 0f; for (c in 0 until ch) s += sb.get(); mono.add(s / ch / 32768f) }
                codec.releaseOutputBuffer(oi, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
            }
        }
        codec.stop(); codec.release(); ex.release()
        return resample(mono.toArray(), rate, 16000)
    }

    private fun resample(x: FloatArray, from: Int, to: Int): FloatArray {
        if (from == to || x.isEmpty()) return x
        val n = (x.size.toLong() * to / from).toInt(); val out = FloatArray(n); val step = from.toDouble() / to
        // simple low-pass by averaging when downsampling, then linear interpolation
        val k = (step).toInt().coerceAtLeast(1)
        for (i in 0 until n) {
            val pos = i * step; val j = pos.toInt()
            if (k > 1) { var s = 0f; var c = 0; for (q in j until min(j + k, x.size)) { s += x[q]; c++ }; out[i] = if (c > 0) s / c else 0f }
            else { val f = (pos - j).toFloat(); val a = x[min(j, x.size - 1)]; val b = x[min(j + 1, x.size - 1)]; out[i] = a + (b - a) * f }
        }
        return out
    }

    class FloatArrayBuilder { private var a = FloatArray(1 shl 16); private var n = 0
        fun add(v: Float) { if (n == a.size) a = a.copyOf(a.size * 2); a[n++] = v }
        fun toArray() = a.copyOf(n) }

    // ---------------- 📸 screenshot text ----------------
    fun readImage(ctx: Context, uri: Uri): String {
        val rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            val t = await(rec.process(InputImage.fromFilePath(ctx, uri)))
            // keep the line structure of chats / letters
            return t.textBlocks.joinToString("\n\n") { b -> b.lines.joinToString("\n") { it.text } }.trim()
        } finally { rec.close() }
    }

    // ---------------- 🌍 translation ----------------
    fun translate(text: String, target: String, progress: (String) -> Unit): String {
        val lang = if (target == "ar") TranslateLanguage.ARABIC else TranslateLanguage.ENGLISH
        val tr = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(TranslateLanguage.GERMAN).setTargetLanguage(lang).build())
        try {
            progress("model")
            await(tr.downloadModelIfNeeded(DownloadConditions.Builder().build()))
            progress("translate")
            // line by line keeps chats readable and stays inside the model's comfort size
            return text.split("\n").joinToString("\n") { line -> if (line.isBlank()) line else await(tr.translate(line)) }
        } finally { tr.close() }
    }

    fun <T> await(t: Task<T>): T {
        val l = CountDownLatch(1); var r: T? = null; var e: Exception? = null
        t.addOnSuccessListener { r = it; l.countDown() }.addOnFailureListener { e = it; l.countDown() }
        l.await(); e?.let { throw it }
        @Suppress("UNCHECKED_CAST") return r as T
    }
}
