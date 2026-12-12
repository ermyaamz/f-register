package app.tether.client.calls

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import app.tether.audio.OpusCodec
import app.tether.audio.PcmuCodec
import app.tether.audio.VoiceCodec
import app.tether.client.model.AudioPort
import app.tether.client.model.Call
import app.tether.core.AudioFrame
import app.tether.core.G711
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.sqrt

/**
 * Two-way call audio, the Android counterpart of the iPhone's CallAudio: the microphone (VOICE_COMMUNICATION, with
 * the platform's echo canceller and noise suppressor) → codec → link, and link → codec → [PlayoutBuffer] → AudioTrack.
 * It runs while a local call is up ([engine]); on an outgoing call a local ringback plays once the Android phone says
 * the far end rings, until the far end is heard ([RingbackGate]; on VoLTE the downlink is silent while dialing). The codec comes from the Android phone's audio.start.
 */
class CallAudio(private val send: (AudioFrame) -> Boolean, private val log: (String) -> Unit,
                private val hasMicPermission: () -> Boolean = { true }, private val onMic: () -> Unit = {},
                requireMicForeground: Boolean) : AudioPort {
    private val gate = UplinkGate { log(it) }
    /** The recorder could not be created or did not initialise (cleared when the call audio stops). */
    @Volatile var recorderFailed = false; private set
    /** The recorder delivered only digital silence in the connected call (cleared when sound comes or the audio stops). */
    @Volatile var captureSilent = false; private set
    @Volatile private var codec: VoiceCodec? = null
    @Volatile private var playRate = 16000
    @Volatile private var playout = PlayoutBuffer(16000)
    @Volatile private var running = false
    @Volatile private var wanted = false
    @Volatile var muted = false
    /**
     * When the local ringback plays (from `alerting`, or the fallback; never again for a call once its far end was
     * heard). Guarded by itself: the tracker (main thread), the decode thread and the play thread use it.
     */
    private val ringGate = RingbackGate()
    /** The busy / failure tone of a call that just ended ([CallEndTone]), played instead of the far end's audio. */
    @Volatile var endTone: CallEndTone? = null
        set(v) { field = v; if (v != null) ringbackStop() }
    private var seq = 0
    private var lastSeq = -1
    private var playThread: Thread? = null
    private var recThread: Thread? = null
    private val lock = Any()
    private val micForeground = MicForeground(requireMicForeground)
    @Volatile private var recorderEpoch = 0L
    /** Decodes downlink frames off the link thread (the iPhone's audio queue); frames are stamped before they get here. */
    private val decoder = Executors.newSingleThreadExecutor { Thread(it, "call-decode").apply { isDaemon = true } }

    // Statistics (logged at stop, in the Link log).
    @Volatile private var frames = 0
    @Volatile private var lost = 0
    /** Of [frames], those that held the far end's voice ([SpeechLevel]): a "no sound" report shows whether speech came. */
    @Volatile private var speechFrames = 0
    private var lastArrival = 0L
    private var jitterSum = 0.0
    private var worstGap = 0.0

    /** An outgoing call is followed for its ringback (it plays now, or will once the far end rings or the fallback starts). */
    val ringback: Boolean get() = synchronized(ringGate) { ringGate.armed }
    /** Our ringback should sound now (the far end rings, or the fallback, and nothing audible from the far end yet). */
    val ringbackAudible: Boolean get() { val now = ringClockNow(); return synchronized(ringGate) { ringGate.plays(now) } }
    /** A copy of the ringback state, for the call tracker's log. */
    fun ringbackGate(): RingbackGate = synchronized(ringGate) { ringGate.copy() }
    /** A call was placed on this phone (before the Android phone reports it). */
    fun ringbackDialed() { val now = ringClockNow(); synchronized(ringGate) { ringGate.dialed(now) } }
    /** Every call update the call tracker shows. */
    fun ringbackUpdate(c: Call) {
        val now = ringClockNow()
        synchronized(ringGate) { ringGate.update(c.cid, c.state, !c.isIncoming, c.alerting, now) }
    }
    /** The call ended or was hung up here: no ringback. */
    fun ringbackStop() = synchronized(ringGate) { ringGate.stop() }
    private fun ringClockNow() = System.nanoTime() / 1e9

    /** From the call tracker after every call update: the microphone goes out only while a call here is connected. */
    fun setUplink(open: Boolean) = gate.set(open)

    /** For a problem report: the uplink gate (wanted, open) and the last call's playout figures. */
    val uplinkWanted get() = gate.isWanted
    val uplinkOpen get() = gate.isOpen
    @Volatile var lastStats: String? = null; private set

    /** A visible call screen can retry a rejected promotion or a recorder that failed to open. */
    internal fun requestMicForeground(visible: Boolean): Long? = synchronized(lock) {
        val request = micForeground.request(visible)
        if (request != null) log("microphone foreground service requested")
        else if (visible) startRecorderLocked(playRate, playout)
        request
    }

    internal fun micForegroundRequestIsCurrent(token: Long): Boolean = synchronized(lock) {
        micForeground.token == token
    }

    internal fun completeMicForeground(token: Long, result: MicForeground.State, detail: String? = null) = synchronized(lock) {
        if (!micForeground.complete(token, result)) return@synchronized
        val message = when (result) {
            MicForeground.State.ACTIVE -> "microphone foreground service activated"
            MicForeground.State.LEGACY -> "microphone foreground service type unavailable on this Android version"
            MicForeground.State.NEEDS_VISIBLE_ACTIVITY -> "microphone foreground service waiting for visible call screen"
            MicForeground.State.START_REJECTED -> "foreground service start rejected"
            MicForeground.State.PROMOTION_REJECTED -> "microphone foreground service promotion rejected"
            MicForeground.State.PERMISSION_MISSING -> "microphone runtime permission missing"
            else -> return@synchronized
        }
        log(if (detail == null) message else "$message: $detail")
        if (result == MicForeground.State.ACTIVE || result == MicForeground.State.LEGACY) startRecorderLocked(playRate, playout)
        onMic()
    }

    internal fun endMicForeground(): Long = synchronized(lock) {
        recorderEpoch++
        micForeground.reset()
    }

    internal fun micServiceStopped() = synchronized(lock) {
        recorderEpoch++
        micForeground.reset(MicForeground.State.SERVICE_STOPPED)
    }

    internal val micForegroundState: MicForeground.State get() = synchronized(lock) { micForeground.state }

    /** A local call is up (dialing, ringing answered, active, held): the engine runs. */
    fun engine(on: Boolean) = synchronized(lock) {
        wanted = on
        if (on && !running) startLocked() else if (!on && running) stopLocked()
    }

    override fun configure(codec: String, rate: Int, bitrate: Int) = synchronized(lock) {
        val c: VoiceCodec = try { if (codec == "opus") OpusCodec(rate, bitrate) else PcmuCodec() } catch (t: Throwable) { log("opus unavailable: $t"); PcmuCodec() }
        this.codec?.release()
        this.codec = c
        lastSeq = -1
        gate.phoneTakesAgain()
        log("audio start: ${c.name} @ ${c.rate} Hz")
        // A different rate needs a new player and recorder.
        if (running && c.rate != playRate) { stopLocked(); startLocked() }
        // A new audio.start mid-call (a relink: the Android phone restarts the frame numbers at 0) is a new stream: what
        // is queued is from before the gap, and the arrival statistics start again.
        else if (running && frames > 0) playout.reset()
    }

    override fun remoteStopped() = synchronized(lock) { codec?.release(); codec = null }

    override fun remoteUplink(on: Boolean) = gate.phone(on)

    /** Call over: everything back to the start (the sequence number counts for a whole call only). */
    fun stop() = synchronized(lock) {
        wanted = false
        micForeground.reset()
        if (running) stopLocked()
        codec?.release(); codec = null
        ringbackStop(); muted = false; seq = 0; endTone = null
        gate.reset(); captureSilent = false; recorderFailed = false
    }

    /** Link thread: the arrival is stamped as the frame comes off the link, not when the decode thread gets to it. */
    override fun frame(f: AudioFrame) {
        if (!running) return
        val at = System.nanoTime()
        decoder.execute { synchronized(lock) { receive(f, at) } }
    }

    private fun receive(f: AudioFrame, now: Long) {
        var k = codec ?: return
        if (!running || f.codec != k.id) return
        // µ-law frames say their rate by their length ([DownlinkRate]): the Android phone 1.2.6 sent 16 kHz as "8 kHz"
        // after a reconnect. Play them, and send the microphone, at the rate they carry.
        val carried = DownlinkRate.of(f.codec, k.rate, f.payload.size)
        if (carried != k.rate) {
            log("call audio: µ-law frames of ${f.payload.size} bytes carry $carried Hz (announced ${k.rate} Hz): playing them at $carried Hz")
            k = PcmuAt(carried)
            codec = k
            stopLocked(); startLocked()
        }
        var missing = 0
        if (lastSeq >= 0) {
            val gap = ((f.seq - lastSeq) and 0xffff).let { if (it > 0x8000) it - 0x10000 else it }
            if (gap <= 0) return                  // late / duplicate: drop
            if (gap > 1) { lost += gap - 1; missing = minOf(gap - 1, 50) }
        }
        lastSeq = f.seq
        if (lastArrival != 0L && now > lastArrival) { val g = (now - lastArrival) / 1e6; jitterSum += abs(g - 20); worstGap = maxOf(worstGap, g) }
        lastArrival = now
        frames++
        val buffer = playout
        val sameRate = k.rate == playRate
        // Frames the Android phone dropped for lateness: the decoder's concealment takes their place (up to two, as the
        // Android phone does for the uplink). It runs before this frame is decoded: concealment continues from the last
        // decoded frame, and the decoder then moves smoothly into this one.
        var filled = 0
        if (missing in 1..2) repeat(missing) { k.conceal()?.let { plc -> if (sameRate) buffer.push(plc, at = now, concealed = true); filled++ } }
        val pcm = k.decode(f.payload) ?: return
        if (SpeechLevel.isSpeech(pcm)) speechFrames++
        if (ringback) {
            // Network ringback, an announcement or the answer is audible: no local tone for this call any more (also
            // before the far end rings: the network then plays its own).
            var e = 0.0
            for (s in pcm) e += s.toDouble() * s
            if (sqrt(e / maxOf(1, pcm.size)) > 300) { synchronized(ringGate) { ringGate.farEndHeard() }; log("far end audible: local ringback off") }
        }
        // Arrival time and lost frames feed the playout's jitter statistics (its target follows the arrival spread).
        if (sameRate) buffer.push(pcm, at = now, missing = missing - filled)
    }

    private fun startLocked() {
        val rate = codec?.rate ?: 16000
        playRate = rate
        val buffer = PlayoutBuffer(rate)
        playout = buffer
        frames = 0; lost = 0; speechFrames = 0; lastArrival = 0; jitterSum = 0.0; worstGap = 0.0
        running = true
        val tenMs = rate / 100
        playThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(maxOf(min, tenMs * 2 * 4))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()
            } catch (t: Throwable) { log("player not created: $t"); return@Thread }
            track.play()
            val f = FloatArray(tenMs); val out = ShortArray(tenMs)
            var phase = 0.0; var clock = 0
            var toneGen: CallEndToneGenerator? = null
            try {
                while (running && playout === buffer) {
                    buffer.pull(f, tenMs)
                    if (ringbackAudible) {
                        // 425 Hz, 1 s on / 4 s off, 5 ms ramps (the ITU ringback most networks use); it starts with the
                        // tone (the clock is 0 while it is off).
                        for (i in 0 until tenMs) {
                            val pos = clock % (rate * 5); val edge = rate / 200
                            val env = if (pos >= rate) 0.0 else minOf(pos, rate - pos, edge).toDouble() / edge
                            f[i] = (0.12 * env * sin(phase)).toFloat()
                            phase += 2 * PI * 425 / rate; if (phase > 2 * PI) phase -= 2 * PI
                            clock++
                        }
                    } else clock = 0
                    // A call that ended busy / failed: its tone replaces everything else (the far end is gone).
                    val tone = endTone
                    if (tone == null) toneGen = null
                    else { if (toneGen?.tone != tone) toneGen = CallEndToneGenerator(tone, rate); toneGen?.fill(f, tenMs) }
                    for (i in 0 until tenMs) out[i] = (f[i] * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
                    track.write(out, 0, tenMs)   // blocking: paces this thread
                }
            } finally { runCatching { track.stop() }; track.release() }
        }, "call-play").apply { start() }
        startRecorderLocked(rate, buffer)
        log("call audio started @ $rate Hz")
    }

    @SuppressLint("MissingPermission") // Permission and the current call are checked again on the recorder thread.
    private fun startRecorderLocked(rate: Int, buffer: PlayoutBuffer) {
        val permission = hasMicPermission()
        if (running && !permission) {
            log("microphone runtime permission missing")
            onMic()
        }
        if (!micForeground.canStart(running && endTone == null, permission, recThread != null)) return
        val epoch = recorderEpoch
        recorderFailed = false
        captureSilent = false
        val worker = Thread({
            var recorder: AudioRecord? = null
            val effects = mutableListOf<android.media.audiofx.AudioEffect>()
            var recording = false
            try {
                if (!recorderCurrent(buffer, epoch) || endTone != null || !hasMicPermission()) return@Thread
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val frame = rate / 50
                val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(min, frame * 2 * 4))
                recorder = rec
                check(rec.state == AudioRecord.STATE_INITIALIZED) { "recorder was not initialized" }
                runCatching { AcousticEchoCanceler.create(rec.audioSessionId) }.getOrNull()?.let(effects::add)
                runCatching { NoiseSuppressor.create(rec.audioSessionId) }.getOrNull()?.let(effects::add)
                runCatching { AutomaticGainControl.create(rec.audioSessionId) }.getOrNull()?.let(effects::add)
                effects.forEach { runCatching { it.enabled = true } }
                if (!recorderCurrent(buffer, epoch) || endTone != null || !hasMicPermission()) return@Thread
                rec.startRecording()
                check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "recorder did not start" }
                recording = true
                log("microphone recording started @ $rate Hz")

                val pcm = ShortArray(frame)
                val detector = SilenceDetector(rate)
                val silence = ShortArray(frame)
                while (recorderCurrent(buffer, epoch) && hasMicPermission()) {
                    var got = 0
                    while (got < frame && recorderCurrent(buffer, epoch)) {
                        val n = rec.read(pcm, got, frame - got)
                        check(n >= 0) { "recorder read failed ($n)" }
                        if (n == 0) break
                        got += n
                    }
                    if (got < frame || !recorderCurrent(buffer, epoch)) continue
                    val k = codec ?: continue
                    if (k.rate != rate) continue
                    // Not connected yet (dialing, ringing, held): the microphone is read and dropped, nothing is sent.
                    when (gate.admit()) {
                        UplinkGate.Admit.HOLD -> continue
                        UplinkGate.Admit.OPENED -> detector.reset()
                        UplinkGate.Admit.SEND -> Unit
                    }
                    when (detector.feed(pcm, frame)) {
                        SilenceDetector.Event.SILENT -> {
                            captureSilent = true
                            log("microphone: only silence for ${MicPolicy.SILENT_AFTER_SECONDS.toInt()} s of the connected call (permission granted): the other side hears nothing")
                            onMic()
                        }
                        SilenceDetector.Event.SOUND -> { captureSilent = false; log("microphone: sound again"); onMic() }
                        null -> Unit
                    }
                    val input = if (muted) silence else pcm
                    // `seq` keeps counting across restarts (rate changes): the Android phone drops frames whose number goes back.
                    for (payload in k.encode(input)) {
                        if (!recorderCurrent(buffer, epoch) || !hasMicPermission()) break
                        send(AudioFrame(k.id, seq++ and 0xffff, payload))
                    }
                }
            } catch (e: RuntimeException) {
                if (recorderCurrent(buffer, epoch)) {
                    val stage = if (recording) "capture failed" else "initialization failed"
                    log("AudioRecord $stage (${e.javaClass.simpleName})")
                    recorderFailed = true
                    onMic()
                }
            } finally {
                recorder?.let { runCatching { it.stop() } }
                effects.forEach { runCatching { it.release() } }
                recorder?.let { runCatching { it.release() } }
                synchronized(lock) {
                    recThread = null
                    if (epoch != recorderEpoch) startRecorderLocked(playRate, playout)
                }
            }
        }, "call-rec")
        recThread = worker
        worker.start()
    }

    private fun recorderCurrent(buffer: PlayoutBuffer, epoch: Long): Boolean =
        running && playout === buffer && recorderEpoch == epoch

    private fun stopLocked() {
        running = false
        recorderEpoch++
        playThread?.join(500)
        playThread = null
        val b = playout
        val ms = 1000.0 / playRate
        lastStats = String.format(Locale.ROOT, "playout delay %.0f ms (target %.0f, arrival spread asks %.0f), underruns %d, " +
            "concealed %.0f ms (%d frames by the decoder), trimmed %.0f ms (speech %.0f ms), added %.0f ms, lost %d of %d frames, " +
            "speech %d frames, arrival jitter %.1f ms, worst gap %.0f ms, drift %.0f ppm",
            b.meanBuffered * ms, b.target * ms, b.jitterFloor * ms, b.underruns, b.concealedSamples * ms, b.concealedFrames,
            b.trimmed * ms, b.speechTrimmed * ms, b.inserted * ms, lost, frames, speechFrames, if (frames > 1) jitterSum / (frames - 1) else 0.0, worstGap, b.driftPpm)
        log("call audio: $lastStats")
    }
}

/** G.711 µ-law at [rate]: 8 kHz as meant, 16 kHz when the Android phone sends µ-law at its helper's rate ([DownlinkRate]). */
private class PcmuAt(override val rate: Int) : VoiceCodec {
    override val id = AudioFrame.PCMU
    override val name = "pcmu"
    override fun encode(pcm: ShortArray) = listOf(G711.encode(pcm))
    override fun decode(frame: ByteArray) = G711.decode(frame)
}
