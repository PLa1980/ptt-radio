package fi.ptt.radio

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.widget.*
import io.livekit.android.AudioOptions
import io.livekit.android.AudioType
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.audio.AudioProcessorInterface
import io.livekit.android.audio.AudioProcessorOptions
import io.livekit.android.RoomOptions
import io.livekit.android.e2ee.BaseKeyProvider
import io.livekit.android.e2ee.E2EEOptions
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.participant.RemoteParticipant
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalAudioTrackOptions
import io.livekit.android.room.track.Track
import kotlinx.coroutines.*
import livekit.org.webrtc.AudioTrackSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.sqrt

// Kynnykset testiapin mittauksista: tangentti ylhäällä mikki on kiinni, pohjassa vähintään 47 dB.
private const val OPEN_DB = 42
private const val CLOSE_DB = 33
private const val HANG_MS = 300L
private const val MAX_TX_MS = 60_000L
private const val ALONE_MS = 60 * 60_000L   // yksin näin kauan: poistutaan, ettei minuutteja kulu turhaan

class MainActivity : Activity() {
    private val scope = MainScope()
    private var room: Room? = null
    private var roomJob: Job? = null
    private var micTrack: LocalAudioTrack? = null
    private lateinit var audio: AudioManager
    private var tone: ToneGenerator? = null
    private var wanted = false          // käyttäjä haluaa olla kanavalla: yhdistä uudelleen katkon jälkeen
    private var visible = false
    private var lastInfo = 0L
    private var failures = 0
    private var aloneSince = 0L
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val retry = Runnable { if (wanted && room == null) connectRoom() }

    private val log = StringBuilder()
    private lateinit var logView: TextView
    private var lastData = 0L
    private var lastDb = 0
    private var lo = 0
    private var hi = 0
    private var lastBlocked = ""

    @Volatile private var talking = false
    @Volatile private var gateRuns = false

    // Lähtevä ääni nollataan aina, kun ei lähetetä. Mikki voi näin pysyä käynnissä
    // tason mittausta varten ilman, että mitään kuuluvaa lähtee puhelimesta.
    private val gate = object : AudioProcessorInterface {
        override fun isEnabled() = true
        override fun getName() = "ptt-portti"
        override fun initializeAudioProcessing(sampleRateHz: Int, numChannels: Int) {}
        override fun resetAudioProcessing(newRate: Int) {}
        override fun processAudio(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
            gateRuns = true
            if (!talking) for (i in 0 until buffer.capacity()) buffer.put(i, 0)
        }
    }
    private var byButton = false
    private var locked = false      // 60 s aikaraja: odota hiljaisuutta ennen uutta lähetystä
    private var quietSince = 0L
    private var txStarted = 0L

    private lateinit var form: LinearLayout
    private lateinit var radio: LinearLayout
    private lateinit var status: TextView
    private lateinit var info: TextView
    private lateinit var message: TextView
    private lateinit var connect: Button

