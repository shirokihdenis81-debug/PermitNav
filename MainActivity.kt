package com.sotfar.permitnav

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var title: TextView
    private lateinit var big: TextView
    private lateinit var next: TextView
    private lateinit var info: TextView
    private lateinit var said: TextView
    private lateinit var json: EditText
    private lateinit var steps: TextView
    private lateinit var mph: TextView
    private lateinit var seek: SeekBar
    private var pendingMode: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        title = findViewById(R.id.title); big = findViewById(R.id.big); next = findViewById(R.id.next)
        info = findViewById(R.id.info); said = findViewById(R.id.said); json = findViewById(R.id.json)
        steps = findViewById(R.id.steps); mph = findViewById(R.id.mph); seek = findViewById(R.id.seek)

        val prefs = getSharedPreferences("route", MODE_PRIVATE)
        prefs.getString("json", null)?.let { json.setText(it); loadRoute(it, quiet = true) }

        findViewById<Button>(R.id.paste).setOnClickListener {
            val cm = getSystemService(ClipboardManager::class.java)
            val t = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
            if (t.isNullOrBlank()) toast("Буфер обмена пуст") else { json.setText(t); loadRoute(t) }
        }
        findViewById<Button>(R.id.load).setOnClickListener { loadRoute(json.text.toString()) }
        findViewById<Button>(R.id.gps).setOnClickListener { start("gps") }
        findViewById<Button>(R.id.sim).setOnClickListener { start("sim") }
        findViewById<Button>(R.id.stop).setOnClickListener { stopService(Intent(this, NavService::class.java)); info.text = "Остановлено" }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { mph.text = "Симуляция: ${simMph()} mph" }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        mph.text = "Симуляция: ${simMph()} mph"
    }

    private fun simMph() = 25 + seek.progress * 5   // 25..75

    private fun loadRoute(text: String, quiet: Boolean = false) {
        try {
            val (t, list) = NavEngine.parse(text)
            NavService.engine = NavEngine(list)
            getSharedPreferences("route", MODE_PRIVATE).edit().putString("json", text).apply()
            title.text = t.ifBlank { "Маршрут загружен" }
            steps.text = list.mapIndexed { i, s -> "${i + 1}. ${s.road} — ${s.text}" }.joinToString("\n")
            big.text = NavEngine.fmtDist(NavService.engine!!.totalM)
            next.text = "Маршрут: ${list.size} манёвров"
            if (!quiet) toast("Маршрут загружен")
        } catch (e: Exception) {
            if (!quiet) toast("Не получилось прочитать маршрут: ${e.message}")
        }
    }

    private fun start(mode: String) {
        if (NavService.engine == null) { toast("Сначала загрузи маршрут"); return }
        val need = mutableListOf<String>()
        // Android 14 needs location permission for a location-type foreground service, even in simulation
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) need += Manifest.permission.ACCESS_FINE_LOCATION
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) need += Manifest.permission.POST_NOTIFICATIONS
        if (need.isNotEmpty()) { pendingMode = mode; requestPermissions(need.toTypedArray(), 1); return }
        stopService(Intent(this, NavService::class.java))
        NavService.engine = NavEngine(NavService.engine!!.steps)   // fresh run: reset position and spoken prompts
        NavService.lastState = null; NavService.lastSaid = null
        val i =Intent(this, NavService::class.java).putExtra(NavService.EXTRA_MODE, mode).putExtra(NavService.EXTRA_SIM_MPH, simMph())
        ContextCompat.startForegroundService(this, i)
        info.text = if (mode == "sim") "Симуляция ${simMph()} mph" else "Жду GPS…"
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(rc, p, r)
        val m = pendingMode ?: return
        pendingMode = null
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) { toast("Без доступа к местоположению навигация не работает"); return }
        start(m)
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    override fun onResume() {
        super.onResume()
        NavService.listener = { st, s -> show(st, s) }
        NavService.lastState?.let { show(it, NavService.lastSaid) }
    }

    override fun onPause() { NavService.listener = null; super.onPause() }

    private fun show(st: NavState, s: String?) {
        val e = NavService.engine ?: return
        if (st.finished) { big.text = "Финиш"; next.text = ""; return }
        val step = e.steps[st.stepIndex]
        big.text = NavEngine.fmtDist(st.distToNextM)
        next.text = "${step.road}  ${step.text}"
        val left = (st.totalM - st.alongM) / NavEngine.MI
        info.text = "%.0f mph · осталось %.0f mi%s".format(st.speedMps / 0.44704, left, if (st.offRoute) " · ВНЕ МАРШРУТА" else "")
        info.setTextColor(if (st.offRoute) 0xFFC8102E.toInt() else 0xFF9AA2AB.toInt())
        if (s != null) { said.text = "🔊 $s"; said.visibility = View.VISIBLE }
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
}
