package com.my.rec
import android.app.*
import android.content.ContentValues
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.VirtualDisplay
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.view.*
import android.widget.*
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.hypot

class Rec : Service() {
  private val wm by lazy { getSystemService(WindowManager::class.java) }
  private val ui = Handler(Looper.getMainLooper())
  private var bubble: View? = null
  private val menu = mutableListOf<View>()
  private var busy = false
  @Volatile private var running = false
  @Volatile private var paused = false
  @Volatile private var offset = 0L
  private var pausedAt = 0L
  private var projection: MediaProjection? = null
  private var display: VirtualDisplay? = null
  private var video: MediaCodec? = null
  private var muxer: MediaMuxer? = null
  private var heat: PowerManager.OnThermalStatusChangedListener? = null
  private var file: ParcelFileDescriptor? = null
  private var uri: Uri? = null
  private var tracks = 0
  private var need = 1
  @Volatile private var muxing = false
  private val threads = mutableListOf<Thread>()
  private fun now() = System.nanoTime() / 1000
  override fun onBind(i: Intent?) = null

  override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
    when (i?.action) {
      "bubble" -> if (!busy) { fg(if (Build.VERSION.SDK_INT >= 34) 1 shl 30 else 0); showBubble() }
      "start" -> if (!busy) prepare(i)
      "pause" -> if (running) {
        if (paused) { offset += now() - pausedAt; paused = false; video?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
        else { pausedAt = now(); paused = true }
        getSystemService(NotificationManager::class.java).notify(1, note())
      }
      "stop" -> stopRec()
    }
    return START_NOT_STICKY
  }

  private fun action(a: String) = PendingIntent.getService(this, a.hashCode(), Intent(this, Rec::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE)
  private fun note(): Notification {
    getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("r", "التسجيل", NotificationManager.IMPORTANCE_LOW))
    val n = Notification.Builder(this, "r").setSmallIcon(R.drawable.ic).setOngoing(true)
      .setContentTitle(if (!busy) "الكورة شغالة" else if (paused) "متوقف مؤقتًا" else "جاري التسجيل")
    if (busy) {
      n.addAction(Notification.Action.Builder(null, "إيقاف", action("stop")).build())
      n.addAction(Notification.Action.Builder(null, if (paused) "استئناف" else "إيقاف مؤقت", action("pause")).build())
    }
    return n.build()
  }
  private fun fg(type: Int) = if (type == 0) startForeground(1, note()) else startForeground(1, note(), type)

  private fun params(w: Int, h: Int) = WindowManager.LayoutParams(w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
  private fun closeMenu() { menu.forEach { wm.removeView(it) }; menu.clear() }
  private fun hide() { bubble?.let { wm.removeView(it) }; bubble = null; closeMenu() }
  private fun circle(icon: Int, color: Int) = ImageView(this).apply {
    setImageResource(icon); background = round(color, 200f); setPadding(36, 36, 36, 36); setColorFilter(-1)
  }

  private fun showBubble() {
    if (bubble != null) return
    val v = circle(android.R.drawable.presence_video_online, 0xDDFF6D00.toInt())
    val lp = params(150, 150).apply { gravity = Gravity.TOP or Gravity.LEFT; x = 20; y = 500 }
    val close = circle(android.R.drawable.ic_menu_close_clear_cancel, 0xDDD32F2F.toInt())
    val cp = params(170, 170).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = 120 }
    var dx = 0f; var dy = 0f; var sx = 0; var sy = 0; var drag = false
    v.setOnTouchListener { _, e ->
      val loc = IntArray(2)
      when (e.action) {
        MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; sx = lp.x; sy = lp.y; drag = false }
        MotionEvent.ACTION_MOVE -> if (drag || abs(e.rawX - dx) + abs(e.rawY - dy) > 30) {
          if (!drag) { drag = true; closeMenu(); wm.addView(close, cp) }
          lp.x = sx + (e.rawX - dx).toInt(); lp.y = sy + (e.rawY - dy).toInt(); wm.updateViewLayout(v, lp)
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (drag) {
          close.getLocationOnScreen(loc)
          val hit = hypot(e.rawX - loc[0] - 85, e.rawY - loc[1] - 85) < 180
          wm.removeView(close)
          if (hit) { hide(); stopSelf() }
        } else toggleMenu(lp)
      }
      true
    }
    bubble = v; wm.addView(v, lp)
  }

