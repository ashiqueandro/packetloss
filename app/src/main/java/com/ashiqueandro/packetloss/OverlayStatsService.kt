package com.ashiqueandro.packetloss

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.net.VpnService
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

class OverlayStatsService : VpnService() {

    companion object {
        private const val TAG = "PacketMonitor"
        const val ACTION_STOP = "com.ashiqueandro.packetloss.STOP_MONITOR"
        const val ACTION_RELOAD_APPS = "com.ashiqueandro.packetloss.RELOAD_APPS"
        const val EXTRA_USE_ROOT = "extra_use_root"
        private const val BLOCK_TTL_MS = 60_000L
        private const val MIN_SERVER_PACKETS = 25L
        private const val MIN_SERVER_BYTES = 8_192L
        private const val CANDIDATE_WINDOW_MS = 8_000L
    }

    private data class CandidateTraffic(
        var packets: Long = 0L,
        var bytes: Long = 0L,
        var lastSeenAt: Long = 0L
    )

    private lateinit var windowManager: WindowManager
    private lateinit var hudView: TextView

    @Volatile
    private var isRunning = false
    @Volatile
    private var reloadRequested = false
    private var useRootMode = true
    private val mainHandler = Handler(Looper.getMainLooper())

    // Shared HUD & Ping/Jitter state
    private var lastGradedIp = ""
    private val blockedIps = HashMap<String, Long>()
    private var lowTrafficStreak = 0
    private var serverVerdict = "LOBBY"
    private var serverVerdictColor = Color.LTGRAY
    private var prevPingVal: Double? = null
    private var liveJitter = 0.0

    // Root mode fields
    private var rootProcess: Process? = null
    private var rootOut: DataOutputStream? = null
    private var rootIn: BufferedReader? = null
    private var activeUids = listOf<String>()

