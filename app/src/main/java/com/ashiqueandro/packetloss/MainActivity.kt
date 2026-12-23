package com.ashiqueandro.packetloss

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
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

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PacketMonitor"
    }

    private lateinit var statusText: TextView
    private lateinit var selectedAppText: TextView
    private lateinit var modeGroup: RadioGroup
    private lateinit var radioRoot: RadioButton
    private lateinit var radioNonRoot: RadioButton

    private val prefs by lazy {
        getSharedPreferences("packet_monitor_prefs", Context.MODE_PRIVATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "MainActivity onCreate")

        val scroll = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 72, 56, 56)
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
            text = "SELECT APPS TO MONITOR"
            setOnClickListener {
                Log.i(TAG, "Clicked SELECT APPS")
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
        layout.addView(donateCard)
        layout.addView(precautionCard)
        scroll.addView(layout)
        setContentView(scroll)

        updateSelectedLabel()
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
                    "guaranteed ban-safe under game anti-cheat so to test on a secondary account " +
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

    private fun getSelectedPackages(): MutableSet<String> {
        val saved = prefs.getStringSet("selected_packages", null)
        return if (saved != null) saved.toMutableSet() else mutableSetOf("com.pubg.imobile")
    }

    private fun updateSelectedLabel() {
        val pkgs = getSelectedPackages()
        selectedAppText.text = if (pkgs.isEmpty()) {
            "Monitored Apps: None selected"
        } else {
            "Monitored Apps (${pkgs.size}):\n${pkgs.joinToString("\n")}"
        }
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
        val currentSelected = getSelectedPackages()
        val checkedItems = BooleanArray(packageNames.size) { i ->
            currentSelected.contains(packageNames[i])
        }

        AlertDialog.Builder(this)
            .setTitle("Select apps to monitor")
            .setMultiChoiceItems(displayItems, checkedItems) { _, which, isChecked ->
                checkedItems[which] = isChecked
            }
            .setNeutralButton("CLEAR ALL") { _, _ ->
                prefs.edit().putStringSet("selected_packages", emptySet()).apply()
                updateSelectedLabel()
            }
            .setNegativeButton("CANCEL", null)
            .setPositiveButton("SAVE") { _, _ ->
                val newSet = mutableSetOf<String>()
                for (i in packageNames.indices) {
                    if (checkedItems[i]) newSet.add(packageNames[i])
                }
                prefs.edit().putStringSet("selected_packages", newSet).apply()
                updateSelectedLabel()
            }
            .show()
    }

    private fun startMonitorFlow() {
        val selected = getSelectedPackages()
        if (selected.isEmpty()) {
            Toast.makeText(this, "Select at least one app first", Toast.LENGTH_SHORT).show()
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
