package com.sotfar.permitnav

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import java.util.Locale

/**
 * Foreground service: keeps GPS and voice running with the screen off.
 * Mode "gps" uses real location; mode "sim" drives a fake truck along the route.
 */
class NavService : Service(), LocationListener, TextToSpeech.OnInitListener {

    companion object {
        const val EXTRA_MODE = "mode"
        const val EXTRA_SIM_MPH = "sim_mph"
        private const val CH = "nav"
        @Volatile var engine: NavEngine? = null
        @Volatile var running = false
        /** UI listener, called on the main thread. */
        var listener: ((NavState, String?) -> Unit)? = null
        var lastState: NavState? = null
        var lastSaid: String? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var lm: LocationManager? = null
    private var simAlong = 0.0
    private var simMps = 0.0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        val t = tts ?: return
        if (status == TextToSpeech.SUCCESS) {
            val r = t.setLanguage(Locale("ru", "RU"))
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) t.setLanguage(Locale.US)
            ttsReady = true
            speak("Навигация по пермиту запущена.")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (engine == null) { stopSelf(); return START_NOT_STICKY }
        startInForeground()
        running = true
        when (intent?.getStringExtra(EXTRA_MODE)) {
            "sim" -> {
                simMps = (intent.getIntExtra(EXTRA_SIM_MPH, 65)) * 0.44704
                simAlong = 0.0
                main.post(simTick)
            }
            else -> startGps()
        }
        return START_STICKY
    }

    @SuppressLint("MissingPermission") // checked in MainActivity before starting
    private fun startGps() {
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        lm?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
    }

    private val simTick = object : Runnable {
        override fun run() {
            val e = engine ?: return
            val (la, lo) = e.pointAt(simAlong)
            handleFix(la, lo, simMps)
            simAlong += simMps
            if (simAlong <= e.totalM + simMps) main.postDelayed(this, 1000L)
        }
    }

    // Older Android (< 11) has no default bodies for these, so implement them.
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) { speak("GPS выключен.") }

    // previous fix, to estimate speed when the GPS doesn't report it
    private var prev: Location? = null

    override fun onLocationChanged(loc: Location) {
        var v = if (loc.hasSpeed()) loc.speed.toDouble() else 0.0
        prev?.let { p ->
            if (!loc.hasSpeed()) {
                val dt = (loc.time - p.time) / 1000.0
                if (dt > 0) v = loc.distanceTo(p) / dt
            }
        }
        prev = loc
        handleFix(loc.latitude, loc.longitude, v)
    }

    private fun handleFix(lat: Double, lon: Double, v: Double) {
        val e = engine ?: return
        val (st, say) = e.update(lat, lon, v)
        say.forEach { speak(it) }
        val said = say.lastOrNull()
        lastState = st
        if (said != null) lastSaid = said
        listener?.invoke(st, said)
        updateNotification(st)
        if (st.finished) main.postDelayed({ stopSelf() }, 8000L)
    }

    private fun speak(s: String) {
        if (ttsReady) tts?.speak(s, TextToSpeech.QUEUE_ADD, null, s.hashCode().toString())
    }

    // ---- notification ----
    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CH, "Навигация", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_menu_directions)
            .setContentTitle("PermitNav")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun startInForeground() {
        val n = buildNotification("Ведение по маршруту пермита")
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        else startForeground(1, n)
    }

    private fun updateNotification(st: NavState) {
        val e = engine ?: return
        val step = e.steps.getOrNull(st.stepIndex)
        val text = if (st.finished) "Финиш" else "${NavEngine.fmtDist(st.distToNextM)} — ${step?.text ?: ""}"
        getSystemService(NotificationManager::class.java).notify(1, buildNotification(text))
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacksAndMessages(null)
        lm?.removeUpdates(this)
        tts?.stop(); tts?.shutdown()
        super.onDestroy()
    }
}
