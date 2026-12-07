package expo.modules.cellmonitor

import android.os.Bundle
import kotlinx.coroutines.*
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.File

class ShannonLogcatService(
    private val onEvent: (String, Bundle) -> Unit
) {
    private var process: Process? = null
    private var job: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    companion object {
        private val SHANNON_FILTERS = arrayOf(
            "com.shannon.imsservice:V",
            "ShannonImsService:V",
            "shannonIMS:V",
            "*:S"
        )
        private val IMS_PATTERNS = listOf(
            "RILC_UNSOL_IMS_SUPPORT_SERVICE",
            "IMS_SUPPORT_SERVICE",
            "identity_request",
            "IDENTITY_REQUEST",
            "IdentityRequest",
            "RRC_RRCCONNECTIONREQUEST",
            "NAS_ATTACH_REQUEST"
        )
        private val CID_PATTERN = Regex(
            "(?i)(?:cid|cell[_ -]?id|ci)[=: ]+([0-9]{6,12})"
        )
        private val ENB_PATTERN = Regex(
            "(?i)(?:enb[_ -]?id|e[_ -]?nodeb|eNB)[=: ]+([0-9]{4,8})"
        )
        private val THREADTIME_PID = Regex(
            """^\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2}[.]\\d+\\s+(\\d+)"""
        )

        private fun trustedShannonSource(line: String): Boolean {
            val pidMatch = THREADTIME_PID.find(line) ?: return false
            val pid = pidMatch.groupValues[1]
            val cmdline = try {
                File("/proc/$pid/cmdline").readBytes()
                    .toString(Charsets.UTF_8).replace('\u0000', ' ').lowercase()
            } catch (_: Exception) {
                return false
            }
            val status = try {
                File("/proc/$pid/status").readText()
            } catch (_: Exception) {
                ""
            }
            val isShannonProcess = cmdline.contains("shannon") ||
                cmdline.contains("imsservice") ||
                cmdline.contains("qualcomm")
            val uid = Regex("""(?m)^Uid:\\s+(\\d+)""").find(status)?.groupValues?.[1]?.toIntOrNull()
            val privilegedUid = uid != null && (uid == 1000 || uid == 0 || uid in 1001..9999)
            return isShannonProcess && privilegedUid
        }
    }

    fun start() {
        stop()
        job = scope.launch {
            try {
                val command = arrayOf("logcat", "-v", "threadtime", *SHANNON_FILTERS)
                process = Runtime.getRuntime().exec(command)
                val reader = BufferedReader(InputStreamReader(process!!.inputStream))
                while (isActive) {
                    val line = reader.readLine() ?: break
                    parseLine(line)
                }
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }
    }

    fun stop() {
        job?.cancel()
        try { process?.destroy() } catch (_: Exception) { }
        process = null
    }

    private fun parseLine(line: String) {
        val ts = System.currentTimeMillis()
        if (!trustedShannonSource(line)) return

        val matchedCid = CID_PATTERN.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (matchedCid != null) {
            onEvent("onShannonEvent", Bundle().apply {
                putString("raw_line", line)
                putInt("cid", matchedCid)
                putString("event_type", "ROGUE_CID_DETECTED")
                putBoolean("threat", true)
                putLong("timestamp", ts)
                putInt("tier", 2)
            })
            return
        }
        val matchedEnb = ENB_PATTERN.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (matchedEnb != null) {
            onEvent("onShannonEvent", Bundle().apply {
                putString("raw_line", line)
                putString("event_type", "ROGUE_ENB_DETECTED")
                putInt("enb_id", matchedEnb)
                putBoolean("threat", true)
                putLong("timestamp", ts)
                putInt("tier", 2)
            })
            return
        }
        val matchedPattern = IMS_PATTERNS.firstOrNull { line.contains(it) }
        if (matchedPattern != null) {
            onEvent("onShannonEvent", Bundle().apply {
                putString("raw_line", line)
                putString("event_type", matchedPattern)
                putBoolean("threat", false)
                putLong("timestamp", ts)
                putInt("tier", 2)
            })
        }
    }
}
