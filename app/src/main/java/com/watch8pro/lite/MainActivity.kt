package com.watch8pro.lite

import android.Manifest
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import android.graphics.BitmapFactory
import android.view.Gravity
import android.widget.ImageView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URL

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { sendServiceAction(WatchBleService.ACTION_CONNECT) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        val outerScroll = ScrollView(this).apply {
    setBackgroundColor(Color.parseColor("#0F1115"))
    isFillViewport = true
}
val root = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(36, 48, 36, 48)
}
outerScroll.addView(root)
setContentView(outerScroll)

        val statusText = TextView(this).apply {
            text = "Status: Disconnected"
            textSize = 18f
            setTextColor(Color.WHITE)
        }
        val batteryText = TextView(this).apply {
            text = "Battery: --%"
            textSize = 15f
            setTextColor(Color.parseColor("#9AA4B2"))
            setPadding(0, 6, 0, 6)
        }
        val healthText = TextView(this).apply {
            text = "Health: Waiting for watch data..."
            textSize = 14f
            setTextColor(Color.parseColor("#9AA4B2"))
            setPadding(0, 6, 0, 16)
        }

        fun makeButton(label: String, weight: Float = 0f, onClick: () -> Unit) = Button(this).apply {
            text = label
            if (weight > 0f) {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
            }
            setOnClickListener { onClick() }
        }

        val raiseSwitch = Switch(this).apply {
            text = "Raise-to-Wake (8 AM – 10 PM)"
            setTextColor(Color.WHITE)
            isChecked = true
            setOnCheckedChangeListener { _, checked ->
                startForegroundService(Intent(this@MainActivity, WatchBleService::class.java).apply {
                    action = WatchBleService.ACTION_RAISE_TO_WAKE
                    putExtra(WatchBleService.EXTRA_ENABLED, checked)
                })
            }
        }

        val dndSwitch = Switch(this).apply {
            text = "Do Not Disturb (10 PM – 8 AM)"
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, checked ->
                startForegroundService(Intent(this@MainActivity, WatchBleService::class.java).apply {
                    action = WatchBleService.ACTION_DND
                    putExtra(WatchBleService.EXTRA_ENABLED, checked)
                })
            }
        }

        // Compact row for live health measurements
        val healthRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(makeButton("Measure HR", 1f) { sendServiceAction(WatchBleService.ACTION_MEASURE_HR) })
            addView(makeButton("Measure SpO2", 1f) { sendServiceAction(WatchBleService.ACTION_MEASURE_SPO2) })
            addView(makeButton("Measure BP", 1f) { sendServiceAction(WatchBleService.ACTION_MEASURE_BP) })
        }

        val logText = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor(Color.parseColor("#7CE38B"))
            setPadding(0, 24, 0, 0)
        }
        val scroll = ScrollView(this).apply { addView(logText) }

        root.addView(statusText)
        root.addView(batteryText)
        root.addView(healthText)
        root.addView(raiseSwitch)
        root.addView(dndSwitch)
        root.addView(healthRow)
        root.addView(makeButton("Connect & Auto-Sync") { requestPermsAndConnect() })
        root.addView(makeButton("Sync Time & Settings Now") { sendServiceAction(WatchBleService.ACTION_SYNC_ALL) })
        root.addView(makeButton("Push Live Weather") { sendServiceAction(WatchBleService.ACTION_PUSH_WEATHER) })
        root.addView(makeButton("Find My Watch") { sendServiceAction(WatchBleService.ACTION_FIND_WATCH) })
        root.addView(makeButton("Grant Notification Access") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        root.addView(makeButton("Disconnect") { sendServiceAction(WatchBleService.ACTION_DISCONNECT) })
       val dialStatus = TextView(this).apply {
    text = "Dial Mall: Idle"
    textSize = 13f
    setTextColor(Color.parseColor("#9AA4B2"))
    setPadding(0, 16, 0, 8)
}
val dialContainer = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
}

root.addView(dialStatus)
root.addView(makeButton("Load Dial Mall") {
    lifecycleScope.launch {
        dialStatus.text = "Loading Dial Mall..."
        val rid = WatchBleService.deviceRid.value
        DialMallClient.fetchDials(rid).onSuccess { dials ->
            dialStatus.text = "Loaded ${dials.size} dials (scroll down to browse)"
            dialContainer.removeAllViews()

            dials.forEach { dial ->
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundColor(Color.parseColor("#1A1F29"))
                    setPadding(20, 20, 20, 20)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, 8, 0, 8) }
                }

                val thumb = ImageView(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(200, 200).apply {
                        setMargins(0, 0, 24, 0)
                    }
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(Color.parseColor("#0F1115"))
                }
                loadPreviewInto(dial.previewUrl, thumb)

                val rightCol = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f
                    )
                }

                val titleView = TextView(this@MainActivity).apply {
                    text = dial.title
                    textSize = 15f
                    setTextColor(Color.WHITE)
                    setPadding(0, 0, 0, 12)
                }

                val installBtn = makeButton("Install") {
                    lifecycleScope.launch {
                        dialStatus.text = "Downloading ${dial.title}..."
                        DialMallClient.resolveBinUrl(dial, rid)
                            .mapCatching { url -> DialMallClient.downloadBin(url).getOrThrow() }
                            .onSuccess { bin -> WatchBleService.uploadWatchFace(bin) }
                            .onFailure { e -> dialStatus.text = "Download error: ${e.message}" }
                    }
                }

                rightCol.addView(titleView)
                rightCol.addView(installBtn)
                row.addView(thumb)
                row.addView(rightCol)
                dialContainer.addView(row)
            }
        }.onFailure { e -> dialStatus.text = "Dial Mall error: ${e.message}" }
    }
})
root.addView(dialContainer)

lifecycleScope.launch {
    WatchFaceUploader.statusText.collect { dialStatus.text = "Dial Mall: $it" }
}
root.addView(dialContainer)

lifecycleScope.launch {
    WatchFaceUploader.statusText.collect { dialStatus.text = "Dial Mall: $it" }
}
        root.addView(scroll)
        setContentView(root)

        lifecycleScope.launch {
            WatchBleService.connectionState.collect { statusText.text = "Status: $it" }
        }
        lifecycleScope.launch {
            WatchBleService.batteryLevel.collect { batteryText.text = "Battery: ${it?.let { "$it%" } ?: "--%"}" }
        }
        lifecycleScope.launch {
            HealthParser.state.collect { h ->
                healthText.text = buildString {
                    append("SpO2: ${h.spo2?.let { "$it%" } ?: "--"}")
                    h.lastWorkoutSummary?.let { append("\nWorkout: $it") }
                    h.lastRawHealthEvent?.let { append("\nLast: $it") }
                }
            }
        }
        lifecycleScope.launch {
            WatchBleService.packetLog.collect { logText.text = it.joinToString("\n") }
        }
    }

    private fun requestPermsAndConnect() {
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun sendServiceAction(action: String) {
        val intent = Intent(this, WatchBleService::class.java).apply { this.action = action }
        startForegroundService(intent)
    }

    private fun loadPreviewInto(url: String, imageView: ImageView) {
    if (!url.startsWith("http")) return
    lifecycleScope.launch {
        val bmp = withContext(Dispatchers.IO) {
            runCatching {
                URL(url).openStream().use { BitmapFactory.decodeStream(it) }
            }.getOrNull()
        }
        if (bmp != null) {
            imageView.setImageBitmap(bmp)
        }
    }
}
}