    private val sink = AudioTrackSink { data, bits, sampleRate, _, _, _ -> measure(data, bits, sampleRate) }

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        buildUi()
        showLastCrash()
        val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (android.os.Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    // Kaatumisen syy talteen, jotta sen voi lukea seuraavalla käynnistyksellä.
    private fun showLastCrash() {
        val file = java.io.File(filesDir, "crash.txt")
        if (file.exists()) {
            message.setTextIsSelectable(true)
            message.text = "Edellinen kaatuminen:\n" + file.readText().take(1500)
            file.delete()
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching { file.writeText(e.stackTraceToString()) }
            previous?.uncaughtException(thread, e)
        }
    }

    private fun add(line: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
        log.insert(0, "$t  $line\n")
        if (log.length > 20000) log.setLength(20000)
        logView.text = log
    }

    // Jos mikin data lakkaa tulemasta, käynnistetään äänitys uudelleen.
    private suspend fun watch() {
        while (true) {
            delay(5000)
            val now = SystemClock.elapsedRealtime()
            if (room?.remoteParticipants?.isNotEmpty() == true) aloneSince = now
            else if (now - aloneSince >= ALONE_MS) {
                leaveAlone()
                return
            }
            if (SystemClock.elapsedRealtime() - lastData > 3000) {
                add("EI MIKKIDATAA, käynnistetään uudelleen")
                keepCapturing()
                micTrack?.prewarm()
            }
        }
    }

    private fun buildUi() {
        val p = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(p, p, p, p)
            fitsSystemWindows = true
        }
        val prefs = getPreferences(MODE_PRIVATE)
        fun field(hint: String, value: String, password: Boolean = false) = EditText(this).apply {
            this.hint = hint
            setText(value)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                if (password) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        val url = field("Palvelimen osoite (wss://…)", prefs.getString("url", "")!!)
        val token = field("Token", prefs.getString("token", "")!!)
        val pass = field("Salauslause (vähintään 12 merkkiä)", prefs.getString("pass", "")!!, true)
        connect = Button(this).apply {
            text = "Liity kanavalle"
            setOnClickListener {
                val u = url.text.toString().trim()
                val t = token.text.toString().filterNot { c -> c.isWhitespace() || c == '\u00ad' || c == '\u200b' }
                val k = pass.text.toString()
                when {
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                        message.text = "Salli mikrofoni puhelimen asetuksista."
                    !u.startsWith("wss://") -> message.text = "Osoitteen pitää alkaa wss://"
                    k.length < 12 -> message.text = "Salauslauseessa pitää olla vähintään 12 merkkiä."
                    else -> {
                        prefs.edit().putString("url", u).putString("token", t).putString("pass", k).apply()
                        join()
                    }
                }
            }
        }
        form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            for (v in listOf(url, token, pass, connect)) addView(v)
        }

        status = TextView(this).apply {
            textSize = 32f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(p, p * 2, p, p * 2)
        }
        info = TextView(this).apply { textSize = 16f; gravity = Gravity.CENTER; setPadding(0, p, 0, p) }
        val ptt = Button(this).apply {
            text = "PTT"
            textSize = 36f
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { byButton = true; setTalking(true) }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        byButton = false; locked = false; setTalking(false); v.performClick()
                    }
                }
                true
            }
        }
        logView = TextView(this).apply { textSize = 11f; typeface = android.graphics.Typeface.MONOSPACE }
        val scroll = ScrollView(this).apply { addView(logView); visibility = ScrollView.GONE }
        status.setOnLongClickListener {
            scroll.visibility = if (scroll.visibility == ScrollView.GONE) ScrollView.VISIBLE else ScrollView.GONE
            (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                .setPrimaryClip(android.content.ClipData.newPlainText("PTT-loki", log.toString()))
            true
        }
        val leaveButton = Button(this).apply { text = "Poistu"; setOnClickListener { leave() } }
        radio = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = LinearLayout.GONE
            addView(status)
            addView(info)
            addView(ptt, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(leaveButton)
        }
        message = TextView(this).apply { setTextColor(Color.rgb(255, 138, 128)); gravity = Gravity.CENTER }
        val small = resources.configuration.screenHeightDp < 500
        val formScroll = ScrollView(this).apply { addView(form) }
        root.addView(formScroll, LinearLayout.LayoutParams(-1, -2))
        if (small) {
            root.setPadding(p / 4, p / 4, p / 4, p / 4)
            status.textSize = 22f
            status.setPadding(0, p / 2, 0, p / 2)
            info.textSize = 12f
            info.setPadding(0, 0, 0, 0)
        }
        root.addView(radio, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(message)
        setContentView(root)
        if (listOf("url", "token", "pass").all { !prefs.getString(it, "").isNullOrEmpty() } &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            root.post { join() }
    }

    private fun join() {
        wanted = true
        failures = 0
        aloneSince = SystemClock.elapsedRealtime()
        connect.isEnabled = false
        message.text = ""
        form.visibility = LinearLayout.GONE
        radio.visibility = LinearLayout.VISIBLE
        startForegroundService(android.content.Intent(this, RadioService::class.java))
        connectRoom()
    }

    private fun connectRoom() {
        val prefs = getPreferences(MODE_PRIVATE)
        val url = prefs.getString("url", "")!!
        val token = prefs.getString("token", "")!!
        val pass = prefs.getString("pass", "")!!
        gateRuns = false
        status.text = "YHDISTETÄÄN…"
        status.setBackgroundColor(Color.rgb(55, 71, 79))
        val r = LiveKit.create(
            applicationContext,
            options = RoomOptions(
                audioTrackCaptureDefaults = LocalAudioTrackOptions(
                    noiseSuppression = false, echoCancellation = false, autoGainControl = false,
                    highPassFilter = false, typingNoiseDetection = false,
                ),
            ),
            overrides = LiveKitOverrides(
                audioOptions = AudioOptions(
                    // Media-tila: ei puhelutilaa, joten kuuloke pysyy äänireittinä.
                    audioOutputType = AudioType.MediaAudioType(),
                    audioProcessorOptions = AudioProcessorOptions(capturePostProcessor = gate),
                    javaAudioDeviceModuleCustomizer = { b ->
                        b.setAudioSource(MediaRecorder.AudioSource.MIC)
                        b.setUseHardwareAcousticEchoCanceler(false)
                        b.setUseHardwareNoiseSuppressor(false)
                    },
                ),
            ),
        )
        // Vasta nyt: LiveKit.create lataa natiivikirjaston, jota avainten käsittely tarvitsee.
        val keys = BaseKeyProvider().apply { setSharedKey(pass) }
        r.e2eeOptions = E2EEOptions(keyProvider = keys)
        room = r
        tone = ToneGenerator(AudioManager.STREAM_MUSIC, 60)
        roomJob = scope.launch {
            launch {
                r.events.collect { event ->
                    when (event) {
                        is RoomEvent.TrackUnmuted -> {
                            if (event.participant is RemoteParticipant) tone?.startTone(ToneGenerator.TONE_PROP_BEEP)
                            show()
                        }
                        is RoomEvent.Disconnected -> lost("Yhteys katkesi")
                        is RoomEvent.TrackE2EEStateEvent ->
                            if (event.state.name.contains("FAILED") || event.state.name.contains("MISSING"))
                                message.text = "Salausvirhe: tarkista, että salauslause on kaikilla sama."
                        else -> show()
                    }
                }
            }
            try {
                r.connect(url, token)
                // Julkaistaan mikrofoni ja mykistetään heti: mitään ei lähde ilman PTT:tä.
                r.localParticipant.setMicrophoneEnabled(true)
                r.localParticipant.setMicrophoneEnabled(false)
                val track = r.localParticipant.getTrackPublication(Track.Source.MICROPHONE)?.track as? LocalAudioTrack
                    ?: error("mikrofonia ei voitu avata")
                micTrack = track
                var waited = 0
                while (!gateRuns && waited++ < 30) delay(100)
                keepCapturing()
                add(if (gateRuns) "Äänen portti toimii" else "VAROITUS: äänen portti ei käynnisty")
                track.addSink(sink)
                lastData = SystemClock.elapsedRealtime()
                add("Liitytty, versio 0.9")
                launch { watch() }
                failures = 0
                message.text = ""
                tone?.startTone(ToneGenerator.TONE_PROP_ACK)
                show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lost("Yhdistäminen: ${e.message}")
            }
        }
    }

    private fun headsetConnected() = audio.getDevices(AudioManager.GET_DEVICES_INPUTS).any {
        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
    }

    private var blockSum = 0.0
    private var blockCount = 0

    // Kutsutaan äänisäikeessä noin 10 ms välein; taso lasketaan 50 ms jaksoissa.
    private fun measure(data: ByteBuffer, bits: Int, sampleRate: Int) {
        if (bits != 16) return
        val samples = data.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
        while (samples.hasRemaining()) {
            val s = samples.get().toDouble()
            blockSum += s * s
            blockCount++
        }
        if (blockCount < sampleRate / 20) return
        val db = (20 * log10(sqrt(blockSum / blockCount) + 1)).toInt()
        blockSum = 0.0
        blockCount = 0
        runOnUiThread { onLevel(db) }
    }

    private fun onLevel(db: Int) {
        if (room == null || micTrack == null) return
        val now = SystemClock.elapsedRealtime()
        val headset = headsetConnected()
        lastData = now
        lastDb = db
        if (talking) { lo = minOf(lo, db); hi = maxOf(hi, db) }
        val blocked = when {
            db < OPEN_DB || talking -> ""
            !headset -> "ei kuuloketta"
            locked -> "aikarajan lukko"
            busy() != null -> "toinen puhuu: ${busy()?.identity?.value}"
            else -> ""
        }
        if (blocked != lastBlocked) { lastBlocked = blocked; if (blocked != "") add("ESTETTY ($db dB): $blocked") }
        if (visible && now - lastInfo >= 500) {
            lastInfo = now
            info.text = "Kanavalla: ${(room?.remoteParticipants?.size ?: 0) + 1}" +
                (if (headset) "" else "\nEi kuuloketta")
        }
        if (talking) {
            if (now - txStarted > MAX_TX_MS) { locked = true; setTalking(false); handler.postDelayed({ tone?.startTone(ToneGenerator.TONE_PROP_NACK) }, 400) }
        }
        // Tasoon perustuva lähetys sallitaan vain kuulokemikillä, ei koskaan puhelimen mikillä.
        if (!headset) {
            if (talking && !byButton) setTalking(false)
            return
        }
        if (db >= OPEN_DB) {
            quietSince = 0
            if (!talking && !locked && busy() == null) setTalking(true)
        } else if (db < CLOSE_DB) {
            if (quietSince == 0L) quietSince = now
            if (now - quietSince >= HANG_MS) {
                locked = false
                if (talking && !byButton) setTalking(false)
            }
        }
    }

    // Mykistys pysäyttäisi äänityksen: pidetään raita päällä, mutta vain jos portti on käytössä.
    // Palvelin näkee raidan silti mykistettynä.
    private fun keepCapturing() {
        if (gateRuns) micTrack?.enabled = true
    }

    private fun busy() = room?.remoteParticipants?.values?.firstOrNull { it.isMicrophoneEnabled }

    private fun setTalking(on: Boolean) {
        val r = room ?: return
        if (micTrack == null || on == talking) return
        if (on && (busy() != null || r.state != Room.State.CONNECTED)) {
            tone?.startTone(ToneGenerator.TONE_PROP_NACK)
            return
        }
        talking = on
        // Yksi piip, kun lähetys alkaa, ja kaksi, kun se päättyy.
        tone?.startTone(if (on) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_PROP_BEEP2)
        if (on) {
            txStarted = SystemClock.elapsedRealtime(); quietSince = 0; lo = 999; hi = 0
            add("AUKI $lastDb dB" + if (byButton) " (näytön nappi)" else "")
        } else {
            add("KIINNI ${SystemClock.elapsedRealtime() - txStarted} ms, ${minOf(lo, hi)}–$hi dB")
        }
        scope.launch {
            try {
                val ok = r.localParticipant.setMicrophoneEnabled(on)
                if (!ok) add("Mikin tilan vaihto ($on) epäonnistui")
                keepCapturing()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                add("Mikin tilan vaihto ($on): ${e.message}")
            }
        }
        show()
    }

    private fun show() {
        val r = room ?: return
        val other = busy()
        val (text, color) = when {
            r.state == Room.State.RECONNECTING -> "YHDISTETÄÄN…" to Color.rgb(55, 71, 79)
            talking -> "LÄHETYS" to Color.rgb(198, 40, 40)
            other != null -> "PUHUU: ${other.name ?: other.identity?.value}" to Color.rgb(46, 125, 50)
            else -> "VAPAA" to Color.rgb(55, 71, 79)
        }
        status.text = text
        status.setBackgroundColor(color)
    }

    // Katko: puretaan yhteys, palvelu jää päälle ja yritetään uudelleen harvenevin välein.
    private fun lost(reason: String) {
        if (room == null) return
        add(reason)
        val first = failures == 0
        closeRoom()
        // Äänimerkki vain katkon alussa, ei jokaisella uudella yrityksellä.
        if (first) ToneGenerator(AudioManager.STREAM_MUSIC, 60).let { t ->
            t.startTone(ToneGenerator.TONE_SUP_ERROR, 800)
            handler.postDelayed({ t.release() }, 1000)
        }
        status.text = "EI YHTEYTTÄ"
        status.setBackgroundColor(Color.rgb(230, 81, 0))
        message.text = reason
        failures++
        handler.removeCallbacks(retry)
        handler.postDelayed(retry, minOf(30_000L, 3_000L * failures))
    }

    private fun closeRoom() {
        val r = room ?: return
        room = null
        micTrack?.removeSink(sink)
        micTrack = null
        talking = false
        byButton = false
        locked = false
        roomJob?.cancel()
        r.disconnect()
        r.release()
        tone?.release()
        tone = null
    }

    private fun leave() {
        wanted = false
        handler.removeCallbacks(retry)
        closeRoom()
        stopService(android.content.Intent(this, RadioService::class.java))
        message.text = ""
        form.visibility = LinearLayout.VISIBLE
        radio.visibility = LinearLayout.GONE
        connect.isEnabled = true
    }

    private fun leaveAlone() {
        add("Yksin kanavalla 60 min: poistutaan")
        val t = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
        t.startTone(ToneGenerator.TONE_SUP_ERROR, 1500)
        handler.postDelayed({ t.release() }, 2000)
        leave()
        message.text = "Poistuttu kanavalta: olit yksin 60 minuuttia. Liity uudelleen napista."
    }

    override fun onStart() {
        super.onStart()
        visible = true
        show()
    }

    override fun onStop() {
        visible = false
        super.onStop()
    }

    // Takaisin-ele ei saa katkaista radiota.
    @Deprecated("")
    override fun onBackPressed() {
        if (wanted) moveTaskToBack(true) else super.onBackPressed()
    }

    override fun onDestroy() {
        leave()
        scope.cancel()
        super.onDestroy()
    }
}
