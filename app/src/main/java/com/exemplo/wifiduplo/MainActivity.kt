package com.exemplo.wifiduplo

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.*
import android.net.wifi.WifiManager
import android.os.*
import android.provider.Settings
import android.view.Gravity
import android.widget.*

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var wifi: Switch
    private lateinit var hotspot: Switch
    private lateinit var networks: LinearLayout
    private lateinit var clients: LinearLayout
    private var lastScan = 0L
    private val refresh = object : Runnable {
        override fun run() { update(); handler.postDelayed(this, 1000) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun box(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
    }

    private fun iosSwitch(name: String) = Switch(this).apply {
        text = name; textSize = 18f; setTextColor(Color.WHITE)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        showText = false; splitTrack = false
        thumbTintList = null; trackTintList = null
        thumbDrawable = InsetDrawable(GradientDrawable().apply {
            shape = GradientDrawable.OVAL; setColor(Color.WHITE); setSize(dp(27), dp(27))
        }, dp(2))
        trackDrawable = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_checked), box(Color.rgb(48, 209, 88), 16))
            addState(intArrayOf(), box(Color.rgb(57, 57, 61), 16))
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        wifi = iosSwitch("Wi-Fi")
        hotspot = iosSwitch("Hotspot")
        // o Android não deixa apps comuns ligar o Wi-Fi: abre o painel do sistema
        wifi.setOnClickListener {
            update()
            startActivity(Intent(if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_WIFI
                else Settings.ACTION_WIFI_SETTINGS))
        }
        hotspot.setOnClickListener {
            if (hotspot.isChecked) begin()
            else stopService(Intent(this, ProxyService::class.java))
        }
        status = TextView(this).apply {
            textSize = 17f; setTextColor(Color.LTGRAY); setTextIsSelectable(true)
            setPadding(dp(16), dp(20), dp(16), 0)
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = box(Color.rgb(28, 28, 30), 12)
            networks = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            clients = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            addView(wifi); addView(networks); addView(hotspot); addView(clients)
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            gravity = Gravity.TOP
            setBackgroundColor(Color.BLACK)
            setPadding(dp(16), dp(32), dp(16), dp(16))
            addView(card); addView(status)
            addView(TextView(context).apply {
                textSize = 14f; setTextColor(Color.GRAY); setPadding(dp(16), dp(24), dp(16), 0)
                text = "Dicas\n• Ligue primeiro o Wi-Fi e desligue o hotspot do Android.\n" +
                    "• Ligue a Localização para ver as redes.\n" +
                    "• No outro aparelho: Wi-Fi > rede mostrada > Proxy > Manual."
            })
        }
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.BLACK); addView(page) })
        requestPermissions(needed() + Manifest.permission.ACCESS_FINE_LOCATION + Manifest.permission.ACCESS_COARSE_LOCATION, 2)
    }

    private fun update() {
        wifi.isChecked = getSystemService(WifiManager::class.java).isWifiEnabled
        hotspot.isChecked = ProxyService.status != "Desligado"
        status.text = ProxyService.status
        listNetworks()
        val active = ProxyService.devices.filterValues { System.currentTimeMillis() - it < 300_000 }.keys
        rows(clients, if (!hotspot.isChecked) emptyList() else
            listOf("Aparelhos usando a internet: ${active.size}") +
            active.sorted().mapIndexed { i, ip -> ProxyService.names[ip] ?: "Aparelho ${i + 1}" })
    }

    private fun rows(box: LinearLayout, items: List<String>, click: (() -> Unit)? = null) {
        box.removeAllViews()
        items.forEach { item ->
            box.addView(TextView(this).apply {
                text = item; textSize = 15f; setTextColor(Color.LTGRAY)
                setPadding(dp(32), dp(8), dp(16), dp(8))
                click?.let { c -> setOnClickListener { c() } }
            })
        }
    }

    @Suppress("DEPRECATION")
    private fun listNetworks() {
        val manager = getSystemService(WifiManager::class.java)
        if (!manager.isWifiEnabled) return rows(networks, emptyList())
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            return rows(networks, listOf("Permita a localização para ver as redes"))
        val now = SystemClock.elapsedRealtime()
        if (lastScan == 0L || now - lastScan > 30_000) { lastScan = now; manager.startScan() }
        val names = manager.scanResults.sortedByDescending { it.level }
            .filter { it.SSID.isNotEmpty() }.map { it.SSID }.distinct().take(15)
        rows(networks, names.ifEmpty { listOf("Procurando... (ligue a Localização)") }) {
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        }
    }

    private fun needed() = if (Build.VERSION.SDK_INT >= 33)
        arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.POST_NOTIFICATIONS)
    else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

    private fun begin() {
        if (checkSelfPermission(needed()[0]) != PackageManager.PERMISSION_GRANTED) requestPermissions(needed(), 1)
        else startForegroundService(Intent(this, ProxyService::class.java))
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        if (code != 1) return
        if (checkSelfPermission(needed()[0]) == PackageManager.PERMISSION_GRANTED) begin()
        else Toast.makeText(this, "Permissão negada. Libere nas configurações.", Toast.LENGTH_LONG).show()
    }

    override fun onResume() { super.onResume(); handler.post(refresh) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(refresh) }
}
