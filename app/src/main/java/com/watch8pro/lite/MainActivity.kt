package com.watch8pro.lite

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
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
import javax.net.ssl.HttpsURLConnection

class MainActivity : ComponentActivity() {

    private var currentDialPage = 1
    private var lastDialPage = 1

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
            text = "Status: Disconnected | Battery: --%"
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
        root.addView(makeButton("Sync Time & Settings") {
            sendServiceAction(WatchBleService.ACTION_SYNC_ALL)
        })
        root.addView(makeButton("Find My Watch") {
            sendServiceAction(WatchBleService.ACTION_FIND_WATCH)
        })
        root.addView(makeButton("Sync Weather Now") {
            sendServiceAction(WatchBleService.ACTION_PUSH_WEATHER)
        })

        // --- Live Health Telemetry ---
        val healthHeader = TextView(this).apply {
            text = "Health Telemetry"
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(0, 28, 0, 8)
        }
        val healthText = TextView(this).apply {
            text = "Steps: --  |  HR: -- bpm  |  SpO2: --%\nLast event: --"
            textSize = 14f
            setTextColor(Color.parseColor("#E2E8F0"))
            setBackgroundColor(Color.parseColor("#1A1F29"))
            setPadding(24, 20, 24, 20)
        }
        val measureRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 8, 0, 8) }
        }
        measureRow.addView(makeRowButton("Measure HR") {
            sendServiceAction(WatchBleService.ACTION_MEASURE_HR)
        })
        measureRow.addView(makeRowButton("Measure SpO2") {
            sendServiceAction(WatchBleService.ACTION_MEASURE_SPO2)
        })
        measureRow.addView(makeRowButton("Measure BP") {
            sendServiceAction(WatchBleService.ACTION_MEASURE_BP)
        })

        root.addView(healthHeader)
        root.addView(healthText)
        root.addView(measureRow)

        // --- Notifications ---
        val notifHeader = TextView(this).apply {
            text = "Notifications"
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(0, 24, 0, 8)
        }
        root.addView(notifHeader)
        root.addView(makeButton("Notification Access Settings") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        root.addView(makeButton("Select Notification Apps") {
            showAppPickerDialog()
        })

        // --- Dial Mall Section ---
        val dialHeader = TextView(this).apply {
            text = "Dial Mall"
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(0, 28, 0, 4)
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

        lateinit var loadDialPage: (Int) -> Unit

        fun makePagerRow(): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 8, 0, 8) }
                addView(makeRowButton("← Prev Page") {
                    if (currentDialPage > 1) loadDialPage(currentDialPage - 1)
                })
                addView(makeRowButton("Next Page →") {
                    if (currentDialPage < lastDialPage) loadDialPage(currentDialPage + 1)
                })
            }
        }

        val topPager = makePagerRow()
        val bottomPager = makePagerRow()

        loadDialPage = { page ->
            lifecycleScope.launch {
                dialStatus.text = "Loading Dial Mall (page $page)..."
                val rid = WatchBleService.deviceRid.value
                DialMallClient.fetchDials(rid, page).onSuccess { result ->
                    currentDialPage = result.currentPage
                    lastDialPage = result.lastPage
                    dialStatus.text = "Page $currentDialPage / $lastDialPage (${result.total} dials, rid=$rid)"
                    dialContainer.removeAllViews()

                    result.dials.forEachIndexed { index, dial ->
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
                                        val head = bin.take(8).joinToString(" ") { "%02X".format(it) }
                                        WatchBleService.log("DIAL: ${bin.size} bytes | head=$head")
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
        }

        root.addView(dialHeader)
        root.addView(dialStatus)
        root.addView(makeButton("Load Dial Mall (Page 1)") {
            loadDialPage(1)
        })
        root.addView(topPager)
        root.addView(dialContainer)
        root.addView(bottomPager)

        // --- BLE Packet Log (TX/RX Bytes) ---
        val logHeader = TextView(this).apply {
            text = "BLE Packet Log (TX / RX)"
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(0, 28, 0, 8)
        }
        val packetLogView = TextView(this).apply {
            text = "Waiting for BLE traffic..."
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#38BDF8"))
            setBackgroundColor(Color.parseColor("#111622"))
            setPadding(20, 20, 20, 20)
        }
        root.addView(logHeader)
        root.addView(packetLogView)

        // Attach root to ScrollView ONCE and setContentView ONCE
        outerScroll.addView(root)
        setContentView(outerScroll)

        // --- Live State Observers ---
        var currentConn = "Disconnected"
        var currentBat: Int? = null
        fun refreshStatus() {
            val batStr = currentBat?.let { "$it%" } ?: "--%"
            statusText.text = "Status: $currentConn | Battery: $batStr"
        }

        lifecycleScope.launch {
            WatchBleService.connectionState.collect {
                currentConn = it
                refreshStatus()
            }
        }
        lifecycleScope.launch {
            WatchBleService.batteryLevel.collect {
                currentBat = it
                refreshStatus()
            }
        }
        lifecycleScope.launch {
            WatchFaceUploader.statusText.collect { status ->
                dialStatus.text = "Dial Mall: $status"
            }
        }
        lifecycleScope.launch {
            WatchBleService.packetLog.collect { lines ->
                packetLogView.text = if (lines.isEmpty()) {
                    "Waiting for BLE traffic..."
                } else {
                    lines.asReversed().joinToString("\n")
                }
            }
        }
        lifecycleScope.launch {
            HealthParser.state.collect { h ->
                val steps = h.steps?.toString() ?: "--"
                val hr = h.heartRateBpm?.toString() ?: "--"
                val spo2 = h.spo2?.toString() ?: "--"
                val last = h.lastRawHealthEvent ?: "--"
                healthText.text = "Steps: $steps  |  HR: $hr bpm  |  SpO2: $spo2%\nLast event: $last"
            }
        }
    }

    private fun showAppPickerDialog() {
        val prefs = getSharedPreferences("watch8_prefs", MODE_PRIVATE)
        val saved = prefs.getStringSet("allowed_packages", emptySet())?.toMutableSet() ?: mutableSetOf()

        val pm = packageManager
        val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
            .sortedBy { pm.getApplicationLabel(it).toString().lowercase() }

        val labels = apps.map { pm.getApplicationLabel(it).toString() }.toTypedArray()
        val packages = apps.map { it.packageName }
        val checked = BooleanArray(apps.size) { i -> saved.contains(packages[i]) }

        AlertDialog.Builder(this)
            .setTitle("Select Notification Apps")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                if (isChecked) saved.add(packages[which]) else saved.remove(packages[which])
            }
            .setPositiveButton("Save") { _, _ ->
                prefs.edit().putStringSet("allowed_packages", saved).apply()
            }
            .setNegativeButton("Cancel", null)
            .show()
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

    private fun makeRowButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#1D4ED8"))
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            ).apply { setMargins(4, 0, 4, 0) }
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
                        if (this is HttpsURLConnection) {
                            setHostnameVerifier { hostname, session ->
                                hostname.endsWith("768.plus", ignoreCase = true) ||
                                    HttpsURLConnection.getDefaultHostnameVerifier().verify(hostname, session)
                            }
                        }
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
