package com.jiebao.wmsapp

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Diagnostic log (LOG_ANALYSIS_20261128 §11 item 12): every EXEC sent, every
 * response type received, and which routing branch was taken. The user can
 * view it from the app menu (last lines) and export it.
 *
 * CONFIDENTIALITY: the log contains the user's login password and session
 * token in the raw EXEC / login reply. Those values are masked (replaced by
 * "***") before anything is written — see [setSecrets]. Nothing secret is
 * ever written to the file. The file lives in the app's external files dir
 * (not shared storage) and is only exported when the user taps "导出日志".
 */
object WmsDiagLog {
    private const val MAX_BYTES = 256 * 1024
    private const val KEEP_BYTES = 128 * 1024

    private var file: File? = null
    private val secrets = LinkedHashSet<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val lock = Any()

    fun init(f: File) {
        synchronized(lock) {
            file = f
            // Bound the file on startup: keep only the tail.
            if (f.exists() && f.length() > MAX_BYTES) truncate(f)
        }
    }

    fun logFile(): File? = synchronized(lock) { file }

    /** Values that must never appear in the log (password, session token).
     * Added, never replaced — call again when a new token is issued. */
    fun setSecrets(vararg values: String?) {
        synchronized(lock) {
            for (v in values) {
                if (!v.isNullOrBlank() && v.length >= 4) secrets.add(v)
            }
        }
    }

    /** Append a timestamped line (secrets masked). No-op before init. */
    fun log(line: String) {
        synchronized(lock) {
            val f = file ?: return
            val masked = mask(line)
            try {
                f.appendText("${timeFmt.format(Date())} $masked\n")
                if (f.length() > MAX_BYTES) truncate(f)
            } catch (_: Exception) {
                // Logging must never break the app.
            }
        }
    }

    /** Last [maxLines] of the log (for the in-app viewer). */
    fun readTail(maxLines: Int = 200): String {
        synchronized(lock) {
            val f = file ?: return "日志未初始化"
            if (!f.exists()) return "暂无日志"
            return try {
                f.readLines().takeLast(maxLines).joinToString("\n")
            } catch (_: Exception) {
                "日志读取失败"
            }
        }
    }

    /** Clear the log file. */
    fun clear() {
        synchronized(lock) {
            try {
                file?.writeText("")
            } catch (_: Exception) {
            }
        }
    }

    private fun mask(text: String): String {
        var out = text
        for (s in secrets) {
            if (s in out) out = out.replace(s, "***")
        }
        return out
    }

    private fun truncate(f: File) {
        try {
            val bytes = f.readBytes()
            val tail = bytes.takeLast(KEEP_BYTES).toByteArray()
            f.writeBytes(tail)
        } catch (_: Exception) {
        }
    }
}
