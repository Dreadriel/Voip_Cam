package com.dreadriel.voicecam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.util.Size
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var preview: PreviewView
    private lateinit var status: TextView
    private lateinit var heard: TextView
    private lateinit var reply: TextView
    private lateinit var countdown: TextView
    private lateinit var handsFree: TextView
    private lateinit var mic: ImageButton
    private lateinit var lastPhoto: ImageButton

    private var engine: CameraEngine? = null
    private var listener: VoiceListener? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var brain: ClaudeBrain? = null
    private var brainKey = ""
    private var lastUri: Uri? = null
    private var awakeUntil = 0L
    private var thinking = false
    private val main = Handler(Looper.getMainLooper())
    private val beeper by lazy { runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 80) }.getOrNull() }

    private val apiKey get() = prefs.getString(KEY_API, "")!!.trim()
    private val model get() = prefs.getString(KEY_MODEL, ClaudeBrain.DEFAULT_MODEL)!!
    private val wakeWord get() = prefs.getString(KEY_WAKE, "Rhett")!!.trim()
    private val speakReplies get() = prefs.getBoolean(KEY_SPEAK, true)
    private val passiveOn get() = prefs.getBoolean(KEY_PASSIVE, true)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { onPermissions() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("voicecam", MODE_PRIVATE)

        preview = findViewById(R.id.preview)
        status = findViewById(R.id.status)
        heard = findViewById(R.id.heard)
        reply = findViewById(R.id.reply)
        countdown = findViewById(R.id.countdown)
        handsFree = findViewById(R.id.handsFree)
        mic = findViewById(R.id.mic)
        lastPhoto = findViewById(R.id.lastPhoto)

        findViewById<ImageButton>(R.id.shutter).setOnClickListener { capture(1) }
        findViewById<ImageButton>(R.id.flip).setOnClickListener { applyAndReport(mapOf("camera" to "toggle"), false, 1, null) }
        findViewById<ImageButton>(R.id.settings).setOnClickListener { showSettings() }
        mic.setOnClickListener { listenNow() }
        handsFree.setOnClickListener { setPassive(!passiveOn) }
        lastPhoto.setOnClickListener { openLastPhoto() }
        setupGestures()
        renderHandsFree()

        tts = TextToSpeech(this) { st ->
            ttsReady = st == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.language = Locale.getDefault()
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { main.post { listener?.resume() } }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) { main.post { listener?.resume() } }
                })
            }
        }

        val first = if (apiKey.isBlank())
            "Say \"$wakeWord, take a picture\" or \"$wakeWord, ISO 400\". Add a Claude API key in settings for requests like \"make it moody\"."
        else "Listening for \"$wakeWord\"."
        showReply(first)

        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (needed.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }) onPermissions()
        else permissionLauncher.launch(needed)

        main.post(object : Runnable {
            override fun run() { engine?.let { status.text = it.statusLine() }; main.postDelayed(this, 500) }
        })
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun onPermissions() {
        if (!granted(Manifest.permission.CAMERA)) {
            showReply("VoiceCam needs camera permission. Enable it in Android settings, then reopen the app.")
            return
        }
        if (engine == null) {
            engine = CameraEngine(this, this, preview) { status.text = engine?.statusLine() }
            engine!!.start { status.text = engine?.statusLine() }
        }
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            showReply("Microphone permission is off, so voice control won't work. Enable it in Android settings.")
            return
        }
        if (listener == null) {
            listener = VoiceListener(
                this,
                onPartial = { heard.text = it },
                onUtterance = { handleUtterance(it) },
                onListening = { on -> mic.setBackgroundResource(if (on && (!passiveOn || isAwake())) R.drawable.bg_mic_active else R.drawable.bg_mic) },
                onFatal = { showReply(it) },
            ).also { it.biasWords = listOf(wakeWord) }
        }
        if (passiveOn) listener?.setPassive(true)
    }

    override fun onResume() {
        super.onResume()
        if (passiveOn && granted(Manifest.permission.RECORD_AUDIO)) listener?.setPassive(true)
    }

    override fun onPause() {
        super.onPause()
        listener?.stop()
        tts?.stop()
    }

    override fun onDestroy() {
        listener?.destroy()
        tts?.shutdown()
        beeper?.release()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ voice

    private fun isAwake() = SystemClock.elapsedRealtime() < awakeUntil

    private fun listenNow() {
        awakeUntil = SystemClock.elapsedRealtime() + FOLLOW_UP_MS
        mic.setBackgroundResource(R.drawable.bg_mic_active)
        heard.text = "Listening…"
        listener?.listenOnce()
    }

    private fun setPassive(on: Boolean) {
        prefs.edit().putBoolean(KEY_PASSIVE, on).apply()
        listener?.setPassive(on)
        renderHandsFree()
        showReply(if (on) "Listening for \"$wakeWord\"." else "Passive listening off. Tap the mic to talk.")
    }

    private fun renderHandsFree() {
        handsFree.text = if (passiveOn) "\"$wakeWord\" on" else "\"$wakeWord\" off"
        handsFree.setBackgroundResource(if (passiveOn) R.drawable.bg_chip_on else R.drawable.bg_chip)
    }

    private fun wakeForms(): Pair<Set<String>, Set<String>> {
        val w = wakeWord.lowercase(Locale.US)
        return if (w == "rhett") setOf("rhett", "rhet", "rett", "wrett", "rhetts") to setOf("red", "ret", "brett", "rat", "rad", "reddit")
        else setOf(w) to emptySet()
    }

    /** Returns the command after the wake word, or null if the wake word wasn't said. */
    private fun stripWake(text: String): String? {
        val (strict, loose) = wakeForms()
        val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
        val clean = words.map { it.lowercase(Locale.US).trim(',', '.', '!', '?', '\'', '"') }
        for (i in clean.indices) {
            val w = clean[i]
            val atStart = i == 0 || (i == 1 && clean[0] in setOf("hey", "ok", "okay", "yo", "hi"))
            if (w in strict || (atStart && w in loose)) {
                return (words.take(i).filterIndexed { j, _ -> !(j == 0 && atStart) } + words.drop(i + 1))
                    .joinToString(" ").trim(' ', ',', '.')
            }
        }
        return null
    }

    private fun handleUtterance(raw: String) {
        heard.text = "“$raw”"
        val now = SystemClock.elapsedRealtime()
        val needsWake = passiveOn && wakeWord.isNotBlank() && now >= awakeUntil
        val cmd = stripWake(raw)
        if (needsWake && cmd == null) {
            heard.alpha = 0.45f
            return // background talk: ignore
        }
        heard.alpha = 1f
        awakeUntil = now + FOLLOW_UP_MS
        val text = cmd ?: raw
        if (text.isBlank()) { say("Yes?"); return }
        process(text)
    }

    private fun process(text: String) {
        if (thinking) { say("One moment, still working on the last one."); return }
        val local = CommandParser.parse(text)
        if (local != null && (local.confident || apiKey.isBlank())) {
            applyAndReport(local.changes, local.takePhoto, local.burst, local.say)
            return
        }
        if (apiKey.isBlank()) {
            say("I only know simple commands like ISO 400 or take a picture. Add a Claude API key in settings for anything else.")
            return
        }
        val e = engine ?: return
        thinking = true
        showReply("Thinking…")
        val b = brain()
        lifecycleScope.launch {
            val ans = withContext(Dispatchers.IO) { b.ask(text, e.describeForModel()) }
            thinking = false
            applyAndReport(ans.changes, ans.takePhoto, ans.burst, ans.say)
        }
    }

    private fun brain(): ClaudeBrain {
        val k = "$apiKey|$model"
        if (brain == null || brainKey != k) { brain = ClaudeBrain(apiKey, model); brainKey = k }
        return brain!!
    }

    private fun applyAndReport(changes: Map<String, Any?>, take: Boolean, burst: Int, say: String?) {
        val e = engine ?: return
        val notes = if (changes.isNotEmpty()) e.applyChanges(changes) else emptyList()
        status.text = e.statusLine()
        val text = listOfNotNull(say, *notes.toTypedArray()).joinToString(" ").trim()
        if (text.isNotEmpty()) say(text)
        if (take) capture(burst)
    }

    private fun say(text: String) {
        showReply(text)
        if (!speakReplies || !ttsReady) return
        listener?.pause()
        val r = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "reply-" + SystemClock.elapsedRealtime())
        if (r != TextToSpeech.SUCCESS) listener?.resume()
    }

    private fun showReply(text: String) {
        reply.text = text
        reply.visibility = View.VISIBLE
    }

    // ------------------------------------------------------------------ capture

    private fun capture(count: Int) {
        val e = engine ?: return
        e.takePhotos(count,
            onTick = { k ->
                if (k > 0) {
                    countdown.text = k.toString(); countdown.visibility = View.VISIBLE
                    beeper?.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
                } else countdown.visibility = View.GONE
            },
            onSaved = { uri, err ->
                if (uri != null) {
                    lastUri = uri
                    preview.animate().alpha(0.2f).setDuration(60).withEndAction { preview.animate().alpha(1f).setDuration(120) }
                    loadThumb(uri)
                } else Toast.makeText(this, "Photo failed: $err", Toast.LENGTH_LONG).show()
            })
    }

    private fun loadThumb(uri: Uri) {
        lifecycleScope.launch {
            val bmp: Bitmap? = withContext(Dispatchers.IO) {
                runCatching { contentResolver.loadThumbnail(uri, Size(200, 200), null) }.getOrNull()
            }
            bmp?.let { lastPhoto.setImageBitmap(it) }
        }
    }

    private fun openLastPhoto() {
        val uri = lastUri ?: return
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
    }

    // ------------------------------------------------------------------ touch & keys

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean { engine?.pinchZoom(d.scaleFactor); return true }
        })
        val tap = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean { engine?.tapToFocus(e.x, e.y); return true }
        })
        preview.setOnTouchListener { _, ev -> scale.onTouchEvent(ev); if (!scale.isInProgress) tap.onTouchEvent(ev); true }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP -> { capture(1); true }
        KeyEvent.KEYCODE_VOLUME_DOWN -> { listenNow(); true }
        else -> super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------------ settings

    private fun showSettings() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, 0) }

        fun label(t: String) = TextView(this).apply { text = t; setPadding(0, pad / 2, 0, 0) }

        val keyField = EditText(this).apply {
            hint = "sk-ant-…"
            setText(apiKey)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val modelIds = ClaudeBrain.MODELS.keys.toList()
        val modelSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, ClaudeBrain.MODELS.values.toList())
            setSelection(modelIds.indexOf(model).coerceAtLeast(0))
        }
        val wakeField = EditText(this).apply { setText(wakeWord); hint = "Rhett" }
        val speakSwitch = SwitchCompat(this).apply { text = "Speak replies out loud"; isChecked = speakReplies }

        box.addView(label("Claude API key (from console.anthropic.com)"))
        box.addView(keyField)
        box.addView(label("Claude model"))
        box.addView(modelSpinner)
        box.addView(label("Wake word"))
        box.addView(wakeField)
        box.addView(speakSwitch)

        AlertDialog.Builder(this)
            .setTitle("VoiceCam settings")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                prefs.edit()
                    .putString(KEY_API, keyField.text.toString().trim())
                    .putString(KEY_MODEL, modelIds[modelSpinner.selectedItemPosition])
                    .putString(KEY_WAKE, wakeField.text.toString().trim().ifEmpty { "Rhett" })
                    .putBoolean(KEY_SPEAK, speakSwitch.isChecked)
                    .apply()
                listener?.biasWords = listOf(wakeWord)
                renderHandsFree()
                showReply("Saved.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    companion object {
        private const val KEY_API = "api_key"
        private const val KEY_MODEL = "model"
        private const val KEY_WAKE = "wake_word"
        private const val KEY_SPEAK = "speak"
        private const val KEY_PASSIVE = "passive"
        private const val FOLLOW_UP_MS = 10_000L
    }
}
