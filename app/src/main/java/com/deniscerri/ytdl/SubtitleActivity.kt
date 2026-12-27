package com.deniscerri.ytdl

import android.content.Intent
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.util.Base64
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.TimeUnit

/** ترجمة فيديو إلى العربية (ملف SRT) عبر Gemini API. */
class SubtitleActivity : AppCompatActivity() {

    private class Chunk(val bytes: ByteArray, val mime: String, val startMs: Long, val nextUs: Long?)
    private class Line(val startMs: Long, val endMs: Long, val text: String)

    private val scope = MainScope()
    private val client = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.MINUTES)
        .readTimeout(10, TimeUnit.MINUTES)
        .build()

    private var videoUri: Uri? = null
    private var videoName = "video"
    private var srt = ""

    // الأجزاء المترجمة تبقى محفوظة حتى يُستأنف العمل بعد أي خطأ
    private val done = mutableListOf<Line>()
    private var resumeUs = -1L

    private lateinit var keyInput: EditText
    private lateinit var minuteInput: EditText
    private lateinit var liteBox: CheckBox
    private lateinit var pickButton: Button
    private lateinit var startButton: Button
    private lateinit var saveButton: Button
    private lateinit var status: TextView

    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) setVideo(uri)
    }

    private val saveSrt = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.openOutputStream(uri, "wt")!!.use { it.write(srt.toByteArray(Charsets.UTF_8)) }
                status.text = "تم الحفظ. ضع الملف بجانب الفيديو بالاسم نفسه."
            } catch (e: Exception) {
                status.text = "تعذر الحفظ: ${e.message}"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("sahab_translate", MODE_PRIVATE)
        val pad = (20 * resources.displayMetrics.density).toInt()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(pad, pad, pad, pad)
        }
        fun <T : View> add(view: T): T {
            box.addView(view, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = pad / 2 })
            return view
        }

        add(TextView(this).apply { text = "ترجمة فيديو إلى العربية"; textSize = 22f })
        add(TextView(this).apply { text = "يُرسل صوت الفيديو إلى Google Gemini." })
        keyInput = add(EditText(this).apply {
            hint = "مفتاح Gemini API"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.getString("key", ""))
        })
        minuteInput = add(EditText(this).apply {
            hint = "ابدأ من الدقيقة (اتركها فارغة للفيديو كله)"
            inputType = InputType.TYPE_CLASS_NUMBER
        })
        liteBox = add(CheckBox(this).apply { text = "النموذج الخفيف (طلبات يومية أكثر، دقة أقل)" })
        pickButton = add(Button(this).apply { text = "اختر الفيديو" })
        startButton = add(Button(this).apply { text = "ترجم"; isEnabled = false })
        saveButton = add(Button(this).apply { text = "احفظ ملف الترجمة"; visibility = View.GONE })
        status = add(TextView(this).apply { textSize = 16f })

        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(box) })

        pickButton.setOnClickListener { pickVideo.launch(arrayOf("video/*", "audio/*")) }
        saveButton.setOnClickListener { saveSrt.launch("$videoName.srt") }
        startButton.setOnClickListener {
            val key = keyInput.text.toString().trim()
            if (key.isEmpty()) {
                status.text = "أدخل مفتاح API أولاً."
            } else {
                prefs.edit().putString("key", key).apply()
                translate(key)
            }
        }

        if (intent?.action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            val shared = if (Build.VERSION.SDK_INT >= 33)
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            if (shared != null) setVideo(shared)
        }
        intent?.getStringExtra("path")?.let {
            setVideo(Uri.fromFile(File(it)))
            videoName = File(it).nameWithoutExtension
            liteBox.isChecked = true
            if (keyInput.text.isNotBlank()) startButton.performClick()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun setVideo(uri: Uri) {
        videoUri = uri
        var name = "video"
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) name = it.getString(0) ?: name
            }
        } catch (_: Exception) {
        }
        videoName = name.substringBeforeLast('.')
        done.clear()
        resumeUs = -1L
        srt = ""
        saveButton.visibility = View.GONE
        startButton.isEnabled = true
        status.text = name
    }

    private fun translate(key: String) {
        val uri = videoUri ?: return
        val model = if (liteBox.isChecked) "gemini-3.5-flash-lite" else "gemini-3.8-flash"
        val startUs = (minuteInput.text.toString().toLongOrNull() ?: 0L) * 60_000_000L
        busy(true)
        scope.launch {
            try {
                var next: Long? = if (resumeUs >= 0) resumeUs else startUs
                var part = 1
                while (next != null) {
                    val from: Long = next
                    status.text = "استخراج الصوت (الجزء $part)…"
                    val chunk = withContext(Dispatchers.IO) { extract(uri, from) } ?: break
                    status.text = "ترجمة الجزء $part من الدقيقة ${chunk.startMs / 60000}…\nابقَ في هذه الشاشة."
                    done.addAll(ask(key, model, chunk))
                    next = chunk.nextUs
                    resumeUs = next ?: -1L
                    part++
                    buildSrt()
                }
                resumeUs = -1L
                if (done.isEmpty()) {
                    status.text = "لم يُعثر على كلام."
                } else {
                    status.text = "انتهت الترجمة (${done.size} جملة)."
                    val saved = intent?.getStringExtra("path")?.let { p ->
                        runCatching {
                            val v = File(p)
                            File(v.parentFile, v.nameWithoutExtension + ".srt").writeText(srt)
                        }.isSuccess
                    } ?: false
                    if (saved) status.text = "تمت الترجمة وحُفظت. افتح الفيديو الآن."
                    else saveSrt.launch("$videoName.srt")
                }
                done.clear()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                status.text = "خطأ: ${e.message}\nاضغط «ترجم» للمتابعة من حيث توقف."
            } finally {
                busy(false)
            }
        }
    }

    private fun busy(on: Boolean) {
        startButton.isEnabled = !on
        pickButton.isEnabled = !on
        saveButton.visibility = if (!on && srt.isNotEmpty()) View.VISIBLE else View.GONE
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** يقرأ جزءاً من الصوت (8 دقائق أو 8 ميغابايت على الأكثر) دون إعادة ترميز. */
    private fun extract(uri: Uri, fromUs: Long): Chunk? {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        val temp = File(cacheDir, "translate_part.webm")
        try {
            extractor.setDataSource(this, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalStateException("لا يوجد صوت في هذا الملف")
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME)
            val aac = mime == "audio/mp4a-latm"
            if (!aac && mime != "audio/opus" && mime != "audio/vorbis") {
                throw IllegalStateException("صيغة الصوت غير مدعومة: $mime")
            }
            extractor.selectTrack(track)
            extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

            var profile = 2
            var freq = 4
            var channels = 2
            var out = 0
            if (aac) {
                val config = format.getByteBuffer("csd-0") ?: throw IllegalStateException("ملف صوت غير مكتمل")
                val a = config.get(0).toInt() and 0xFF
                val b = config.get(1).toInt() and 0xFF
                if ((a shr 3) in 1..4) profile = a shr 3
                freq = ((a and 7) shl 1) or (b shr 7)
                channels = (b shr 3) and 15
            } else {
                temp.delete()
                muxer = MediaMuxer(temp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM)
                out = muxer.addTrack(format)
                muxer.start()
            }

            val buffer = ByteBuffer.allocate(1 shl 20)
            val adts = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var first = -1L
            var total = 0
            var nextUs: Long? = null
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val time = extractor.sampleTime
                if (first < 0) first = time
                if (time - first >= 8 * 60_000_000L || total >= 8_000_000) {
                    nextUs = time
                    break
                }
                if (aac) {
                    val len = size + 7
                    adts.write(0xFF)
                    adts.write(0xF1)
                    adts.write(((profile - 1) shl 6) or (freq shl 2) or (channels shr 2))
                    adts.write(((channels and 3) shl 6) or (len shr 11))
                    adts.write((len shr 3) and 0xFF)
                    adts.write(((len and 7) shl 5) or 0x1F)
                    adts.write(0xFC)
                    adts.write(buffer.array(), 0, size)
                } else {
                    info.set(0, size, time - first, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer!!.writeSampleData(out, buffer, info)
                }
                total += size
                extractor.advance()
            }
            if (total == 0) return null
            muxer?.stop()
            val bytes = if (aac) adts.toByteArray() else temp.readBytes()
            return Chunk(bytes, if (aac) "audio/aac" else "audio/webm", first / 1000, nextUs)
        } finally {
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            extractor.release()
            temp.delete()
        }
    }

    private suspend fun ask(key: String, model: String, chunk: Chunk): List<Line> {
        val prompt = "Translate the speech in this audio into Arabic subtitles. " +
            "Return only a JSON array. Each item: {\"start\":\"MM:SS.mmm\",\"end\":\"MM:SS.mmm\",\"text\":\"Arabic\"}. " +
            "Times are relative to the start of this audio and must match exactly when the words are spoken. " +
            "Keep each item short (one sentence, at most 6 seconds). Return [] if there is no speech."

        val body = withContext(Dispatchers.Default) {
            val audio = JSONObject()
                .put("mime_type", chunk.mime)
                .put("data", Base64.encodeToString(chunk.bytes, Base64.NO_WRAP))
            val parts = JSONArray()
                .put(JSONObject().put("inline_data", audio))
                .put(JSONObject().put("text", prompt))
            JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                .put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
                .toString()
        }

        val request = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", key)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()

        var attempt = 0
        while (true) {
            val (code, text) = withContext(Dispatchers.IO) {
                client.newCall(request).execute().use { it.code to it.body.string() }
            }
            if (code == 200) return withContext(Dispatchers.Default) { parse(text, chunk.startMs) }
            // ازدحام أو تجاوز مؤقت للحد: انتظر ثم أعد المحاولة
            if ((code == 429 || code == 503) && attempt < 3) {
                attempt++
                status.text = "الخدمة مشغولة ($code)، إعادة المحاولة بعد دقيقة…"
                delay(60_000)
                continue
            }
            val message = try {
                JSONObject(text).getJSONObject("error").getString("message")
            } catch (_: Exception) {
                text.take(200)
            }
            throw IllegalStateException("$code: $message")
        }
    }

    private fun parse(response: String, offsetMs: Long): List<Line> {
        val parts = JSONObject(response).getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts")
        val answer = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.getJSONObject(i)
            if (!part.optBoolean("thought")) answer.append(part.optString("text"))
        }
        val json = answer.substring(answer.indexOf("["), answer.lastIndexOf("]") + 1)
        val items = JSONArray(json)
        return (0 until items.length()).map {
            val item = items.getJSONObject(it)
            Line(
                offsetMs + millis(item.getString("start")),
                offsetMs + millis(item.getString("end")),
                item.getString("text").trim()
            )
        }
    }

    private fun millis(time: String): Long {
        var seconds = 0.0
        for (piece in time.trim().replace(',', '.').split(':')) seconds = seconds * 60 + piece.toDouble()
        return (seconds * 1000).toLong()
    }

    private fun stamp(ms: Long): String = String.format(
        Locale.US, "%02d:%02d:%02d,%03d", ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000
    )

    private fun buildSrt() {
        srt = done.mapIndexed { i, l -> "${i + 1}\n${stamp(l.startMs)} --> ${stamp(l.endMs)}\n${l.text}\n" }
            .joinToString("\n")
    }
}
