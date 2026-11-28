package com.jiebao.wmsapp

/**
 * Pure response parser (no Android dependency — unit-testable).
 * Parses a routed response ("<reqId> <csv...>").
 *
 * Normal layout: [0]=1, [1]=user, [2]=session, [3]=whse, [4]=OT/RF,
 * [5]=type (00/01/02/03/05/09), [6]=host, [7]=result ("No Error" or error
 * text), [8]=count, [9..]=data. Multi-row OT,00/OT,01 and OT,03 defs follow
 * a blob separator. RF,09 errors use the same layout with literal "%s"
 * placeholders for the header/host fields.
 *
 * Blob separator has two wire forms (LOG_ANALYSIS_20261128 §1.1):
 * - real '\u000C' (single-encoded %0C): META01 screen defs, OT,00/OT,01 results.
 * - literal "%0C" (double-encoded %250C): META02 translations, 2 OT,01 results.
 * The parser takes whichever appears first as the blob start and normalizes
 * literal "%0C" separators to real '\u000C' before splitting rows.
 *
 * Response type number = rectype: OT,00=0, OT,01=1, OT,02=2, OT,03=3,
 * OT,05=5, RF,09=9. The screen's IFRECEIVE instructions match on it.
 *
 * The "NO SESSION" error shifts one field: [4]=INFOR, [5]=screen
 * (e.g. STDPK1), [6]=type (9), [7]=host, [8]=result, [9]=count.
 * So when [5] is not a known type, anchor on the host field instead.
 */
object WmsResponseParser {
    const val HOST = "wms.pantum.com:443"

    fun parse(data: String): WmsResponse {
        if (data.isEmpty()) return WmsResponse.Empty("timeout")
        val sp = data.indexOf(' ')
        if (sp < 0) return WmsResponse.Empty(data)
        val csv = data.substring(sp + 1)
        // Blob start: first real '\u000C' or literal "%0C" (double-encoded).
        val ffReal = csv.indexOf('\u000C')
        val ffLit = csv.indexOf("%0C")
        val (ff, sepLen) = when {
            ffReal >= 0 && ffLit >= 0 -> if (ffReal < ffLit) ffReal to 1 else ffLit to 3
            ffReal >= 0 -> ffReal to 1
            ffLit >= 0 -> ffLit to 3
            else -> -1 to 0
        }
        val headerPart = if (ff >= 0) csv.substring(0, ff) else csv
        var payload = if (ff >= 0) csv.substring(ff + sepLen) else ""
        // Literal "%0C" separators inside the blob mean the whole blob was
        // double-encoded; normalize them to real '\u000C' row separators.
        if (sepLen == 3) payload = payload.replace("%0C", "\u000C")
        val fields = headerPart.split(',').map { WmsCodec.decode(it) }
        if (fields.size < 8) return WmsResponse.Empty(data)
        var typeIdx = 5
        var resultIdx = 7
        var countIdx = 8
        if (fields[5] !in setOf("00", "01", "02", "03", "05", "09")) {
            val hostIdx = fields.indexOfFirst { it == HOST || it.contains("wms.pantum.com") }
            if (hostIdx >= 2) {
                typeIdx = hostIdx - 1
                resultIdx = hostIdx + 1
                countIdx = hostIdx + 2
            }
        }
        if (fields.size <= resultIdx) return WmsResponse.Empty(data)
        val type = fields[typeIdx]
        val result = fields[resultIdx]
        if (type == "09" || type == "9" || result != "No Error") {
            val msg = if (result.isEmpty() || result == "%s") "未知错误" else result
            return WmsResponse.Error(msg)
        }
        return when (type) {
            "00", "01" -> {
                // OT,00 and OT,01 have the same shape: header + data rows.
                // First row: comma fields after the count (present when there
                // is no blob separator right after the count — single-row
                // results and the login reply). Further rows: '\u000C'-
                // separated sections (each starts with a comma, so its first
                // value is "").
                val rows = ArrayList<List<String>>()
                if (fields.size > countIdx + 1) {
                    rows.add(fields.subList(countIdx + 1, fields.size))
                }
                if (ff >= 0 && payload.isNotEmpty()) {
                    rows.addAll(QueryResultParser.parseRows(payload))
                }
                WmsResponse.Data(rows, if (type == "00") 0 else 1)
            }
            "02" -> {
                val rows = ArrayList<List<String>>()
                if (fields.size > countIdx + 1) {
                    rows.add(fields.subList(countIdx + 1, fields.size))
                }
                if (ff >= 0 && payload.isNotEmpty()) {
                    rows.addAll(QueryResultParser.parseRows(payload))
                }
                WmsResponse.Data2(rows)
            }
            "03" -> WmsResponse.Screen(payload)
            "05" -> WmsResponse.Ack
            else -> WmsResponse.Empty(data)
        }
    }
}

/** A parsed server reply to an EXEC. [rectype] is the response type number
 * (OT,00=0, OT,01=1, OT,02=2, OT,03=3, OT,05=5, RF,09=9, unknown=-1) —
 * the screen's IFRECEIVE instructions match on it. */
sealed class WmsResponse {
    abstract val rectype: Int

    /** One-line summary for the diagnostic log: type + shape only, no
     * field values (the values may contain the session token). */
    fun describe(): String = when (this) {
        is Data -> "OT,0$rectype rows=${rows.size} fields=${rows.firstOrNull()?.size ?: 0}"
        is Data2 -> "OT,02 rows=${rows.size} fields=${rows.firstOrNull()?.size ?: 0}"
        is Screen -> if (defText.isBlank()) "OT,03 空定义" else "OT,03 定义 ${defText.length} 字符"
        is Ack -> "OT,05"
        is Error -> "ERROR $message"
        is Empty -> if (raw.isEmpty()) "空响应(超时)" else "无法识别: ${raw.take(80)}"
    }

    /** OT,00 / OT,01: data rows (each row's first value is "" — leading comma). */
    data class Data(val rows: List<List<String>>, override val rectype: Int) : WmsResponse()

    /** OT,02: data rows (same shape as OT,01; kept distinct so callers can
     * tell the two apart — e.g. after STDPK12X-1, OT,02 means "go to STDPKFTH"). */
    data class Data2(val rows: List<List<String>>) : WmsResponse() {
        override val rectype: Int = 2
    }

    /** OT,03: screen definition text ("" when the reply carries no def). */
    data class Screen(val defText: String) : WmsResponse() {
        override val rectype: Int = 3
    }

    /** OT,05: empty confirmation (menu steps like M1, EQID01). No data —
     * only used for rectype routing. */
    object Ack : WmsResponse() {
        override val rectype: Int = 5
    }

    /** RF,09 / OT,09, or any reply whose result is not "No Error". */
    data class Error(val message: String) : WmsResponse() {
        override val rectype: Int = 9
    }

    /** Timeout ("") or an unrecognized reply. */
    data class Empty(val raw: String) : WmsResponse() {
        override val rectype: Int = -1
    }
}