  private fun toggleMenu(at: WindowManager.LayoutParams) {
    if (menu.isNotEmpty()) { closeMenu(); return }
    val p = getSharedPreferences("s", 0)
    val screen = wm.maximumWindowMetrics.bounds
    val left = at.x + 75 < screen.width() / 2
    val cx = at.x + 75
    val cy = (at.y + 75).coerceIn(300, screen.height() - 300)
    fun item(angle: Int, icon: Int, color: Int, label: String, run: (ImageView) -> Unit) {
      val v = circle(icon, color).apply { setPadding(30, 30, 30, 30); contentDescription = label; setOnClickListener { run(this) } }
      val r = Math.toRadians(angle.toDouble())
      val dx = (230 * Math.cos(r)).toInt() * if (left) 1 else -1
      val lp = params(130, 130).apply { gravity = Gravity.TOP or Gravity.LEFT; x = cx + dx - 65; y = cy + (230 * Math.sin(r)).toInt() - 65 }
      menu += v; wm.addView(v, lp)
    }
    fun open(c: Class<*>) { closeMenu(); startActivity(Intent(this, c).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    fun micColor() = if (p.getBoolean("mic", false)) 0xEE2E7D32.toInt() else 0xEE555A66.toInt()
    item(-65, android.R.drawable.ic_media_play, 0xEED32F2F.toInt(), "بدء التسجيل") { open(Ask::class.java) }
    item(0, android.R.drawable.ic_btn_speak_now, micColor(), "المايك") {
      val on = !p.getBoolean("mic", false)
      p.edit().putBoolean("mic", on).apply(); it.background = round(micColor(), 200f)
      Toast.makeText(this, if (on) "المايك شغال" else "المايك مقفول", 0).show()
    }
    item(65, android.R.drawable.ic_menu_preferences, 0xEE23262E.toInt(), "الإعدادات") { open(Main::class.java) }
  }

  private fun prepare(i: Intent) {
    val p = getSharedPreferences("s", 0)
    val mic = p.getBoolean("mic", false) && checkSelfPermission("android.permission.RECORD_AUDIO") == 0
    busy = true; hide()
    fg(32 or if (mic) 128 else 0)
    projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(i.getIntExtra("code", 0), i.getParcelableExtra<Intent>("data")!!)
    projection!!.registerCallback(object : MediaProjection.Callback() { override fun onStop() { stopRec() } }, ui)
    var left = p.getInt("count", 0)
    val t = TextView(this).apply { textSize = 90f; setTextColor(-1); gravity = Gravity.CENTER; background = round(0x99000000.toInt(), 300f) }
    var shown = false
    fun tick() {
      if (!busy || left <= 0) {
        if (shown) wm.removeView(t)
        if (busy) ui.postDelayed({ if (busy) try { begin(mic) } catch (e: Exception) {
          p.edit().putString("err", e.stackTraceToString().take(1200)).apply()
          stopRec(); startActivity(Intent(this, Main::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }, 300)
        return
      }
      t.text = "$left"
      if (!shown) { wm.addView(t, params(400, 400)); shown = true }
      left--; ui.postDelayed({ tick() }, 1000)
    }
    tick()
  }

  private fun begin(mic: Boolean) {
    val p = getSharedPreferences("s", 0)
    val m = resources.displayMetrics
    val b = wm.maximumWindowMetrics.bounds
    val short = p.getInt("res", 720)
    val long = short * maxOf(b.width(), b.height()) / minOf(b.width(), b.height()) / 16 * 16
    val w = if (b.width() < b.height()) short else long
    val h = if (b.width() < b.height()) long else short
    val fps = p.getInt("fps", 30)
    val vf = MediaFormat.createVideoFormat("video/avc", w, h).apply {
      setInteger("color-format", MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
      setInteger("bitrate", p.getInt("bit", 4) * 1_000_000)
      setInteger("frame-rate", fps); setInteger("priority", 0); setInteger("operating-rate", fps); setInteger("bitrate-mode", 1); setFloat("max-fps-to-encoder", fps.toFloat())
      setInteger("i-frame-interval", 2); setLong("repeat-previous-frame-after", 1_000_000L / fps)
    }
    val values = ContentValues().apply {
      put("_display_name", "rec_${System.currentTimeMillis()}.mp4"); put("mime_type", "video/mp4"); put("relative_path", "Movies/ScreenRec"); put("is_pending", 1)
    }
    uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
    file = contentResolver.openFileDescriptor(uri!!, "rw")
    muxer = MediaMuxer(file!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    val inner = p.getBoolean("inner", true) && checkSelfPermission("android.permission.RECORD_AUDIO") == 0
    need = if (inner || mic) 2 else 1
    tracks = 0; muxing = false; offset = 0; paused = false
    video = MediaCodec.createEncoderByType("video/avc").apply { configure(vf, null, null, 1) }
    val surface = video!!.createInputSurface()
    video!!.start()
    running = true
    display = projection!!.createVirtualDisplay("rec", w, h, m.densityDpi, 16, surface, null, null)
    val v = video!!
    threads += thread { var t = -1; var last = 0L; val info = MediaCodec.BufferInfo(); while (running) t = drain(v, t, last, info, 50_000).also { last = it.second }.first }
    if (need == 2) audio(inner, mic)
    heat = PowerManager.OnThermalStatusChangedListener { level ->
      val rate = p.getInt("bit", 4) * 1_000_000
      video?.setParameters(Bundle().apply { putInt("video-bitrate", if (level >= PowerManager.THERMAL_STATUS_SEVERE) rate / 2 else rate) })
    }.also { getSystemService(PowerManager::class.java).addThermalStatusListener(mainExecutor, it) }
  }

  private fun drain(c: MediaCodec, track: Int, last: Long, info: MediaCodec.BufferInfo, wait: Long): Pair<Int, Long> {
    val n = c.dequeueOutputBuffer(info, wait)
    if (n == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) synchronized(this) {
      val t = muxer!!.addTrack(c.outputFormat)
      if (++tracks == need) { muxer!!.start(); muxing = true }
      return t to last
    }
    var time = last
    if (n >= 0) {
      if (muxing && !paused && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
        time = maxOf(info.presentationTimeUs - offset, last + 1)
        info.presentationTimeUs = time
        synchronized(this) { muxer!!.writeSampleData(track, c.getOutputBuffer(n)!!, info) }
      }
      c.releaseOutputBuffer(n, false)
    }
    return track to time
  }

  @android.annotation.SuppressLint("MissingPermission")
  private fun audio(inner: Boolean, mic: Boolean) {
    val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
    val sources = mutableListOf<AudioRecord>()
    if (inner) sources += AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(32768).setAudioPlaybackCaptureConfig(
      AudioPlaybackCaptureConfiguration.Builder(projection!!).addMatchingUsage(AudioAttributes.USAGE_MEDIA)
        .addMatchingUsage(AudioAttributes.USAGE_GAME).addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()).build()
    if (mic) sources += AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC).setAudioFormat(fmt).setBufferSizeInBytes(32768).build()
    val af = MediaFormat.createAudioFormat("audio/mp4a-latm", 48000, 2).apply {
      setInteger("bitrate", 192000); setInteger("aac-profile", 2); setInteger("max-input-size", 8192)
    }
    val enc = MediaCodec.createEncoderByType("audio/mp4a-latm").apply { configure(af, null, null, 1); start() }
    sources.forEach { it.startRecording() }
    threads += thread {
      var track = -1; var last = 0L; val info = MediaCodec.BufferInfo()
      Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
      val mix = ShortArray(2048); val tmp = ShortArray(2048)
      while (running) {
        mix.fill(0)
        for (s in sources) {
          val n = s.read(tmp, 0, 2048)
          for (k in 0 until n) mix[k] = (mix[k] + tmp[k]).coerceIn(-32768, 32767).toShort()
        }
        val i = enc.dequeueInputBuffer(10_000)
        if (i >= 0) {
          enc.getInputBuffer(i)!!.apply { clear(); order(java.nio.ByteOrder.nativeOrder()).asShortBuffer().put(mix) }
          enc.queueInputBuffer(i, 0, 4096, now(), 0)
        }
        drain(enc, track, last, info, 0).let { track = it.first; last = it.second }
      }
      sources.forEach { it.stop(); it.release() }
      enc.stop(); enc.release()
    }
  }

  private fun stopRec() {
    if (!busy) return
    busy = false; running = false
    heat?.let { getSystemService(PowerManager::class.java).removeThermalStatusListener(it) }; heat = null
    threads.forEach { it.join(1000) }; threads.clear()
    display?.release(); display = null
    video?.run { runCatching { stop() }; release() }; video = null
    val ok = muxing && runCatching { muxer!!.stop() }.isSuccess
    muxer?.release(); muxer = null; muxing = false
    file?.close(); file = null
    uri?.let { if (!ok) contentResolver.delete(it, null, null) else contentResolver.update(it, ContentValues().apply { put("is_pending", 0) }, null, null); if (ok) Toast.makeText(this, "اتحفظ في Movies/ScreenRec", 1).show() }
    uri = null
    projection?.stop(); projection = null
    paused = false
    fg(if (Build.VERSION.SDK_INT >= 34) 1 shl 30 else 0); showBubble()
  }

  override fun onDestroy() { stopRec(); hide() }
}
