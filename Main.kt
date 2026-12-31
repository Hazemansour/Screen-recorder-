package com.my.rec
import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.*

fun round(color: Int, r: Float) = GradientDrawable().apply { setColor(color); cornerRadius = r }

class Main : Activity() {
  override fun onResume() {
    super.onResume()
    val p = getSharedPreferences("s", 0)
    val err = p.getString("err", null) ?: return
    p.edit().remove("err").apply()
    AlertDialog.Builder(this).setTitle("فشل التسجيل (صوّر الرسالة دي)").setMessage(err).setPositiveButton("تمام", null).show()
  }

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    val p = getSharedPreferences("s", 0)
    val box = LinearLayout(this).apply { orientation = 1; setPadding(48, 96, 48, 48); layoutDirection = View.LAYOUT_DIRECTION_RTL }
    fun text(s: String, size: Float) = TextView(this).apply { text = s; textSize = size; setTextColor(Color.WHITE); setPadding(32, 32, 32, 32) }
    fun add(v: View) = box.addView(v, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 24 })
    fun choice(title: String, key: String, def: Int, values: List<Int>, names: List<String>) {
      val v = text("", 17f).apply { background = round(0xFF23262E.toInt(), 36f) }
      fun show() { v.text = "$title\n${names[values.indexOf(p.getInt(key, def))]}" }
      show()
      v.setOnClickListener {
        AlertDialog.Builder(this).setTitle(title).setItems(names.toTypedArray()) { _, i -> p.edit().putInt(key, values[i]).apply(); show() }.show()
      }
      add(v)
    }
    fun toggle(title: String, key: String, def: Boolean) = add(Switch(this).apply {
      text = title; textSize = 17f; setPadding(32, 32, 32, 32); background = round(0xFF23262E.toInt(), 36f)
      isChecked = p.getBoolean(key, def)
      setOnCheckedChangeListener { _, c -> p.edit().putBoolean(key, c).apply() }
    })
    add(text("● مسجل الشاشة", 26f))
    add(text("تشغيل الكورة العائمة", 19f).apply {
      gravity = Gravity.CENTER; background = round(0xFFFF6D00.toInt(), 90f)
      setOnClickListener {
        if (!Settings.canDrawOverlays(this@Main))
          startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        else { startForegroundService(Intent(this@Main, Rec::class.java).setAction("bubble")); moveTaskToBack(true) }
      }
    })
    choice("الدقة", "res", 720, listOf(480, 720, 1080), listOf("480p", "720p", "1080p"))
    val rates = listOf(2, 4, 6, 8, 12, 16, 20)
    choice("البت ريت", "bit", 4, rates, rates.map { "$it Mbps" })
    val fps = listOf(30, 40, 50, 60)
    choice("الفريمات", "fps", 30, fps, fps.map { "$it FPS" })
    choice("العد التنازلي", "count", 0, listOf(0, 3, 5), listOf("بدون", "3 ثواني", "5 ثواني"))
    toggle("صوت الجهاز", "inner", true)
    toggle("المايك", "mic", false)
    setContentView(ScrollView(this).apply { setBackgroundColor(0xFF121318.toInt()); addView(box) })
    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, "android.permission.POST_NOTIFICATIONS"), 1)
  }
}

class Ask : Activity() {
  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    if (b == null) startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 1)
  }
  override fun onActivityResult(q: Int, r: Int, d: Intent?) {
    if (r == RESULT_OK && d != null)
      startForegroundService(Intent(this, Rec::class.java).setAction("start").putExtra("code", r).putExtra("data", d))
    finish()
  }
}
