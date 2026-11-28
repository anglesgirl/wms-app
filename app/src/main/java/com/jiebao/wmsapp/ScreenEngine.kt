package com.jiebao.wmsapp

/**
 * The generic screen engine (LOG_ANALYSIS_20261128 §1, §11).
 *
 * The framework is one engine for every screen: fetch the screen definition
 * (META01 -> OT,03) -> render it -> submit its SEND fields as an EXEC ->
 * route the reply by its type number (rectype) through the screen's
 * IFRECEIVE / SENDIF instructions -> next screen. Only the data changes.
 *
 * Routing rules, in order (see ScreenEngine.routeAfterExec):
 * 1. Error reply (RF,09 / result != "No Error") -> the ERROR instruction's
 *    target, else stay on the screen and show the error. ERROR is NEVER
 *    used for a successful reply.
 * 2. OT,03 with an empty definition -> the flow ended -> back to M2.
 * 3. OT,03 with a definition -> render the new definition.
 * 4. Data (OT,00/01/02) or Ack (OT,05):
 *    - Lookup screen (LOOKUPSCREEN) -> the lookup return rule (see
 *      lookupReturn): no data rows -> caller's next screen; the response
 *      contains the caller's taskgroup (validation passed) -> caller's next
 *      screen; otherwise the first matching IFRECEIVE (result screen).
 *    - Normal screen -> first matching IFRECEIVE (by rectype), then first
 *      matching SENDIF (by rectype), then fall back to M2.
 * 5. A NOXMIT screen exits via SENDIF with no reply (only TRUE matches).
 *
 * Anything the log did not determine is logged and marked TODO (unverified)
 * instead of guessed: the LOC-vs-PUTAWAYZONE lookup distinction (§4.6),
 * the empty-OT,03 -> M2 rule (§10 diff 7, one sample), and the
 * no-IFRECEIVE-match -> M2 fallback (§10 diff 8, one sample).
 */
object ScreenEngine {

    /** Where an EXEC reply (or a screen exit) leads. */
    sealed class Route {
        /** Go to a screen by name; [rows] is the reply's data (mapped to the
         * target's RECEIVE fields when the screen maps data to it). */
        data class Go(
            val screen: String,
            val rows: List<List<String>> = emptyList(),
            val note: String = ""
        ) : Route()

        /** Stay on the current screen and show a message. */
        data class Stay(val message: String) : Route()

        /** The flow ended (empty OT,03 after a final step) — back to M2. */
        object FlowDone : Route()

        /** A fresh screen definition arrived (OT,03 with text) — render it. */
        data class NewDef(val defText: String) : Route()
    }

    /** First matching SENDIF target for [rectype] (null = screen exit, only
     * TRUE matches). SENDIFs are evaluated in definition order. */
    fun evalSendif(def: ScreenDef, rectype: Int?): String? {
        for ((target, cond) in def.sendifs) {
            if (ScreenCondition.eval(cond, rectype)) return target
        }
        return null
    }

    /** First matching IFRECEIVE target for the reply's rectype, in
     * definition order. */
    fun evalIfReceive(def: ScreenDef, rectype: Int): String? {
        for ((target, cond) in def.ifReceives) {
            if (ScreenCondition.eval(cond, rectype)) return target
        }
        return null
    }

    /**
     * Route after an EXEC reply on screen [def].
     * [caller] is the screen that opened this one as a lookup (null when this
     * screen was opened normally); [callerTaskgroup] is the caller's
     * `taskgroup` value (the current task number), used by the lookup
     * validation heuristic. [log] receives a one-line trace of the decision.
     */
    fun routeAfterExec(
        def: ScreenDef,
        resp: WmsResponse,
        caller: ScreenDef?,
        callerTaskgroup: String?,
        log: (String) -> Unit
    ): Route {
        val rt = resp.rectype
        return when (resp) {
            is WmsResponse.Error -> {
                val target = def.errorTarget
                log("${def.screenName} ERROR 响应: ${resp.message} -> ${target ?: "停留"}")
                if (target != null) Route.Go(target, note = "错误: ${resp.message}")
                else Route.Stay(resp.message)
            }
            is WmsResponse.Screen -> {
                if (resp.defText.isBlank()) {
                    log("${def.screenName} OT,03 空定义 -> 流程结束，回 M2 (TODO: 单样本待验证)")
                    Route.FlowDone
                } else {
                    log("${def.screenName} OT,03 新屏定义")
                    Route.NewDef(resp.defText)
                }
            }
            is WmsResponse.Empty -> {
                log("${def.screenName} 空响应 (超时/无法识别) -> 停留")
                Route.Stay("服务器无响应")
            }
            is WmsResponse.Data, is WmsResponse.Data2, is WmsResponse.Ack -> {
                val rows = when (resp) {
                    is WmsResponse.Data -> resp.rows
                    is WmsResponse.Data2 -> resp.rows
                    else -> emptyList()
                }
                if (def.isLookupScreen) {
                    return lookupReturn(def, rows, rt, caller, callerTaskgroup, log)
                }
                val target = evalIfReceive(def, rt) ?: evalSendif(def, rt)
                if (target != null) {
                    log("${def.screenName} rectype=$rt -> $target")
                    Route.Go(target, rows)
                } else {
                    log("${def.screenName} rectype=$rt 无 IFRECEIVE/SENDIF 匹配 -> 回落 M2 (TODO: 单样本待验证)")
                    Route.Go("M2", rows, note = "无匹配跳转，回主菜单")
                }
            }
        }
    }

