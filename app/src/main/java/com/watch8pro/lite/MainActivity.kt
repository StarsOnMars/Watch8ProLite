package com.watch8pro.lite

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* Permissions handled; user can now tap Connect */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestNeededPermissions()

        val outerScroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F1115"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 48, 36, 64)
        }

        // --- Header ---
        val title = TextView(this).apply {
            text = "Watch8 Pro Lite"
            textSize = 22f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 8)
        }
        val statusText = TextView(this).apply {
            text = "Status: Disconnected"
            textSize = 14f
            setTextColor(Color.parseColor("#9AA4B2"))
            setPadding(0, 0, 0, 20)
        }
        root.addView(title)
        root.addView(statusText)

        // --- Core Watch Controls ---
        root.addView(makeButton("Connect") {
            sendServiceAction(WatchBleService.ACTION_CONNECT)
        })

        root.addView(makeButton("Disconnect") {
            sendServiceAction(WatchBleService.ACTION_DISCONNECT)
        })

        root.addView(makeButton("Find My Watch") {
            sendServiceAction(WatchBleService.ACTION_FIND_WATCH)
        })

        root.addView(makeButton("Sync Weather Now") {
            sendServiceAction(WatchBleService.ACTION_PUSH_WEATHER)
        })

        root.addView(makeButton("Notification Access Settings") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })

        // --- Dial Mall Section ---
        val dialHeader = TextView(this).apply {
            text = "Dial Mall"
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(0, 32, 0, 4)
        }
        val dialStatus = TextView(this).apply {
            text = "Dial Mall: Idle"
            textSize = 13f
            setTextColor(Color.parseColor("#9AA4B2"))
            setPadding(0, 0, 0, 12)
        }
        val dialContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        root.addView(dialHeader)
        root.addView(dialStatus)
        root.addView(makeButton("Load Dial Mall") {
            lifecycleScope.launch {
                dialStatus.text = "Loading Dial Mall..."
                val rid = WatchBleService.deviceRid.value
                DialMallClient.fetchDials(rid).onSuccess { dials ->
                    dialStatus.text = "Loaded ${dials.size} dials (rid=$rid) — scroll down"
                    dialContainer.removeAllViews()

                    dials.forEachIndexed { index, dial ->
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
                        loadPreviewInto(dial.previewUrl, thumb) { err ->
                            if (index == 0) dialStatus.text = "Thumb error: $err"
                        }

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
                                    .mapCatching { url ->
                                        DialMallClient.downloadBin(url).getOrThrow()
                                    }
                                    .onSuccess { bin ->
                                        dialStatus.text = "Uploading ${dial.title} (${bin.size / 1024} KB)..."
                                        WatchBleService.uploadWatchFace(bin)
                                    }
                                    .onFailure { e ->
                                        dialStatus.text = "Download error: ${e.message}"
                                    }
                            }
                        }

                        rightCol.addView(titleView)
                        rightCol.addView(installBtn)
                        row.addView(thumb)
                        row.addView(rightCol)
                        dialContainer.addView(row)
                    }
                }.onFailure { e ->
                    dialStatus.text = "Dial Mall error: ${e.message}"
                }
            }
        })
        root.addView(dialContainer)

        // Attach root to ScrollView ONCE and setContentView ONCE
        outerScroll.addView(root)
        setContentView(outerScroll)

        // Observe live BLE connection state
        lifecycleScope.launch {
            WatchBleService.connectionState.collect { state ->
                statusText.text = "Status: $state"
            }
        }

        // Observe watch-face uploader progress
        lifecycleScope.launch {
            WatchFaceUploader.statusText.collect { status ->
                dialStatus.text = "Dial Mall: $status"
            }
        }
    }

    private fun sendServiceAction(action: String) {
        val intent = Intent(this, WatchBleService::class.java).apply {
            this.action = action
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun makeButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#2563EB"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 8, 0, 8) }
            setOnClickListener { onClick() }
        }
    }

    private fun loadPreviewInto(url: String, imageView: ImageView, onError: ((String) -> Unit)? = null) {
        if (url.isBlank()) {
            onError?.invoke("Empty preview URL")
            return
        }
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 10000
                        readTimeout = 10000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "Mozilla/5.0")
                    }
                    conn.inputStream.use { BitmapFactory.decodeStream(it) }
                        ?: error("BitmapFactory returned null (HTTP ${conn.responseCode})")
                }
            }
            result.onSuccess { bmp ->
                imageView.setImageBitmap(bmp)
            }.onFailure { e ->
                onError?.invoke("${e.message} [$url]")
            }
        }
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_CONNECT
            perms += Manifest.permission.BLUETOOTH_SCAN
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }
}
