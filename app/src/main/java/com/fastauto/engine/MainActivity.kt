package com.fastauto.engine

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_MEDIA_PROJECTION = 1001
        private const val REQ_OVERLAY_PERMISSION = 1002
        private const val REQ_POST_NOTIFICATIONS = 1003
    }

    private lateinit var statusText: TextView
    private lateinit var batteryStatusText: TextView
    private lateinit var batteryBtn: Button

    private val engineStateListener: (Boolean) -> Unit = { ready ->
        updateEngineStatusText(ready)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Daftarkan controller overlay alat bidik agar hidup di bawah siklus ScreenCaptureService
        ScreenCaptureService.registerPickerHostFactory { ctx ->
            FloatingPickerController(ctx)
        }

        setupUI()
        requestNotificationPermissionIfNeeded()
    }

    override fun onStart() {
        super.onStart()
        ScreenCaptureService.addStateListener(engineStateListener)
    }

    override fun onResume() {
        super.onResume()
        updateAllStatus()
    }

    override fun onStop() {
        ScreenCaptureService.removeStateListener(engineStateListener)
        super.onStop()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQ_POST_NOTIFICATIONS
                )
            }
        }
    }

    private fun setupUI() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#121212"))
            isFillViewport = true
        }

        val mainLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(20))
        }

        ViewCompat.setOnApplyWindowInsetsListener(mainLayout) { v, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(
                dp(16) + sysBars.left,
                dp(16) + sysBars.top,
                dp(16) + sysBars.right,
                dp(20) + sysBars.bottom
            )
            insets
        }

        val title = TextView(this).apply {
            text = "⚡ FastAuto Area Color Plugin"
            textSize = 23f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(4))
        }
        mainLayout.addView(title)

        val subtitle = TextView(this).apply {
            text = "Mesin Pemindai Area One-Shot (True-Idle V3.0) untuk Automate.\n\n" +
                "PENTING: Tutup alat bidik (klik ✕) sebelum menjalankan flow Automate agar overlay tidak menghalangi layar dan sesi kembali 100% True-Idle."
            textSize = 13.5f
            setTextColor(Color.LTGRAY)
            setPadding(0, 0, 0, dp(10))
        }
        mainLayout.addView(subtitle)

        statusText = TextView(this).apply {
            text = "Mesin Area RAM: Memeriksa..."
            textSize = 14.5f
            setTextColor(Color.parseColor("#00E676"))
            setPadding(0, 0, 0, dp(4))
        }
        mainLayout.addView(statusText)

        batteryStatusText = TextView(this).apply {
            text = "Optimasi Baterai: Memeriksa..."
            textSize = 13f
            setTextColor(Color.LTGRAY)
            setPadding(0, 0, 0, dp(12))
        }
        mainLayout.addView(batteryStatusText)

        mainLayout.addView(createButton("1. Aktifkan Mesin Area RAM (Wajib)", "#8E24AA") {
            launchScreenCaptureConsent()
        })

        mainLayout.addView(createButton("2. Munculkan Alat Bidik Pusat Area (🎯)", "#00897B") {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                @Suppress("DEPRECATION")
                startActivityForResult(intent, REQ_OVERLAY_PERMISSION)
            } else {
                requestShowFloatingPicker()
            }
        })

        mainLayout.addView(createButton("3. 🛑 Matikan Mesin & Hapus Notifikasi", "#C62828") {
            stopEngineCleanly()
        })

        batteryBtn = createButton("4. 🔋 Bebaskan Optimasi Baterai (Anti-Kill HP)", "#455A64") {
            openBatteryOptimizationSettings()
        }
        mainLayout.addView(batteryBtn)

        scroll.addView(mainLayout)
        setContentView(scroll)
        updateAllStatus()
    }

    private fun launchScreenCaptureConsent() {
        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpManager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            @Suppress("DEPRECATION")
            mpManager.createScreenCaptureIntent()
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_MEDIA_PROJECTION)
    }

    private fun requestShowFloatingPicker() {
        val showIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_SHOW_PICKER
        }
        try {
            startService(showIntent)
        } catch (_: Throwable) {
            Toast.makeText(
                this,
                "Gagal membuka alat bidik. Aktifkan Mesin Area RAM terlebih dahulu.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun stopEngineCleanly() {
        val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_STOP_SERVICE
        }
        val active = ScreenCaptureService.isReady() || ScreenCaptureService.isPickerOverlayShowing()
        if (active) {
            try {
                startService(stopIntent)
            } catch (_: Throwable) {
                try { stopService(stopIntent) } catch (_: Throwable) {}
            }
        } else {
            try { stopService(stopIntent) } catch (_: Throwable) {}
        }
        updateEngineStatusText(false)
        Toast.makeText(this, "Mesin pembaca warna dimatikan (True-Idle)", Toast.LENGTH_SHORT).show()
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return try {
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (_: Throwable) {
            false
        }
    }

    private fun openBatteryOptimizationSettings() {
        val ignoring = isIgnoringBatteryOptimizations()
        if (ignoring) {
            Toast.makeText(
                this,
                "Optimasi baterai sudah dibebaskan ✅ Membuka detail aplikasi untuk cek Autostart OEM.",
                Toast.LENGTH_SHORT
            ).show()
            openAppDetailsSettings()
            return
        }

        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        try {
            startActivity(intent)
            Toast.makeText(
                this,
                "Cari 'FastAuto Color Plugin' lalu pilih Jangan Optimalkan / Tanpa Batasan",
                Toast.LENGTH_LONG
            ).show()
        } catch (_: Throwable) {
            openAppDetailsSettings()
        }
    }

    private fun openAppDetailsSettings() {
        try {
            val details = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            )
            startActivity(details)
        } catch (_: Throwable) {
            Toast.makeText(this, "Buka Pengaturan Baterai secara manual di perangkat Anda", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateAllStatus() {
        updateEngineStatusText(ScreenCaptureService.isReady())
        updateBatteryStatusUI()
    }

    private fun updateEngineStatusText(ready: Boolean) {
        statusText.text = if (ready) {
            "Mesin Area RAM: ✅ AKTIF (One-Shot V3.0, 100% True-Idle saat diam)"
        } else {
            "Mesin Area RAM: ❌ MATI"
        }
        statusText.setTextColor(
            if (ready) Color.parseColor("#00E676") else Color.parseColor("#FF8A80")
        )
    }

    private fun updateBatteryStatusUI() {
        val ignoring = isIgnoringBatteryOptimizations()
        if (ignoring) {
            batteryStatusText.text = "Optimasi Baterai: ✅ BEBAS BATASAN (Aman di background)"
            batteryStatusText.setTextColor(Color.parseColor("#80CBC4"))
            batteryBtn.text = "4. 🔋 Optimasi Baterai: ✅ Aman (Buka Detail OEM)"
        } else {
            batteryStatusText.text = "Optimasi Baterai: ⚠️ TERBATAS (Disarankan bebaskan agar tidak dimatikan HP)"
            batteryStatusText.setTextColor(Color.parseColor("#FFD54F"))
            batteryBtn.text = "4. 🔋 Bebaskan Optimasi Baterai (Anti-Kill HP)"
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION && resultCode == Activity.RESULT_OK && data != null) {
            val serviceIntent = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                putExtra(ScreenCaptureService.EXTRA_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
        } else if (requestCode == REQ_OVERLAY_PERMISSION) {
            if (Settings.canDrawOverlays(this)) {
                requestShowFloatingPicker()
            } else {
                Toast.makeText(this, "Izin overlay diperlukan untuk menampilkan alat bidik", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun createButton(title: String, colorHex: String, onClick: () -> Unit) = Button(this).apply {
        text = title
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = dp(8).toFloat()
        }
        setPadding(dp(12), dp(12), dp(12), dp(12))
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, dp(6), 0, dp(6))
        layoutParams = lp
        setOnClickListener { onClick() }
    }
}