    /**
     * Lookup return rule (LOG_ANALYSIS_20261128 §4.6, §10 diff 5).
     * After a LOOKUPSCREEN EXEC:
     * 1. No data rows -> validation passed -> the caller's next screen
     *    (its SENDIF(TRUE) target).
     * 2. The response data contains the caller's taskgroup (the current task
     *    number) -> validation passed -> the caller's next screen. This is
     *    the PUTAWAYZONE case: the reply lists the tasks whose putaway zone
     *    contains this loc, and the current task is among them.
     *    TODO (unverified, one sample pair): the exact "show the selector
     *    vs pass validation" condition is not fully determined; this
     *    heuristic reproduces the two observed flows (LOC -> STDPK11-1,
     *    PUTAWAYZONE -> STDPK12X-1). Log the branch and re-check with more
     *    samples.
     * 3. Otherwise -> the first matching IFRECEIVE (the result selection
     *    screen, e.g. SNL01S / STDPK11-1).
     * 4. No match -> M2.
     */
    fun lookupReturn(
        def: ScreenDef,
        rows: List<List<String>>,
        rectype: Int,
        caller: ScreenDef?,
        callerTaskgroup: String?,
        log: (String) -> Unit
    ): Route {
        val dataRows = rows.filter { r -> r.any { it.isNotBlank() } }
        val callerNext = caller?.let { evalSendif(it, null) }
        if (dataRows.isEmpty()) {
            log("${def.screenName} 查找无数据 -> 调用者下一屏 ${callerNext ?: "M2"}")
            return Route.Go(callerNext ?: "M2")
        }
        val task = callerTaskgroup?.takeIf { it.isNotBlank() }
        if (task != null && dataRows.any { row -> row.any { it == task } }) {
            log("${def.screenName} 查找含当前任务 $task (校验通过) -> 调用者下一屏 ${callerNext ?: "M2"} (TODO: 判定待验证)")
            return Route.Go(callerNext ?: "M2")
        }
        val target = evalIfReceive(def, rectype)
        if (target != null) {
            log("${def.screenName} 查找有 ${dataRows.size} 行 -> 结果选择屏 $target")
            return Route.Go(target, rows)
        }
        log("${def.screenName} 查找有数据但无 IFRECEIVE 匹配 -> 回落 M2")
        return Route.Go("M2", rows)
    }

    /**
     * Route on screen exit (NOXMIT screen submit): evaluate SENDIF with no
     * reply (only TRUE matches). Returns null when there is no SENDIF(TRUE)
     * (should not happen for a NOXMIT screen).
     */
    fun routeOnExit(def: ScreenDef, log: (String) -> Unit): String? {
        val target = evalSendif(def, null)
        log("${def.screenName} NOXMIT 退出 SENDIF(TRUE) -> ${target ?: "无"}")
        return target
    }

    /**
     * Map response data rows to a screen's RECEIVE fields (seq >= 10) in
     * order (LOG_ANALYSIS_20261128 §4.3). Each row's leading empty values
     * (the echoed header columns) are skipped first. Returns name -> value
     * for the fields that got a value.
     */
    fun mapRowsToReceive(def: ScreenDef, rows: List<List<String>>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val row = rows.firstOrNull() ?: return out
        val data = row.dropWhile { it.isBlank() }
        val receiveFields = def.fields.filter { it.direction == "RECEIVE" && it.seq >= 10 }.sortedBy { it.seq }
        for ((i, f) in receiveFields.withIndex()) {
            if (i < data.size) out[f.name] = data[i]
        }
        return out
    }

    /**
     * Pickable items on a SEARCHRESULT screen: the row's data values
     * (Value1..7, after skipping leading empties) as the key, with the
     * matching Desc value as the subtitle. Returns (value, subtitle) pairs.
     * E.g. LOC rows -> ("101A", "区"); SNL01 rows -> ("CY5PV0003P", "103A0118-1").
     */
    fun selectorItems(rows: List<List<String>>): List<Pair<String, String>> {
        val items = ArrayList<Pair<String, String>>()
        for (row in rows) {
            val data = row.dropWhile { it.isBlank() }
            val values = data.take(7)
            val descs = data.drop(7).take(7)
            for ((i, v) in values.withIndex()) {
                if (v.isBlank()) continue
                items.add(v to descs.getOrNull(i).orEmpty())
            }
        }
        return items
    }
}