    // Non-root VPN mode fields
    private var vpnInterface: ParcelFileDescriptor? = null
    private var tunInStream: FileInputStream? = null
    private var tunOutStream: FileOutputStream? = null
    private var vpnExecutor: ExecutorService? = null
    private val tunWriteQueue = LinkedBlockingQueue<ByteArray>()
    private val vpnTxPkts = AtomicLong(0)
    private val vpnTxBytes = AtomicLong(0)
    private val vpnRxPkts = AtomicLong(0)
    private val vpnRxBytes = AtomicLong(0)
    private val vpnDrops = AtomicLong(0)
    @Volatile
    private var vpnLockedServerIp = ""
    @Volatile
    private var lastActiveIpSeenAt = 0L
    private val ipTrafficStats = ConcurrentHashMap<String, CandidateTraffic>()
    private val verifiedServerIps = ConcurrentHashMap.newKeySet<String>()
    private val udpSessions = ConcurrentHashMap<String, UdpSession>()
    private val tcpSessions = ConcurrentHashMap<String, TcpSession>()

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        setupFloatingHud()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEverything()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_APPS -> {
                handleReloadApps(intent)
                return START_NOT_STICKY
            }
        }
        if (!isRunning) {
            val prefs = getSharedPreferences("packet_monitor_prefs", Context.MODE_PRIVATE)
            useRootMode = intent?.getBooleanExtra(EXTRA_USE_ROOT, prefs.getBoolean("use_root_mode", true)) ?: true
            if (useRootMode) {
                startRootPollingThread()
            } else {
                startLocalVpnAndMonitor()
            }
        }
        return START_NOT_STICKY
    }

    private fun handleReloadApps(intent: Intent) {
        val prefs = getSharedPreferences("packet_monitor_prefs", Context.MODE_PRIVATE)
        val requestedRoot = intent.getBooleanExtra(EXTRA_USE_ROOT, prefs.getBoolean("use_root_mode", useRootMode))
        val pkgs = prefs.getStringSet("selected_packages", emptySet()) ?: emptySet()

        if (lastGradedIp.isNotEmpty()) {
            IpHistoryStore.finalizeIp(this, lastGradedIp, getActiveGameName())
        }
        lastGradedIp = ""
        vpnLockedServerIp = ""
        lastActiveIpSeenAt = 0L
        ipTrafficStats.clear()
        verifiedServerIps.clear()
        prevPingVal = null
        liveJitter = 0.0
        lowTrafficStreak = 0

        if (pkgs.isEmpty()) {
            stopEverything()
            updateHud("No app selected", Color.YELLOW)
            return
        }

        if (!isRunning) {
            useRootMode = requestedRoot
            if (useRootMode) startRootPollingThread() else startLocalVpnAndMonitor()
            return
        }

        if (useRootMode && requestedRoot) {
            reloadRequested = true
            updateHud("Reloading monitored app...", Color.CYAN)
        } else {
            stopVpnResourcesOnly()
            useRootMode = requestedRoot
            if (useRootMode) startRootPollingThread() else startLocalVpnAndMonitor()
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        return super.onBind(intent)
    }

    override fun onRevoke() {
        stopEverything()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        super.onRevoke()
    }

    private fun isIpBlocked(ip: String): Boolean {
        val ts = blockedIps[ip] ?: return false
        if (System.currentTimeMillis() - ts > BLOCK_TTL_MS) {
            blockedIps.remove(ip)
            return false
        }
        return true
    }

    private fun startForegroundNotification() {
        val channelId = "bgmi_net_hud"
        val channel = NotificationChannel(
            channelId,
            "Packet Monitor HUD",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Packet Monitor Active")
            .setContentText("Monitoring UDP rates, ping & server health")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .build()

        startForeground(101, notification)
    }

    private fun setupFloatingHud() {
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted; skipping HUD")
            stopSelf()
            return
        }

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        hudView = TextView(this).apply {
            text = "Initializing..."
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#77000000"))
            textSize = 7.5f
            typeface = Typeface.MONOSPACE
            setLineSpacing(0f, 0.85f)
            setPadding(8, 4, 8, 4)
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = 78
        }

        try {
            windowManager.addView(hudView, params)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add HUD overlay", e)
            stopSelf()
        }
    }

    // =========================================================================
    // MODE 1: ROOT USER
    // =========================================================================
    private fun startRootPollingThread() {
        isRunning = true
        reloadRequested = false
        Thread {
            try {
                rootProcess = Runtime.getRuntime().exec(arrayOf("su", "-mm"))
                rootOut = DataOutputStream(rootProcess!!.outputStream)
                rootIn = BufferedReader(InputStreamReader(rootProcess!!.inputStream))

                fun applyRootRules(): Boolean {
                    val prefs = getSharedPreferences("packet_monitor_prefs", Context.MODE_PRIVATE)
                    val pkg = prefs.getStringSet("selected_packages", setOf("com.pubg.imobile"))?.firstOrNull()
                    cleanIptablesRules()
                    activeUids = listOfNotNull(pkg).mapNotNull { name ->
                        try {
                            packageManager.getApplicationInfo(name, 0).uid.toString()
                        } catch (_: Exception) {
                            null
                        }
                    }.distinct()

                    if (activeUids.isEmpty()) {
                        updateHud("No valid app selected", Color.YELLOW)
                        return false
                    }

                    for (uid in activeUids) {
                        execRootCmd("iptables -t mangle -A OUTPUT -p udp -m owner --uid-owner $uid -j CONNMARK --set-mark 0x10")
                    }
                    execRootCmd("iptables -t mangle -A OUTPUT -p udp -m connmark --mark 0x10")
                    execRootCmd("iptables -t mangle -A INPUT -p udp -m connmark --mark 0x10")
                    execRootCmd("iptables -t mangle -A OUTPUT -p udp -m connmark --mark 0x10 -m limit --limit 2/sec -j LOG --log-prefix \"BGMI_UDP: \"")
                    return true
                }

                if (!applyRootRules()) return@Thread

                var prevTxP = 0L
                var prevTxB = 0L
                var prevRxP = 0L
                var prevRxB = 0L
                var prevDrops = 0L
                var firstSample = true

                while (isRunning) {
                    if (reloadRequested) {
                        reloadRequested = false
                        if (!applyRootRules()) break
                        prevTxP = 0L; prevTxB = 0L; prevRxP = 0L; prevRxB = 0L; prevDrops = 0L
                        firstSample = true
                        Thread.sleep(500)
                        continue
                    }

                    val txRaw = execRootCmd("iptables -t mangle -L OUTPUT -v -n -x | grep '0x10' | grep -v 'LOG' | tail -n 1")
                    val rxRaw = execRootCmd("iptables -t mangle -L INPUT -v -n -x | grep '0x10' | tail -n 1")

                    val txParts = txRaw.trim().split(Regex("\\s+"))
                    val rxParts = rxRaw.trim().split(Regex("\\s+"))
                    val drops = readUdpDrops()

                    if (txParts.size >= 2 && rxParts.size >= 2) {
                        val txP = txParts[0].toLongOrNull() ?: 0L
                        val txB = txParts[1].toLongOrNull() ?: 0L
                        val rxP = rxParts[0].toLongOrNull() ?: 0L
                        val rxB = rxParts[1].toLongOrNull() ?: 0L

                        if (!firstSample) {
                            val dTxP = (txP - prevTxP).coerceAtLeast(0)
                            val dTxKb = (txB - prevTxB).coerceAtLeast(0) / 1024.0
                            val dRxP = (rxP - prevRxP).coerceAtLeast(0)
                            val dRxKb = (rxB - prevRxB).coerceAtLeast(0) / 1024.0
                            val dDrops = (drops - prevDrops).coerceAtLeast(0)

                            val serverIp = if (dTxP > 15 || dRxP > 15) {
                                findActiveServerIpReliable().ifEmpty { lastGradedIp }
                            } else {
                                lastGradedIp
                            }
                            processTickStats(serverIp, dTxP, dTxKb, dRxP, dRxKb, dDrops, isRoot = true)
                        }

                        prevTxP = txP; prevTxB = txB
                        prevRxP = rxP; prevRxB = rxB
                        prevDrops = drops
                        firstSample = false
                    }
                    Thread.sleep(1000)
                }
            } catch (e: Exception) {
                if (isRunning) updateHud("Root error: ${e.message}", Color.RED)
            }
        }.start()
    }

    // =========================================================================
    // MODE 2: NON-ROOT USER (IPv4-Only Local VpnService)
    // =========================================================================
    private fun startLocalVpnAndMonitor() {
        val prefs = getSharedPreferences("packet_monitor_prefs", Context.MODE_PRIVATE)
        val pkg = prefs.getStringSet("selected_packages", setOf("com.pubg.imobile"))?.firstOrNull()

        if (pkg.isNullOrBlank()) {
            updateHud("No valid app selected", Color.YELLOW)
            stopSelf()
            return
        }

        val builder = Builder()
            .setSession("LocalPacketMonitor")
            .addAddress("10.120.0.1", 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("8.8.8.8")
            .addDnsServer("1.1.1.1")
            .setMtu(1500)

        try {
            builder.addAllowedApplication(pkg)
        } catch (_: Exception) {}

        vpnInterface = builder.establish()
        if (vpnInterface == null) {
            updateHud("VPN interface failed", Color.RED)
            stopSelf()
            return
        }

        isRunning = true
        tunWriteQueue.clear()
        vpnExecutor = Executors.newCachedThreadPool()
        val tunFd = vpnInterface!!.fileDescriptor
        val tunIn = FileInputStream(tunFd).also { tunInStream = it }
        val tunOut = FileOutputStream(tunFd).also { tunOutStream = it }

        vpnExecutor?.execute {
            while (isRunning) {
                try {
                    val pkt = tunWriteQueue.take()
                    if (!isRunning) break
                    tunOut.write(pkt)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    if (!isRunning) break
                }
            }
        }

        vpnExecutor?.execute {
            val packetBuf = ByteArray(32767)
            while (isRunning) {
                try {
                    val len = tunIn.read(packetBuf)
                    if (len <= 0) {
                        if (!isRunning) break
                        continue
                    }

                    val version = (packetBuf[0].toInt() shr 4) and 0x0F
                    if (version != 4 || len < 20) continue

                    val ihl = (packetBuf[0].toInt() and 0x0F) * 4
                    val protocol = packetBuf[9].toInt() and 0xFF
                    val srcIp = "${packetBuf[12].toInt() and 0xFF}.${packetBuf[13].toInt() and 0xFF}.${packetBuf[14].toInt() and 0xFF}.${packetBuf[15].toInt() and 0xFF}"
                    val dstIp = "${packetBuf[16].toInt() and 0xFF}.${packetBuf[17].toInt() and 0xFF}.${packetBuf[18].toInt() and 0xFF}.${packetBuf[19].toInt() and 0xFF}"

                    when (protocol) {
                        17 -> {
                            if (len >= ihl + 8) {
                                val srcPort = ((packetBuf[ihl].toInt() and 0xFF) shl 8) or (packetBuf[ihl + 1].toInt() and 0xFF)
                                val dstPort = ((packetBuf[ihl + 2].toInt() and 0xFF) shl 8) or (packetBuf[ihl + 3].toInt() and 0xFF)
                                val payloadOffset = ihl + 8
                                val payloadLen = len - payloadOffset

                                if (dstPort != 53) {
                                    vpnTxPkts.incrementAndGet()
                                    vpnTxBytes.addAndGet(len.toLong())
                                    if (!isIgnoredIp(dstIp) && dstPort != 443 && !isIpBlocked(dstIp)) {
                                        val now = System.currentTimeMillis()
                                        val stat = ipTrafficStats.compute(dstIp) { _, existing ->
                                            val cur = if (existing == null || now - existing.lastSeenAt > CANDIDATE_WINDOW_MS) {
                                                CandidateTraffic()
                                            } else {
                                                existing
                                            }
                                            cur.packets += 1L
                                            cur.bytes += len.toLong()
                                            cur.lastSeenAt = now
                                            cur
                                        }!!

                                        val meetsServerThreshold =
                                            stat.packets >= MIN_SERVER_PACKETS || stat.bytes >= MIN_SERVER_BYTES

                                        if (meetsServerThreshold) {
                                            verifiedServerIps.add(dstIp)
                                        }

                                        val currentLockStats = ipTrafficStats[vpnLockedServerIp]
                                        val currentLockExpired = currentLockStats == null ||
                                                now - currentLockStats.lastSeenAt > CANDIDATE_WINDOW_MS

                                        if (meetsServerThreshold && (
                                                    vpnLockedServerIp.isEmpty() ||
                                                            isIpBlocked(vpnLockedServerIp) ||
                                                            currentLockExpired ||
                                                            (dstIp != vpnLockedServerIp && stat.bytes > (currentLockStats.bytes * 1.5).toLong())
                                                    )
                                        ) {
                                            vpnLockedServerIp = dstIp
                                            lastActiveIpSeenAt = now
                                        } else if (dstIp == vpnLockedServerIp) {
                                            lastActiveIpSeenAt = now
                                        }
                                    }
                                }

                                if (payloadLen > 0) {
                                    forwardUdpPacket(srcIp, srcPort, dstIp, dstPort, packetBuf, payloadOffset, payloadLen)
                                }
                            }
                        }
                        6 -> {
                            if (len >= ihl + 20) {
                                forwardTcpPacket(srcIp, dstIp, packetBuf, ihl, len)
                            }
                        }
                    }
                } catch (_: Exception) {
                    if (isRunning) vpnDrops.incrementAndGet() else break
                }
            }
        }

        vpnExecutor?.execute {
            var prevTxP = 0L
            var prevTxB = 0L
            var prevRxP = 0L
            var prevRxB = 0L
            var prevDrops = 0L
            var firstSample = true

            while (isRunning) {
                val curTxP = vpnTxPkts.get()
                val curTxB = vpnTxBytes.get()
                val curRxP = vpnRxPkts.get()
                val curRxB = vpnRxBytes.get()
                val curDrops = vpnDrops.get()

                if (!firstSample) {
                    val dTxP = (curTxP - prevTxP).coerceAtLeast(0)
                    val dTxKb = (curTxB - prevTxB).coerceAtLeast(0) / 1024.0
                    val dRxP = (curRxP - prevRxP).coerceAtLeast(0)
                    val dRxKb = (curRxB - prevRxB).coerceAtLeast(0) / 1024.0
                    val dDrops = (curDrops - prevDrops).coerceAtLeast(0)

                    val serverIp = if (dTxP > 15 || dRxP > 15 || vpnLockedServerIp.isNotEmpty()) vpnLockedServerIp else ""
                    processTickStats(serverIp, dTxP, dTxKb, dRxP, dRxKb, dDrops, isRoot = false)
                }

                prevTxP = curTxP; prevTxB = curTxB
                prevRxP = curRxP; prevRxB = curRxB
                prevDrops = curDrops
                firstSample = false
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    // =========================================================================
    // SHARED PING, INSTANT EWMA JITTER & HUD UPDATE LOGIC
    // =========================================================================
    private fun processTickStats(
        serverIp: String,
        dTxP: Long,
        dTxKb: Double,
        dRxP: Long,
        dRxKb: Double,
        dDrops: Long,
        isRoot: Boolean
    ) {
        if (!isRunning) return

        val activeGame = getActiveGameName()

        if (dTxP <= 10 && dRxP <= 10) {
            lowTrafficStreak++
            if (lowTrafficStreak >= 5) {
                if (lastGradedIp.isNotEmpty()) {
                    IpHistoryStore.finalizeIp(this, lastGradedIp, activeGame)
                }
                lastGradedIp = ""
                vpnLockedServerIp = ""
                lastActiveIpSeenAt = 0L
                ipTrafficStats.clear()
                verifiedServerIps.clear()
                blockedIps.clear()
                prevPingVal = null
                liveJitter = 0.0
                serverVerdict = "LOBBY"
                serverVerdictColor = Color.LTGRAY
            }
        } else {
            lowTrafficStreak = 0
            if (serverIp.isNotEmpty() && serverIp != lastGradedIp && !isIpBlocked(serverIp)) {
                if (lastGradedIp.isNotEmpty()) {
                    IpHistoryStore.finalizeIp(this, lastGradedIp, activeGame)
                }
                lastGradedIp = serverIp
                prevPingVal = null
                liveJitter = 0.0
                updateHud("Testing server $serverIp...", Color.CYAN)
                gradeMatchServer(serverIp, isRoot, activeGame, dTxP, dRxP, dTxKb, dRxKb)
            }
        }

        val targetIp = serverIp.ifEmpty { lastGradedIp }
        val pingMs = if (targetIp.isNotEmpty() && !isIpBlocked(targetIp)) {
            if (isRoot) {
                val pingOut = execRootCmd("ping -c 1 -W 1 -s 54 $targetIp 2>/dev/null | grep 'time='")
                Regex("time=([0-9.]+)").find(pingOut)?.groupValues?.get(1) ?: "--"
            } else {
                runSinglePingNonRoot(targetIp)
            }
        } else {
            "--"
        }

        val curPing = pingMs.toDoubleOrNull()
        if (curPing != null) {
            val prev = prevPingVal
            if (prev != null) {
                val instantDelta = abs(curPing - prev)
                liveJitter = (0.65 * instantDelta) + (0.35 * liveJitter)

                when {
                    curPing > 60.0 || liveJitter > 8.0 -> {
                        serverVerdict = String.format(Locale.US, "BAD SERVER/ISP (%.1fms jit)", liveJitter)
                        serverVerdictColor = Color.parseColor("#FF6B6B")
                    }
                    curPing > 50.0 || liveJitter > 3.0 -> {
                        serverVerdict = String.format(Locale.US, "FAIR SERVER/ISP (%.1fms jit)", liveJitter)
                        serverVerdictColor = Color.YELLOW
                    }
                    else -> {
                        serverVerdict = String.format(Locale.US, "GOOD SERVER/ISP (%.1fms jit)", liveJitter)
                        serverVerdictColor = Color.parseColor("#69F0AE")
                    }
                }
            }
            prevPingVal = curPing

            val recordedStatus = when {
                serverVerdict.startsWith("BAD") -> IpHistoryStore.Status.BAD
                serverVerdict.startsWith("FAIR") -> IpHistoryStore.Status.FAIR
                serverVerdict.startsWith("GOOD") -> IpHistoryStore.Status.GOOD
                else -> null
            }
            val isActualServerFlow = if (isRoot) {
                (dTxP + dRxP) >= MIN_SERVER_PACKETS || (dTxKb + dRxKb) >= (MIN_SERVER_BYTES / 1024.0)
            } else {
                verifiedServerIps.contains(targetIp)
            }
            if (recordedStatus != null && targetIp.isNotEmpty() && isActualServerFlow) {
                IpHistoryStore.recordSample(this, targetIp, recordedStatus, gameName = activeGame)
            }
        }

        val (circle, liveCircleColor) = when {
            curPing == null -> "⚪" to Color.LTGRAY
            curPing > 60.0 || liveJitter > 8.0 -> "🔴" to Color.parseColor("#FF6B6B")
            curPing > 50.0 || liveJitter > 3.0 -> "🟡" to Color.YELLOW
            else -> "🟢" to Color.parseColor("#69F0AE")
        }

        val text = String.format(
            Locale.US,
            "%s Ping: %s ms | Drops: %d\n%s\n↓ %.2f KB/s | %d Pkts/s\n↑ %.2f KB/s | %d Pkts/s",
            circle, pingMs, dDrops, serverVerdict, dRxKb, dRxP, dTxKb, dTxP
        )

        val color = when {
            dDrops > 0 -> Color.RED
            dTxP > 10 && dRxP < 12 -> Color.YELLOW
            curPing != null -> liveCircleColor
            else -> serverVerdictColor
        }
        updateHud(text, color)
    }

    private fun getActiveGameName(): String {
        val prefs = getSharedPreferences("packet_monitor_prefs", Context.MODE_PRIVATE)
        val pkg = prefs.getStringSet("selected_packages", setOf("com.pubg.imobile"))?.firstOrNull()
            ?: return "Unknown Game"
        return try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    private fun gradeMatchServer(
        ip: String,
        isRoot: Boolean,
        activeGame: String,
        dTxP: Long = 0L,
        dRxP: Long = 0L,
        dTxKb: Double = 0.0,
        dRxKb: Double = 0.0
    ) {
        val out = if (isRoot) {
            execRootCmd("ping -i 0.02 -c 20 -W 1 -s 54 $ip 2>/dev/null")
        } else {
            try {
                val proc = Runtime.getRuntime().exec(arrayOf("/system/bin/ping", "-i", "0.2", "-c", "8", "-W", "1", "-s", "54", ip))
                val res = proc.inputStream.bufferedReader().readText()
                proc.waitFor()
                res
            } catch (_: Exception) {
                ""
            }
        }

        val lossMatch = Regex("([0-9]+)% packet loss").find(out)
        val loss = lossMatch?.groupValues?.get(1)?.toIntOrNull() ?: 100

        val rttMatch = Regex("=\\s*([0-9.]+)/([0-9.]+)/([0-9.]+)/([0-9.]+)").find(out)
        val avg = rttMatch?.groupValues?.get(2)?.toDoubleOrNull()
        val jitter = rttMatch?.groupValues?.get(4)?.toDoubleOrNull()

        if (loss == 100 || avg == null || jitter == null) {
            blockedIps[ip] = System.currentTimeMillis()
            if (vpnLockedServerIp == ip) vpnLockedServerIp = ""
            serverVerdict = "ICMP BLOCKED ($ip)"
            serverVerdictColor = Color.LTGRAY
            return
        }

        blockedIps.remove(ip)
        liveJitter = jitter

        val status = when {
            loss > 0 || avg > 60.0 || jitter > 8.0 -> {
                serverVerdict = String.format(Locale.US, "BAD SERVER/ISP (%.1fms jit | %d%% loss)", jitter, loss)
                serverVerdictColor = Color.parseColor("#FF6B6B")
                IpHistoryStore.Status.BAD
            }
            avg > 50.0 || jitter > 3.0 -> {
                serverVerdict = String.format(Locale.US, "FAIR SERVER/ISP (%.1fms jit)", jitter)
                serverVerdictColor = Color.YELLOW
                IpHistoryStore.Status.FAIR
            }
            else -> {
                serverVerdict = String.format(Locale.US, "GOOD SERVER/ISP (%.1fms jit)", jitter)
                serverVerdictColor = Color.parseColor("#69F0AE")
                IpHistoryStore.Status.GOOD
            }
        }

        val isActualServerFlow = if (isRoot) {
            (dTxP + dRxP) >= MIN_SERVER_PACKETS || (dTxKb + dRxKb) >= (MIN_SERVER_BYTES / 1024.0)
        } else {
            verifiedServerIps.contains(ip)
        }
        if (isActualServerFlow) {
            IpHistoryStore.recordSample(this, ip, status, gameName = activeGame)
        }
    }

    private fun runSinglePingNonRoot(ip: String): String {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("/system/bin/ping", "-c", "1", "-W", "1", "-s", "54", ip))
            val out = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            Regex("time=([0-9.]+)").find(out)?.groupValues?.get(1) ?: "--"
        } catch (_: Exception) {
            "--"
        }
    }

    // =========================================================================
    // ROOT HELPERS
    // =========================================================================
    private fun findActiveServerIpReliable(): String {
        val dmesgOut = execRootCmd("dmesg | grep 'BGMI_UDP:' | tail -n 8")
        val dmesgMatches = Regex("DST=([0-9.]+)").findAll(dmesgOut).toList()
        for (m in dmesgMatches.asReversed()) {
            val ip = m.groupValues[1]
            if (!isIgnoredIp(ip) && !isIpBlocked(ip)) return ip
        }

        val ctOut = execRootCmd(
            "grep -E 'udp.*(mark=16|mark=0x10)' /proc/net/nf_conntrack 2>/dev/null || " +
                    "conntrack -L -p udp 2>/dev/null | grep -E 'mark=(16|0x10)'"
        )
        for (line in ctOut.lines()) {
            val match = Regex("src=([0-9.]+)\\s+dst=([0-9.]+)").find(line) ?: continue
            val dstIp = match.groupValues[2]
            val srcIp = match.groupValues[1]
            if (!isIgnoredIp(dstIp) && !isIpBlocked(dstIp)) return dstIp
            if (!isIgnoredIp(srcIp) && !isIpBlocked(srcIp)) return srcIp
        }
        return ""
    }

    private fun readUdpDrops(): Long {
        return try {
            val lines = File("/proc/net/snmp").readLines()
            for (i in 0 until lines.size - 1) {
                if (lines[i].startsWith("Udp:") && lines[i + 1].startsWith("Udp:")) {
                    val values = lines[i + 1].trim().split(Regex("\\s+"))
                    if (values.size >= 4) return values[3].toLongOrNull() ?: 0L
                }
            }
            0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun execRootCmd(cmd: String): String {
        val out = rootOut ?: return ""
        val reader = rootIn ?: return ""
        out.writeBytes("$cmd\necho __END__\n")
        out.flush()

        val sb = StringBuilder()
        while (true) {
            val line = reader.readLine() ?: break
            if (line == "__END__") break
            sb.append(line).append("\n")
        }
        return sb.toString()
    }

    private fun cleanIptablesRules() {
        for (uid in activeUids) {
            execRootCmd("iptables -t mangle -D OUTPUT -p udp -m owner --uid-owner $uid -j CONNMARK --set-mark 0x10 2>/dev/null")
        }
        execRootCmd("iptables -t mangle -D OUTPUT -p udp -m connmark --mark 0x10 -m limit --limit 2/sec -j LOG --log-prefix \"BGMI_UDP: \" 2>/dev/null")
        execRootCmd("iptables -t mangle -D OUTPUT -p udp -m connmark --mark 0x10 2>/dev/null")
        execRootCmd("iptables -t mangle -D INPUT -p udp -m connmark --mark 0x10 2>/dev/null")
    }

    // =========================================================================
    // NON-ROOT VPN PACKET FORWARDERS (UDP + TCP WITH MSS 1360 CLAMPING)
    // =========================================================================
    private data class UdpSession(val socket: DatagramSocket, val remoteAddr: InetAddress, val remotePort: Int)

    private fun forwardUdpPacket(
        srcIp: String, srcPort: Int, dstIp: String, dstPort: Int,
        buf: ByteArray, offset: Int, len: Int
    ) {
        val key = "$srcPort->$dstIp:$dstPort"
        val session = udpSessions.computeIfAbsent(key) {
            val sock = DatagramSocket()
            protect(sock)
            val addr = InetAddress.getByName(dstIp)
            val newSession = UdpSession(sock, addr, dstPort)

            vpnExecutor?.execute {
                val recvBuf = ByteArray(4096)
                val pkt = DatagramPacket(recvBuf, recvBuf.size)
                while (isRunning && !sock.isClosed) {
                    try {
                        sock.receive(pkt)
                        val replyLen = pkt.length
                        val ipPacket = buildIpv4UdpPacket(dstIp, dstPort, srcIp, srcPort, recvBuf, replyLen)
                        tunWriteQueue.offer(ipPacket)
                        if (dstPort != 53) {
                            vpnRxPkts.incrementAndGet()
                            vpnRxBytes.addAndGet(ipPacket.size.toLong())
                        }
                    } catch (_: Exception) {
                        if (isRunning && dstPort != 53) vpnDrops.incrementAndGet()
                        break
                    }
                }
            }
            newSession
        }

        try {
            val outPkt = DatagramPacket(buf, offset, len, session.remoteAddr, session.remotePort)
            session.socket.send(outPkt)
        } catch (_: Exception) {
            if (dstPort != 53) vpnDrops.incrementAndGet()
        }
    }

    private data class TcpSession(
        val socket: Socket,
        var clientSeq: Long,
        var serverSeq: Long,
        val lock: Any = Any()
    )

    private fun forwardTcpPacket(
        srcIp: String, dstIp: String, buf: ByteArray, ihl: Int, totalLen: Int
    ) {
        val srcPort = ((buf[ihl].toInt() and 0xFF) shl 8) or (buf[ihl + 1].toInt() and 0xFF)
        val dstPort = ((buf[ihl + 2].toInt() and 0xFF) shl 8) or (buf[ihl + 3].toInt() and 0xFF)
        val seq = ByteBuffer.wrap(buf, ihl + 4, 4).int.toLong() and 0xFFFFFFFFL
        val flags = buf[ihl + 13].toInt() and 0xFF
        val tcpHeaderLen = ((buf[ihl + 12].toInt() shr 4) and 0x0F) * 4
        val payloadOffset = ihl + tcpHeaderLen
        val payloadLen = totalLen - payloadOffset

        val syn = (flags and 0x02) != 0
        val ack = (flags and 0x10) != 0
        val fin = (flags and 0x01) != 0
        val rst = (flags and 0x04) != 0
        val key = "$srcPort->$dstIp:$dstPort"

        if (syn && !ack) {
            if (tcpSessions.containsKey(key)) return
            vpnExecutor?.execute {
                try {
                    val sock = Socket()
                    sock.tcpNoDelay = true
                    sock.keepAlive = true
                    protect(sock)
                    sock.connect(InetSocketAddress(dstIp, dstPort), 10000)
                    val initialServerSeq = 1000L
                    val session = TcpSession(sock, (seq + 1) and 0xFFFFFFFFL, (initialServerSeq + 1) and 0xFFFFFFFFL)
                    tcpSessions[key] = session

                    val synAck = buildIpv4TcpPacket(
                        dstIp, dstPort, srcIp, srcPort,
                        initialServerSeq, session.clientSeq, 0x12,
                        ByteArray(0), 0, includeMss = true
                    )
                    tunWriteQueue.offer(synAck)

                    val inStream = sock.getInputStream()
                    val rBuf = ByteArray(1360)
                    while (isRunning && !sock.isClosed) {
                        val rLen = inStream.read(rBuf)
                        if (rLen <= 0) {
                            synchronized(session.lock) {
                                val finPkt = buildIpv4TcpPacket(dstIp, dstPort, srcIp, srcPort, session.serverSeq, session.clientSeq, 0x11, ByteArray(0), 0)
                                tunWriteQueue.offer(finPkt)
                            }
                            break
                        }
                        val copyReply = ByteArray(rLen)
                        System.arraycopy(rBuf, 0, copyReply, 0, rLen)
                        synchronized(session.lock) {
                            val dataPkt = buildIpv4TcpPacket(dstIp, dstPort, srcIp, srcPort, session.serverSeq, session.clientSeq, 0x18, copyReply, rLen)
                            session.serverSeq = (session.serverSeq + rLen) and 0xFFFFFFFFL
                            tunWriteQueue.offer(dataPkt)
                        }
                    }
                } catch (_: Exception) {
                    val rstPkt = buildIpv4TcpPacket(dstIp, dstPort, srcIp, srcPort, 0L, (seq + 1) and 0xFFFFFFFFL, 0x14, ByteArray(0), 0)
                    tunWriteQueue.offer(rstPkt)
                } finally {
                    tcpSessions.remove(key)?.socket?.close()
                }
            }
            return
        }

        val session = tcpSessions[key] ?: return
        if (rst) {
            try { session.socket.close() } catch (_: Exception) {}
            tcpSessions.remove(key)
            return
        }

        if (fin) {
            synchronized(session.lock) {
                session.clientSeq = (seq + payloadLen + 1) and 0xFFFFFFFFL
                val finAck = buildIpv4TcpPacket(dstIp, dstPort, srcIp, srcPort, session.serverSeq, session.clientSeq, 0x11, ByteArray(0), 0)
                tunWriteQueue.offer(finAck)
            }
            try { session.socket.close() } catch (_: Exception) {}
            tcpSessions.remove(key)
            return
        }

        if (payloadLen > 0) {
            val copy = ByteArray(payloadLen)
            System.arraycopy(buf, payloadOffset, copy, 0, payloadLen)
            vpnExecutor?.execute {
                try {
                    synchronized(session.lock) {
                        if (seq != session.clientSeq) {
                            val dupAck = buildIpv4TcpPacket(dstIp, dstPort, srcIp, srcPort, session.serverSeq, session.clientSeq, 0x10, ByteArray(0), 0)
                            tunWriteQueue.offer(dupAck)
                            return@execute
                        }
                        session.socket.getOutputStream().write(copy)
                        session.socket.getOutputStream().flush()
                        session.clientSeq = (seq + payloadLen) and 0xFFFFFFFFL
                        val ackPkt = buildIpv4TcpPacket(dstIp, dstPort, srcIp, srcPort, session.serverSeq, session.clientSeq, 0x10, ByteArray(0), 0)
                        tunWriteQueue.offer(ackPkt)
                    }
                } catch (_: Exception) {
                    tcpSessions.remove(key)?.socket?.close()
                }
            }
        }
    }

    private fun buildIpv4UdpPacket(srcIp: String, srcPort: Int, dstIp: String, dstPort: Int, payload: ByteArray, payloadLen: Int): ByteArray {
        val totalLen = 28 + payloadLen
        val pkt = ByteArray(totalLen)
        pkt[0] = 0x45
        pkt[2] = (totalLen shr 8).toByte()
        pkt[3] = (totalLen and 0xFF).toByte()
        pkt[8] = 64
        pkt[9] = 17
        writeIpBytes(pkt, 12, srcIp)
        writeIpBytes(pkt, 16, dstIp)

        val ipSum = computeChecksum(pkt, 0, 20)
        pkt[10] = (ipSum shr 8).toByte()
        pkt[11] = (ipSum and 0xFF).toByte()

        val udpLen = 8 + payloadLen
        pkt[20] = (srcPort shr 8).toByte()
        pkt[21] = (srcPort and 0xFF).toByte()
        pkt[22] = (dstPort shr 8).toByte()
        pkt[23] = (dstPort and 0xFF).toByte()
        pkt[24] = (udpLen shr 8).toByte()
        pkt[25] = (udpLen and 0xFF).toByte()
        System.arraycopy(payload, 0, pkt, 28, payloadLen)
        return pkt
    }

    private fun buildIpv4TcpPacket(
        srcIp: String, srcPort: Int, dstIp: String, dstPort: Int,
        seq: Long, ackNum: Long, flags: Int, payload: ByteArray, payloadLen: Int,
        includeMss: Boolean = false
    ): ByteArray {
        val tcpHeaderSize = if (includeMss) 24 else 20
        val totalLen = 20 + tcpHeaderSize + payloadLen
        val pkt = ByteArray(totalLen)
        pkt[0] = 0x45
        pkt[2] = (totalLen shr 8).toByte()
        pkt[3] = (totalLen and 0xFF).toByte()
        pkt[8] = 64
        pkt[9] = 6
        writeIpBytes(pkt, 12, srcIp)
        writeIpBytes(pkt, 16, dstIp)

        val ipSum = computeChecksum(pkt, 0, 20)
        pkt[10] = (ipSum shr 8).toByte()
        pkt[11] = (ipSum and 0xFF).toByte()

        pkt[20] = (srcPort shr 8).toByte()
        pkt[21] = (srcPort and 0xFF).toByte()
        pkt[22] = (dstPort shr 8).toByte()
        pkt[23] = (dstPort and 0xFF).toByte()
        ByteBuffer.wrap(pkt, 24, 4).putInt(seq.toInt())
        ByteBuffer.wrap(pkt, 28, 4).putInt(ackNum.toInt())
        pkt[32] = if (includeMss) 0x60.toByte() else 0x50.toByte()
        pkt[33] = flags.toByte()
        pkt[34] = 0xFF.toByte()
        pkt[35] = 0xFF.toByte()

        if (includeMss) {
            pkt[40] = 0x02
            pkt[41] = 0x04
            pkt[42] = 0x05
            pkt[43] = 0x50
        }

        val dataOffset = 20 + tcpHeaderSize
        if (payloadLen > 0) System.arraycopy(payload, 0, pkt, dataOffset, payloadLen)

        val tcpLen = tcpHeaderSize + payloadLen
        val pseudo = ByteArray(12 + tcpLen)
        System.arraycopy(pkt, 12, pseudo, 0, 8)
        pseudo[9] = 6
        pseudo[10] = (tcpLen shr 8).toByte()
        pseudo[11] = (tcpLen and 0xFF).toByte()
        System.arraycopy(pkt, 20, pseudo, 12, tcpLen)
        val tcpSum = computeChecksum(pseudo, 0, pseudo.size)
        pkt[36] = (tcpSum shr 8).toByte()
        pkt[37] = (tcpSum and 0xFF).toByte()
        return pkt
    }

    private fun writeIpBytes(buf: ByteArray, offset: Int, ip: String) {
        val parts = ip.split(".")
        for (i in 0..3) buf[offset + i] = (parts[i].toIntOrNull() ?: 0).toByte()
    }

    private fun computeChecksum(buf: ByteArray, offset: Int, len: Int): Int {
        var sum = 0
        var i = offset
        var remaining = len
        while (remaining > 1) {
            sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            i += 2
            remaining -= 2
        }
        if (remaining > 0) sum += (buf[i].toInt() and 0xFF) shl 8
        while ((sum shr 16) != 0) sum = (sum and 0xFFFF) + (sum shr 16)
        return sum.inv() and 0xFFFF
    }

    private fun isIgnoredIp(ip: String): Boolean {
        return ip.isEmpty() ||
                ip == "8.8.8.8" ||
                ip == "8.8.4.4" ||
                ip == "1.1.1.1" ||
                ip == "255.255.255.255" ||
                ip.startsWith("0.") ||
                ip.startsWith("127.") ||
                ip.startsWith("10.") ||
                ip.startsWith("192.168.") ||
                ip.startsWith("224.") ||
                ip.startsWith("239.") ||
                ip.matches(Regex("^172\\.(1[6-9]|2[0-9]|3[0-1])\\..*"))
    }

    private fun updateHud(text: String, color: Int) {
        mainHandler.post {
            if (::hudView.isInitialized && hudView.isAttachedToWindow) {
                hudView.text = text
                hudView.setTextColor(color)
            }
        }
    }

    private fun stopVpnResourcesOnly() {
        isRunning = false
        try { tunInStream?.close() } catch (_: Exception) {}
        try { tunOutStream?.close() } catch (_: Exception) {}
        try {
            vpnInterface?.close()
            vpnInterface = null
        } catch (_: Exception) {}

        try {
            udpSessions.values.forEach { it.socket.close() }
            udpSessions.clear()
            tcpSessions.values.forEach { it.socket.close() }
            tcpSessions.clear()
            tunWriteQueue.clear()
            vpnExecutor?.shutdownNow()
        } catch (_: Exception) {}
    }

    private fun stopEverything() {
        if (!isRunning && vpnInterface == null && rootProcess == null) return
        Log.i(TAG, "stopEverything() tearing down VPN & Overlay")
        if (lastGradedIp.isNotEmpty()) {
            IpHistoryStore.finalizeIp(this, lastGradedIp, getActiveGameName())
        }
        stopVpnResourcesOnly()

        try {
            if (useRootMode) {
                cleanIptablesRules()
                rootOut?.writeBytes("exit\n")
                rootOut?.flush()
                rootProcess?.destroy()
                rootOut?.close()
                rootIn?.close()
                rootProcess = null
                rootOut = null
                rootIn = null
            }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        stopEverything()
        if (::hudView.isInitialized && hudView.isAttachedToWindow) {
            try {
                windowManager.removeView(hudView)
            } catch (_: Exception) {}
        }
        super.onDestroy()
    }
}
