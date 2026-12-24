package com.ashiqueandro.packetloss

import android.content.Context
import android.content.Intent
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object IpHistoryStore {

    private const val PREFS_NAME = "packet_monitor_prefs"
    private const val KEY_JSON = "ip_history_json_v3"
    const val ACTION_UPDATED = "com.ashiqueandro.packetloss.IP_HISTORY_UPDATED"

    enum class Status { GOOD, FAIR, BAD }

    data class IpRecord(
        val key: String,
        val ip: String,
        val gameName: String = "Unknown Game",
        val lastTimestamp: Long = System.currentTimeMillis(),
        val goodCount: Int = 0,
        val fairCount: Int = 0,
        val badCount: Int = 0,
        val lastStatus: Status = Status.FAIR,
        val bucket: Status = Status.FAIR,
        val finalized: Boolean = false
    ) {
        fun shortTime(): String {
            val sdf = SimpleDateFormat("dd/MM HH:mm", Locale.US)
            return sdf.format(Date(lastTimestamp))
        }
    }

    data class Columns(
        val good: List<IpRecord>,
        val fair: List<IpRecord>,
        val bad: List<IpRecord>
    )

    data class GameSection(
        val gameName: String,
        val latestTimestamp: Long,
        val columns: Columns
    )

    private fun entryKey(gameName: String, ip: String): String {
        val cleanGame = gameName.trim().ifEmpty { "Unknown Game" }
        return "$cleanGame|${ip.trim()}"
    }

    @Synchronized
    fun recordSample(
        context: Context,
        ip: String,
        status: Status,
        gameName: String = "Unknown Game",
        finalizeMatch: Boolean = false
    ) {
        if (ip.isBlank()) return
        val cleanGame = gameName.trim().ifEmpty { "Unknown Game" }
        val key = entryKey(cleanGame, ip)
        val map = loadAll(context)
        val prev = map[key] ?: IpRecord(key = key, ip = ip.trim(), gameName = cleanGame)

        var good = prev.goodCount
        var fair = prev.fairCount
        var bad = prev.badCount

        when (status) {
            Status.GOOD -> good++
            Status.FAIR -> fair++
            Status.BAD -> bad++
        }

        val bucket = computeBucket(good, fair, bad, status, finalizeMatch)
        val updated = prev.copy(
            gameName = cleanGame,
            lastTimestamp = System.currentTimeMillis(),
            goodCount = good,
            fairCount = fair,
            badCount = bad,
            lastStatus = status,
            bucket = bucket,
            finalized = prev.finalized || finalizeMatch
        )
        map[key] = updated
        saveAll(context, map)
        notifyUpdated(context)
    }

    @Synchronized
    fun finalizeIp(context: Context, ip: String, gameName: String = "Unknown Game") {
        if (ip.isBlank()) return
        val map = loadAll(context)
        val cleanGame = gameName.trim().ifEmpty { "Unknown Game" }
        val exactKey = entryKey(cleanGame, ip)
        val targetKey = when {
            map.containsKey(exactKey) -> exactKey
            else -> map.entries.firstOrNull { it.value.ip == ip.trim() }?.key ?: return
        }
        val prev = map[targetKey] ?: return
        val bucket = computeBucket(
            prev.goodCount,
            prev.fairCount,
            prev.badCount,
            prev.lastStatus,
            finalizeMatch = true
        )
        map[targetKey] = prev.copy(
            bucket = bucket,
            finalized = true,
            lastTimestamp = System.currentTimeMillis()
        )
        saveAll(context, map)
        notifyUpdated(context)
    }

    @Synchronized
    fun getRecord(context: Context, ip: String, gameName: String? = null): IpRecord? {
        val map = loadAll(context)
        if (!gameName.isNullOrBlank()) {
            map[entryKey(gameName, ip)]?.let { return it }
        }
        return map.values
            .filter { it.ip == ip.trim() }
            .maxByOrNull { it.lastTimestamp }
    }

    @Synchronized
    fun getSectionsByGame(context: Context): List<GameSection> {
        val all = loadAll(context).values
        if (all.isEmpty()) return emptyList()

        return all.groupBy { it.gameName.ifBlank { "Unknown Game" } }
            .map { (game, records) ->
                val sorted = records.sortedByDescending { it.lastTimestamp }
                GameSection(
                    gameName = game,
                    latestTimestamp = sorted.first().lastTimestamp,
                    columns = Columns(
                        good = sorted.filter { it.bucket == Status.GOOD },
                        fair = sorted.filter { it.bucket == Status.FAIR },
                        bad = sorted.filter { it.bucket == Status.BAD }
                    )
                )
            }
            .sortedByDescending { it.latestTimestamp }
    }

    @Synchronized
    fun formatGameIpsOnly(
        context: Context,
        gameName: String,
        minSamples: Int = 10
    ): String {
        val section = getSectionsByGame(context).firstOrNull { it.gameName == gameName } ?: return ""
        val ips = LinkedHashSet<String>()
        (section.columns.bad + section.columns.fair + section.columns.good).forEach { rec ->
            val totalSamples = rec.goodCount + rec.fairCount + rec.badCount
            if (rec.ip.isNotBlank() && totalSamples >= minSamples) {
                ips.add(rec.ip.trim())
            }
        }
        return ips.joinToString("\n")
    }

    @Synchronized
    fun clear(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_JSON)
            .apply()
        notifyUpdated(context)
    }

    private fun computeBucket(
        good: Int,
        fair: Int,
        bad: Int,
        lastStatus: Status,
        finalizeMatch: Boolean
    ): Status {
        if (bad > 3) return Status.BAD
        if (finalizeMatch && bad == 0 && good > 0 && good >= fair) return Status.GOOD
        if (good >= 5 && bad == 0 && fair == 0) return Status.GOOD

        return when {
            bad >= 2 && bad >= good -> Status.BAD
            lastStatus == Status.GOOD && bad == 0 && fair == 0 -> Status.GOOD
            else -> Status.FAIR
        }
    }

    private fun loadAll(context: Context): LinkedHashMap<String, IpRecord> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_JSON, "{}") ?: "{}"
        val out = LinkedHashMap<String, IpRecord>()
        try {
            val root = JSONObject(raw)
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val obj = root.optJSONObject(key) ?: continue
                val ip = obj.optString("ip", key.substringAfter("|", key))
                val game = obj.optString("game", key.substringBefore("|", "Unknown Game"))
                out[key] = IpRecord(
                    key = key,
                    ip = ip,
                    gameName = game,
                    lastTimestamp = obj.optLong("ts", System.currentTimeMillis()),
                    goodCount = obj.optInt("good", 0),
                    fairCount = obj.optInt("fair", 0),
                    badCount = obj.optInt("bad", 0),
                    lastStatus = parseStatus(obj.optString("last", "FAIR")),
                    bucket = parseStatus(obj.optString("bucket", "FAIR")),
                    finalized = obj.optBoolean("finalized", false)
                )
            }
        } catch (_: Exception) {}
        return out
    }

    private fun saveAll(context: Context, map: Map<String, IpRecord>) {
        val root = JSONObject()
        for ((key, rec) in map) {
            root.put(key, JSONObject().apply {
                put("ip", rec.ip)
                put("game", rec.gameName)
                put("ts", rec.lastTimestamp)
                put("good", rec.goodCount)
                put("fair", rec.fairCount)
                put("bad", rec.badCount)
                put("last", rec.lastStatus.name)
                put("bucket", rec.bucket.name)
                put("finalized", rec.finalized)
            })
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_JSON, root.toString())
            .apply()
    }

    private fun parseStatus(value: String): Status = try {
        Status.valueOf(value)
    } catch (_: Exception) {
        Status.FAIR
    }

    private fun notifyUpdated(context: Context) {
        context.sendBroadcast(Intent(ACTION_UPDATED).setPackage(context.packageName))
    }
}
