package com.ashiqueandro.packetloss

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PacketMonitor"
    }

    private lateinit var statusText: TextView
    private lateinit var selectedAppText: TextView
    private lateinit var modeGroup: RadioGroup
    private lateinit var radioRoot: RadioButton
    private lateinit var radioNonRoot: RadioButton
    private lateinit var gameBoxesContainer: LinearLayout

    private val prefs by lazy {
        getSharedPreferences("packet_monitor_prefs", Context.MODE_PRIVATE)
    }

    private val ipUpdateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshIpBoxes()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "MainActivity onCreate")

        val scroll = ScrollView(this).apply {
            clipToPadding = false
        }

        val density = resources.displayMetrics.density
        val baseHorizontal = (16 * density).toInt()
        val baseVertical = (16 * density).toInt()

        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(
                bars.left + baseHorizontal,
                bars.top + baseVertical,
                bars.right + baseHorizontal,
                bars.bottom + baseVertical
            )
            insets
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(8, 8, 8, 16)
        }

        statusText = TextView(this).apply {
            text = "Status: Ready"
            textSize = 15f
            setPadding(0, 0, 0, 24)
        }

        val modeLabel = TextView(this).apply {
            text = "Select Monitor Mode:"
            textSize = 14f
            setPadding(0, 0, 0, 8)
        }

        radioRoot = RadioButton(this).apply {
            id = View.generateViewId()
            text = "1. Root User (iptables + Kernel Drops)"
            textSize = 14f
        }

        radioNonRoot = RadioButton(this).apply {
            id = View.generateViewId()
            text = "2. Non-Root User (Local Loopback VPN)"
            textSize = 14f
        }

        modeGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            addView(radioRoot)
            addView(radioNonRoot)
            setPadding(0, 0, 0, 24)
        }

        val savedRootMode = prefs.getBoolean("use_root_mode", true)
        if (savedRootMode) radioRoot.isChecked = true else radioNonRoot.isChecked = true

        modeGroup.setOnCheckedChangeListener { _, checkedId ->
            val isRoot = checkedId == radioRoot.id
            Log.i(TAG, "Mode selected: useRoot=$isRoot")
            prefs.edit().putBoolean("use_root_mode", isRoot).apply()
        }

        selectedAppText = TextView(this).apply {
            textSize = 14f
            setPadding(0, 0, 0, 28)
        }

        val selectAppBtn = Button(this).apply {
            text = "SELECT APP TO MONITOR"
            setOnClickListener {
                Log.i(TAG, "Clicked SELECT APP")
                showAppSelectionDialog()
            }
        }

        val startBtn = Button(this).apply {
            text = "START OVERLAY"
            setOnClickListener {
                Log.i(TAG, "Clicked START OVERLAY")
                startMonitorFlow()
            }
        }

        val stopBtn = Button(this).apply {
            text = "STOP OVERLAY"
            setOnClickListener {
                Log.i(TAG, "Clicked STOP OVERLAY")
                val stopIntent = Intent(this@MainActivity, OverlayStatsService::class.java).apply {
                    action = OverlayStatsService.ACTION_STOP
                }
                startService(stopIntent)
                stopService(Intent(this@MainActivity, OverlayStatsService::class.java))
                statusText.text = "Status: Overlay & VPN stopped"
            }
        }

        val ipHistorySection = createIpHistorySection()

        val donateCard = createDeveloperDonateCard(
            developerName = "Ashique Ali (AshiqueAndro)",
            upiId = "ashiquealiiqoneo-1@oksbi"
        )
        val precautionCard = createPrecautionNoteCard()

        layout.addView(statusText)
        layout.addView(modeLabel)
        layout.addView(modeGroup)
        layout.addView(selectedAppText)
        layout.addView(selectAppBtn)
        layout.addView(startBtn)
        layout.addView(stopBtn)
        layout.addView(ipHistorySection)
        layout.addView(donateCard)
        layout.addView(precautionCard)
        scroll.addView(layout)
        setContentView(scroll)

        updateSelectedLabel()
        refreshIpBoxes()
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(IpHistoryStore.ACTION_UPDATED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(ipUpdateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(ipUpdateReceiver, filter)
        }
        refreshIpBoxes()
    }

    override fun onPause() {
        unregisterReceiver(ipUpdateReceiver)
        super.onPause()
    }

    private fun createIpHistorySection(): View {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(20)
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val title = TextView(this).apply {
            text = "Recorded Match IPs (By Game)"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E0E6ED"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val clearBtn = Button(this).apply {
            text = "CLEAR"
            textSize = 11f
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Clear IP History")
                    .setMessage("Are you sure you want to clear?")
                    .setNegativeButton("CANCEL", null)
                    .setPositiveButton("YES, CLEAR") { _, _ ->
                        IpHistoryStore.clear(this@MainActivity)
                        Toast.makeText(this@MainActivity, "IP history cleared", Toast.LENGTH_SHORT).show()
                    }
                    .show()
            }
        }

        headerRow.addView(title)
        headerRow.addView(clearBtn)

        gameBoxesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
        }

        wrapper.addView(headerRow)
        wrapper.addView(gameBoxesContainer)
        return wrapper
    }

    private fun refreshIpBoxes() {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        gameBoxesContainer.removeAllViews()
        val sections = IpHistoryStore.getSectionsByGame(this)

        if (sections.isEmpty()) {
            val emptyBox = TextView(this).apply {
                text = "No games recorded yet."
                textSize = 11.5f
                setTextColor(Color.parseColor("#90A4AE"))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#0E141B"))
                    cornerRadius = 8f * density
                    setStroke(dp(1), Color.parseColor("#594FC3F7"))
                }
                setPadding(dp(10), dp(10), dp(10), dp(10))
            }
            gameBoxesContainer.addView(emptyBox)
            return
        }

        for (section in sections) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#0E141B"))
                    cornerRadius = 8f * density
                    setStroke(dp(1), Color.parseColor("#594FC3F7"))
                }
                setPadding(dp(10), dp(8), dp(10), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(10)
                }
            }

            val boxHeaderRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val gameHeader = TextView(this).apply {
                text = section.gameName
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#4FC3F7"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val copyGameIpsBtn = Button(this).apply {
                text = "COPY IPs"
                textSize = 10.5f
                setOnClickListener {
                    val ipsOnly = IpHistoryStore.formatGameIpsOnly(this@MainActivity, section.gameName)
                    if (ipsOnly.isBlank()) {
                        Toast.makeText(this@MainActivity, "No IPs to copy for ${section.gameName}", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("${section.gameName} IPs", ipsOnly))
                    Toast.makeText(this@MainActivity, "Copied ${section.gameName} IPs", Toast.LENGTH_SHORT).show()
                }
            }

            boxHeaderRow.addView(gameHeader)
            boxHeaderRow.addView(copyGameIpsBtn)

            val columnsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(6)
                }
            }

            fun makeCol(header: String, color: Int, items: List<IpHistoryStore.IpRecord>): LinearLayout {
                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val h = TextView(this).apply {
                    text = header
                    textSize = 10.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(color)
                }
                val body = TextView(this).apply {
                    text = formatColumnEntries(items)
                    textSize = 9.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(Color.parseColor("#CFD8DC"))
                    setPadding(0, dp(4), dp(4), 0)
                    setTextIsSelectable(true)
                }
                col.addView(h)
                col.addView(body)
                return col
            }

            columnsRow.addView(makeCol("GOOD", Color.parseColor("#69F0AE"), section.columns.good))
            columnsRow.addView(makeCol("FAIR", Color.YELLOW, section.columns.fair))
            columnsRow.addView(makeCol("BAD (>3x)", Color.parseColor("#FF6B6B"), section.columns.bad))

            box.addView(boxHeaderRow)
            box.addView(columnsRow)
            gameBoxesContainer.addView(box)
        }
    }

    private fun formatColumnEntries(items: List<IpHistoryStore.IpRecord>): CharSequence {
        if (items.isEmpty()) return "-"
        val sb = StringBuilder()
        val spans = mutableListOf<Triple<Int, Int, Int>>()

        items.forEachIndexed { idx, rec ->
            if (idx > 0) sb.append("\n\n")
            val circleColor = when (rec.lastStatus) {
                IpHistoryStore.Status.GOOD -> Color.parseColor("#69F0AE")
                IpHistoryStore.Status.FAIR -> Color.YELLOW
                IpHistoryStore.Status.BAD -> Color.parseColor("#FF6B6B")
            }
            val start = sb.length
            sb.append("● ")
            spans.add(Triple(start, sb.length, circleColor))
            sb.append("${rec.ip}\n(${rec.goodCount}G/${rec.fairCount}F/${rec.badCount}B) ${rec.shortTime()}")
        }

        val spannable = SpannableString(sb.toString())
        for ((start, end, color) in spans) {
            spannable.setSpan(
                ForegroundColorSpan(color),
                start,
                end,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return spannable
    }

    private fun createDeveloperDonateCard(
        developerName: String = "Ashique",
        upiId: String = "yourname@upi"
    ): View {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val cardBg = GradientDrawable().apply {
            setColor(Color.parseColor("#0E141B"))
            cornerRadius = 8f * density
            setStroke(dp(1), Color.parseColor("#5990A4AE"))
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(24)
            }
        }

        val leftCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val devText = TextView(this).apply {
            text = "Developed by $developerName"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E0E6ED"))
        }

        val upiText = TextView(this).apply {
            text = "Donate UPI: $upiId"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#4FC3F7"))
            setPadding(0, dp(2), 0, 0)
        }

        val actionText = TextView(this).apply {
            text = "Tap to copy"
            textSize = 11f
            setTextColor(Color.parseColor("#90A4AE"))
            setPadding(dp(8), 0, 0, 0)
        }

        leftCol.addView(devText)
        leftCol.addView(upiText)
        row.addView(leftCol)
        row.addView(actionText)

        row.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("UPI ID", upiId))
            actionText.text = "Copied"
            actionText.setTextColor(Color.parseColor("#FFB300"))
            Toast.makeText(this, "UPI ID copied", Toast.LENGTH_SHORT).show()

            Handler(Looper.getMainLooper()).postDelayed({
                actionText.text = "Tap to copy"
                actionText.setTextColor(Color.parseColor("#90A4AE"))
            }, 1800L)
        }

        return row
    }

    private fun createPrecautionNoteCard(): View {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val cardBg = GradientDrawable().apply {
            setColor(Color.parseColor("#0E141B"))
            cornerRadius = 8f * density
            setStroke(dp(1), Color.parseColor("#59FFB300"))
        }

        return TextView(this).apply {
            text = "Precaution: Diagnostic HUD only. VPN/root traffic monitoring is not " +
                    "guaranteed ban-safe under game anti-cheat so test on a secondary account " +
                    "and avoid ranked/main accounts."
            textSize = 11f
            setTextColor(Color.parseColor("#CFD8DC"))
            background = cardBg
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
            }
        }
    }

    private fun getSelectedPackage(): String {
        val saved = prefs.getStringSet("selected_packages", null)
        return saved?.firstOrNull() ?: "com.pubg.imobile"
    }

    private fun updateSelectedLabel() {
        val pkg = getSelectedPackage()
        val label = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) {
            pkg
        }
        selectedAppText.text = "Monitored App:\n$label ($pkg)"
    }

    private fun reloadOverlayIfRunning() {
        val intent = Intent(this, OverlayStatsService::class.java).apply {
            action = OverlayStatsService.ACTION_RELOAD_APPS
            putExtra(OverlayStatsService.EXTRA_USE_ROOT, radioRoot.isChecked)
        }
        startService(intent)
    }

    private fun showAppSelectionDialog() {
        val pm = packageManager
        val installed = pm.getInstalledApplications(0)
            .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 || it.packageName == "com.pubg.imobile" }
            .map { app ->
                val label = pm.getApplicationLabel(app).toString()
                Pair("$label\n(${app.packageName})", app.packageName)
            }
            .sortedBy { it.first.lowercase() }

        val displayItems = installed.map { it.first }.toTypedArray()
        val packageNames = installed.map { it.second }
        val currentPkg = getSelectedPackage()
        var checkedIndex = packageNames.indexOf(currentPkg).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("Select app to monitor")
            .setSingleChoiceItems(displayItems, checkedIndex) { _, which ->
                checkedIndex = which
            }
            .setNegativeButton("CANCEL", null)
            .setPositiveButton("SAVE") { _, _ ->
                if (packageNames.isNotEmpty()) {
                    val chosenPkg = packageNames[checkedIndex]
                    prefs.edit().putStringSet("selected_packages", setOf(chosenPkg)).apply()
                    updateSelectedLabel()
                    reloadOverlayIfRunning()
                }
            }
            .show()
    }

    private fun startMonitorFlow() {
        val selectedPkg = getSelectedPackage()
        if (selectedPkg.isBlank()) {
            Toast.makeText(this, "Select an app first", Toast.LENGTH_SHORT).show()
            return
        }

        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "Overlay permission missing")
            statusText.text = "Status: Enable 'Display over other apps' first"
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }

        val useRoot = radioRoot.isChecked
        if (useRoot) {
            Thread {
                val hasRoot = requestRootAccess()
                Log.i(TAG, "Root check result: $hasRoot")
                runOnUiThread {
                    if (!hasRoot) {
                        statusText.text = "Status: Root denied! Switch to Non-Root User or grant root."
                        Toast.makeText(this, "Root access denied", Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                    startOverlayService(useRoot = true)
                }
            }.start()
        } else {
            val vpnIntent = VpnService.prepare(this)
            Log.i(TAG, "VpnService.prepare intent=$vpnIntent")
            if (vpnIntent != null) {
                @Suppress("DEPRECATION")
                startActivityForResult(vpnIntent, 9001)
            } else {
                startOverlayService(useRoot = false)
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 9001) {
            Log.i(TAG, "VPN permission result=$resultCode")
            if (resultCode == Activity.RESULT_OK) {
                startOverlayService(useRoot = false)
            } else {
                statusText.text = "Status: Local VPN permission denied!"
                Toast.makeText(this, "VPN permission is required in Non-Root mode", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun startOverlayService(useRoot: Boolean) {
        Log.i(TAG, "Starting OverlayStatsService useRoot=$useRoot")
        statusText.text = if (useRoot) {
            "Status: Active (Root Mode)"
        } else {
            "Status: Active (Non-Root Local VPN Mode)"
        }
        val intent = Intent(this, OverlayStatsService::class.java).apply {
            putExtra(OverlayStatsService.EXTRA_USE_ROOT, useRoot)
        }
        startForegroundService(intent)
    }

    private fun requestRootAccess(): Boolean {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            val output = process.inputStream.bufferedReader().readText()
            process.waitFor()
            output.contains("uid=0")
        } catch (_: Exception) {
            false
        }
    }
}
