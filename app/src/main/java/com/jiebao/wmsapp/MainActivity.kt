package com.jiebao.wmsapp

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/**
 * Native WMS client. No WebView, no address bar — the server address is
 * fixed (wss://wms.pantum.com:443/wm_webrf) and screens are rendered from
 * the server's META01 definitions.
 *
 * Flow (LOG_ANALYSIS_20261128 §1): login (NSPRFMETAOT08, or reconnect
 * NSPRFWEBRFOT08 with the saved token) -> M2 main menu -> menus/forms.
 * After an EXEC the next screen comes from the generic engine
 * ([ScreenEngine]): the reply's rectype is matched against the screen's
 * IFRECEIVE / SENDIF instructions in definition order; ERROR only on an
 * error reply; no match falls back to M2.
 *
 * PDA notes: the scan gun sends key events into the focused EditText
 * (scanner = keyboard). The screen is kept on. F1 = submit, F2 = lookup
 * (only when the focused SEND field has a LKUP), F4 = the screen's
 * KEYSTROKE(F4) target, else back; the system Back key = the screen's
 * CANCEL target, else back.
 *
 * Field types (index 1): 0=label, 1=input, 2=choice, 3=multi, 4=date.
 * Type 2 (choice) has no option list in the def, so it renders as an
 * editable text field like type 1 (TODO: find the options source).
 *
 * TODOs (unverified — see LOG_ANALYSIS_20261128 §11):
 * - Selector submit (STDPK11-1 / SNL01S row pick -> EXEC): the process name
 *   and parameters are not in the log; F1 on a selector only shows a
 *   message for now. The SNL01 pick-mode fill-back (from STDPK21) works
 *   without it.
 * - Lookup return heuristic (LOC vs PUTAWAYZONE): see ScreenEngine.
 * - Empty OT,03 -> M2 and no-IFRECEIVE-match -> M2: one sample each.
 * - STDPK2's def is not in any captured log, so its field names are matched
 *   by label heuristics ("库位/箱", "序列号") — confirm on device.
 * - Multi-serial fill-back is comma-joined into the serial field; whether
 *   the server accepts that (vs one serial per submit) needs a device test.
 */
class MainActivity : Activity(), WmsProtocol.Listener {

    private lateinit var protocol: WmsProtocol
    private lateinit var session: WmsSession

    private lateinit var content: LinearLayout
    private lateinit var errorView: TextView
    private lateinit var btnF1: Button
    private lateinit var btnF2: Button
    private lateinit var btnF4: Button

    private var currentDef: ScreenDef? = null
    private val fieldInputs = HashMap<String, EditText>()
    private val fieldValues = HashMap<String, String>()
    private var focusedField: ScreenField? = null
    private var pendingRows: List<List<String>> = emptyList()
    private var selectedRow: Int = -1
    /** Multi-select positions on a SEARCHRESULT screen in pick mode. */
    private val selectedItems = HashSet<Int>()

    /** Back stack: (screen name, saved SEND values, result rows). */
    private val screenStack = ArrayDeque<ScreenState>()

    /** SNL01 pick mode: opened from a caller (STDPK21) to pick serials and
     * fill them back, instead of the standalone SNL01 query flow. */
    private var pickMode: Boolean = false
    private var pickCaller: String? = null
    private var pickField: String? = null
    /** When set, the lookup screen auto-submits once after it renders
     * (the "查序列号" one-tap flow). */
    private var autoSubmitLookup: Boolean = false

    private data class ScreenState(
        val name: String,
        val values: Map<String, String>,
        val rows: List<List<String>> = emptyList()
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Diagnostic log (viewable/exportable from the menu).
        val logFile = File(getExternalFilesDir(null), "wms-diag.log")
        WmsDiagLog.init(logFile)
        protocol = WmsProtocol(this)
        session = WmsSession(this, protocol)
        buildShell()
        showConnecting()
        protocol.connect()
    }

    override fun onDestroy() {
        protocol.disconnect()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Diagnostic log menu
    // ------------------------------------------------------------------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "查看诊断日志")
        menu.add(0, 2, 0, "导出诊断日志")
        menu.add(0, 3, 0, "清空诊断日志")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> {
                val text = WmsDiagLog.readTail(200)
                AlertDialog.Builder(this)
                    .setTitle("诊断日志（最近 200 行）")
                    .setMessage(text)
                    .setPositiveButton("关闭", null)
                    .show()
            }
            2 -> {
                val f = WmsDiagLog.logFile()
                if (f == null || !f.exists()) {
                    Toast.makeText(this, "暂无日志", Toast.LENGTH_SHORT).show()
                } else {
                    val uri = FileProvider.getUriForFile(
                        this, "${packageName}.fileprovider", f
                    )
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "导出诊断日志"))
                }
            }
            3 -> {
                WmsDiagLog.clear()
                Toast.makeText(this, "日志已清空", Toast.LENGTH_SHORT).show()
            }
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    /** One-line trace for the diagnostic log. */
    private fun diag(line: String) = WmsDiagLog.log(line)

    // ------------------------------------------------------------------
    // Shell layout
    // ------------------------------------------------------------------

    private fun buildShell() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        scroll.addView(content)
        root.addView(scroll)

        errorView = TextView(this).apply {
            setTextColor(0xFFFF4444.toInt())
            textSize = 16f
            setPadding(24, 8, 24, 8)
            visibility = View.GONE
        }
        root.addView(errorView)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(8, 8, 8, 8)
        }
        btnF1 = Button(this).apply {
            text = "F1 提交"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { submitCurrent() }
        }
        btnF2 = Button(this).apply {
            text = "F2 查找"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { lookupFocused() }
        }
        btnF4 = Button(this).apply {
            text = "F4 返回"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onF4() }
        }
        bar.addView(btnF1)
        bar.addView(btnF2)
        bar.addView(btnF4)
        root.addView(bar)
        setContentView(root)
    }

    private fun setBarVisible(visible: Boolean) {
        val v = if (visible) View.VISIBLE else View.GONE
        btnF1.visibility = v
        btnF2.visibility = v
        btnF4.visibility = v
    }

    private fun showError(msg: String?) {
        if (msg.isNullOrEmpty()) {
            errorView.visibility = View.GONE
        } else {
            errorView.text = msg
            errorView.visibility = View.VISIBLE
        }
    }

    private fun showConnecting() {
        setBarVisible(false)
        content.removeAllViews()
        content.addView(TextView(this).apply {
            text = "正在连接 WMS 服务器…"
            textSize = 18f
            gravity = Gravity.CENTER
        })
    }

    // ------------------------------------------------------------------
    // WmsProtocol.Listener
    // ------------------------------------------------------------------

    override fun onReady() {
        runOnUiThread {
            if (session.hasToken()) {
                session.reconnect { ok, err ->
                    runOnUiThread {
                        if (ok) showScreen("M2") else showLogin(err)
                    }
                }
            } else {
                showLogin(null)
            }
        }
    }

    override fun onDisconnected(reason: String?) {
        runOnUiThread {
            showError("连接已断开，正在重连…" + if (!reason.isNullOrEmpty()) "\n$reason" else "")
        }
    }

    // ------------------------------------------------------------------
    // Login
    // ------------------------------------------------------------------

    private fun showLogin(prefillError: String?) {
        setBarVisible(false)
        currentDef = null
        content.removeAllViews()
        content.addView(TextView(this).apply {
            text = "WMS 登录"
            textSize = 22f
            setPadding(0, 16, 0, 24)
        })
        content.addView(TextView(this).apply {
            text = "服务器：wms.pantum.com:443（固定）"
            textSize = 14f
            setPadding(0, 0, 0, 24)
        })
        val userInput = EditText(this).apply {
            hint = "用户名"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(session.userId)
        }
        val passInput = EditText(this).apply {
            hint = "密码"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            transformationMethod = PasswordTransformationMethod.getInstance()
            imeOptions = EditorInfo.IME_ACTION_GO
        }
        val loginBtn = Button(this).apply { text = "登录" }
        val loginError = TextView(this).apply {
            setTextColor(0xFFFF4444.toInt())
            textSize = 16f
            visibility = View.GONE
        }
        if (!prefillError.isNullOrEmpty()) {
            loginError.text = prefillError
            loginError.visibility = View.VISIBLE
        }
        fun doLogin() {
            val user = userInput.text.toString()
            val pass = passInput.text.toString()
            if (user.isBlank() || pass.isBlank()) {
                loginError.text = "请输入用户名和密码"
                loginError.visibility = View.VISIBLE
                return
            }
            loginBtn.isEnabled = false
            loginError.visibility = View.GONE
            session.login(user, pass) { ok, err ->
                runOnUiThread {
                    loginBtn.isEnabled = true
                    if (ok) {
                        showScreen("M2")
                    } else {
                        loginError.text = err ?: "登录失败"
                        loginError.visibility = View.VISIBLE
                    }
                }
            }
        }
        loginBtn.setOnClickListener { doLogin() }
        passInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                doLogin()
                true
            } else false
        }
        content.addView(labeled("用户名", userInput))
        content.addView(labeled("密码", passInput))
        content.addView(loginBtn)
        content.addView(loginError)
        userInput.requestFocus()
    }

    // ------------------------------------------------------------------
    // Screen loading / rendering
    // ------------------------------------------------------------------

    /** Load a screen by name (META01, cached) and render it. */
    private fun showScreen(name: String, rows: List<List<String>> = emptyList()) {
        setBarVisible(false)
        content.removeAllViews()
        content.addView(TextView(this).apply {
            text = "正在加载 $name…"
            textSize = 18f
        })
        session.fetchScreen(name) { def ->
            runOnUiThread {
                if (def == null) {
                    showError("取不到屏 $name，请重试")
                    goBack()
                    return@runOnUiThread
                }
                pendingRows = rows
                renderScreen(def)
            }
        }
    }

    private fun renderScreen(def: ScreenDef) {
        currentDef = def
        fieldInputs.clear()
        focusedField = null
        selectedRow = -1
        selectedItems.clear()
        showError(null)
        content.removeAllViews()
        content.addView(TextView(this).apply {
            text = def.title
            textSize = 22f
            setPadding(0, 8, 0, 16)
        })

        if (def.isMenu) {
            renderMenu(def)
        } else {
            renderForm(def)
        }
        if (def.screenName == "STDPK21" || def.screenName == "STDPK2") {
            renderSerialQueryButton()
        }
        setBarVisible(true)
        updateF2State()
        // The "查序列号" one-tap flow opens the lookup screen pre-filled and
        // submits it once (the framework's LOOKUPSCREEN is XMITONLY).
        if (autoSubmitLookup && def.isLookupScreen) {
            autoSubmitLookup = false
            diag("自动提交查找屏 ${def.screenName}")
            submitCurrent()
        }
    }

    /** Menu screen: every SEND item is a big button; the item name is the target screen. */
    private fun renderMenu(def: ScreenDef) {
        for (field in def.sendFields) {
            val btn = Button(this).apply {
                text = field.label.ifEmpty { field.name }
                textSize = 18f
                setPadding(0, 20, 0, 20)
                setOnClickListener {
                    pushState()
                    showScreen(field.name)
                }
            }
            content.addView(btn)
        }
        if (def.sendFields.isEmpty()) {
            content.addView(TextView(this).apply { text = "（空菜单）" })
        }
    }

    /**
     * Form screen: RECEIVE read-only, DISPLAY read-only, SEND editable, then
     * the result list. A field with visible=0 is NOT rendered but its value
     * is still submitted (report §2.1); editable=0 renders read-only but
     * still submits (report §2.2).
     */
    private fun renderForm(def: ScreenDef) {
        for (field in def.receiveFields) {
            if (!field.isVisible) continue
            val value = fieldValues[field.name] ?: field.value
            content.addView(labeled(field.label, TextView(this).apply {
                text = value
                textSize = 18f
            }))
        }
        for (field in def.displayFields) {
            if (!field.isVisible) continue
            val value = fieldValues[field.name] ?: field.value
            if (value.isNotEmpty()) {
                content.addView(labeled(field.label, TextView(this).apply {
                    text = value
                    textSize = 18f
                }))
            }
        }
        for (field in def.sendFields) {
            if (!field.isVisible) continue
            content.addView(buildSendField(def, field))
        }
        if (pendingRows.isNotEmpty()) renderResultList(def)
    }

    /**
     * Result rows (query / selector screens). The pickable items are the
     * rows' Value1..7 (the key values) with the matching Desc as subtitle
     * (ScreenEngine.selectorItems). In pick mode (SNL01 opened from
     * STDPK21) the list is multi-select with a "填回" button; otherwise it
     * is single-select and F1 submits the chosen row (TODO: the selector
     * submit is unverified — see submitCurrent).
     */
    private fun renderResultList(def: ScreenDef) {
        val items = ScreenEngine.selectorItems(pendingRows)
        content.addView(TextView(this).apply {
            text = "结果（${items.size} 项）"
            textSize = 16f
            setPadding(0, 16, 0, 8)
        })
        val labels = items.map { (v, d) -> if (d.isNotEmpty()) "$v | $d" else v }
        val list = ListView(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                if (pickMode) android.R.layout.simple_list_item_multiple_choice
                else android.R.layout.simple_list_item_single_choice,
                labels
            )
            choiceMode = if (pickMode) ListView.CHOICE_MODE_MULTIPLE
            else ListView.CHOICE_MODE_SINGLE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnItemClickListener { _, _, position, _ ->
                if (pickMode) {
                    if (selectedItems.contains(position)) selectedItems.remove(position)
                    else selectedItems.add(position)
                } else {
                    selectedRow = position
                }
                updateF2State()
            }
        }
        content.addView(list)
        if (def.isSelector) {
            if (pickMode) {
                content.addView(Button(this).apply {
                    text = "填回"
                    textSize = 18f
                    setPadding(0, 20, 0, 20)
                    setOnClickListener { fillBackPicked() }
                })
            } else {
                content.addView(TextView(this).apply {
                    text = "点一行选中，再按 F1 提交。"
                    textSize = 14f
                    setPadding(0, 8, 0, 0)
                })
            }
        }
    }

    /** Fill the picked serials back into the caller's serial field and
     * return to the caller (pick mode only). */
    private fun fillBackPicked() {
        val caller = pickCaller
        val fieldName = pickField
        if (caller == null || fieldName == null) {
            showError("回填目标丢失")
            return
        }
        val items = ScreenEngine.selectorItems(pendingRows)
        val chosen = selectedItems.sorted().mapNotNull { items.getOrNull(it)?.first }
        if (chosen.isEmpty()) {
            Toast.makeText(this, "未选择", Toast.LENGTH_SHORT).show()
            return
        }
        // TODO: multi-serial separator is unverified — comma-joined here;
        // the device test decides whether the server wants one serial per
        // submit instead.
        val joined = chosen.joinToString(",")
        diag("回填 ${chosen.size} 个序列号到 $caller.$fieldName")
        pickMode = false
        pickCaller = null
        pickField = null
        selectedItems.clear()
        popToScreen(caller) { fieldValues[fieldName] = joined }
    }

    /** One SEND field: label + EditText (type 0 label fields are read-only).
     * editable=0 renders read-only but the value is still submitted
     * (report §2.2). upper=true forces upper case; the mask's "?" count is
     * the max length (report §2.3). */
    private fun buildSendField(def: ScreenDef, field: ScreenField): View {
        val label = field.label + if (field.isRequired) " *" else ""
        // Seed the value (def value, or the restored value from back-nav).
        if (!fieldValues.containsKey(field.name)) {
            fieldValues[field.name] = field.value
        }
        if (field.type == 0 || !field.isEditable) {
            // Label / read-only field: shown as text, but its value is
            // still submitted (collectValues falls back to fieldValues).
            return labeled(label, TextView(this).apply {
                text = fieldValues[field.name].orEmpty()
                textSize = 18f
            })
        }
        val edit = EditText(this).apply {
            hint = field.label
            inputType = InputType.TYPE_CLASS_TEXT
            setText(fieldValues[field.name].orEmpty())
            if (field.forceUpper) {
                filters = arrayOf(InputFilter.AllCaps())
            }
            if (field.maxLength > 0) {
                val cur = filters.toList()
                filters = (cur + InputFilter.LengthFilter(field.maxLength)).toTypedArray()
            }
            onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    focusedField = field
                    updateF2State()
                }
            }
            setOnEditorActionListener { _, actionId, event ->
                val enter = actionId == EditorInfo.IME_ACTION_DONE ||
                    actionId == EditorInfo.IME_ACTION_NEXT ||
                    (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER &&
                        event.action == KeyEvent.ACTION_DOWN)
                if (enter) {
                    onFieldEnter(def, field)
                    true
                } else false
            }
            // Scanner Enter key (hardware key event, not IME).
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN) {
                    onFieldEnter(def, field)
                    true
                } else false
            }
        }
        fieldInputs[field.name] = edit
        return labeled(label, edit)
    }

    private fun labeled(label: String, view: View): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 8, 0, 8)
            addView(TextView(this@MainActivity).apply {
                text = label
                textSize = 16f
            })
            addView(view)
        }
    }

    /**
     * Enter pressed in a SEND field.
     * The value must stay in the field; Enter only moves forward. On a
     * multi-field form Enter on any field but the last just goes to the
     * next field — it must never submit the half-filled form (the old
     * code submitted on every Enter, and the plain-ack path then cleared
     * every input, so the typed value vanished on all screens). Only
     * Enter on the last SEND field submits (single-field scan screens:
     * the only field is the last, so scan+Enter still submits). Without
     * AUTOENTER, Enter never submits — F1 does.
     */
    private fun onFieldEnter(def: ScreenDef, field: ScreenField) {
        if (!def.autoEnter) {
            focusNextField(field)
            return
        }
        val sends = def.sendFields
        val isLast = sends.lastOrNull()?.name == field.name
        if (isLast) submitCurrent() else focusNextField(field)
    }

    private fun focusNextField(current: ScreenField) {
        val sends = currentDef?.sendFields ?: return
        val idx = sends.indexOfFirst { it.name == current.name }
        val next = sends.getOrNull(idx + 1)
        if (next != null) {
            fieldInputs[next.name]?.requestFocus()
        }
    }

    private fun updateF2State() {
        val f = focusedField
        btnF2.isEnabled = f != null && f.lkup.isNotBlank()
    }

    // ------------------------------------------------------------------
    // Submit / navigation
    // ------------------------------------------------------------------

    /** Current SEND values: EditText text for editable fields, seeded value otherwise. */
    private fun collectValues(): Map<String, String> {
        val out = HashMap<String, String>()
        val def = currentDef
        if (def != null) {
            for (f in def.sendFields) {
                out[f.name] = fieldInputs[f.name]?.text?.toString()
                    ?: fieldValues[f.name]
                    ?: f.value
            }
        }
        return out
    }

    private fun submitCurrent() {
        val def = currentDef ?: return
        if (def.isMenu) return
        // Selector screen: a row must be chosen.
        // TODO (unverified): the selector submit (STDPK11-1 / SNL01S row pick
        // -> EXEC with the selector value) is not in the log — its process
        // name and parameters are unknown, so F1 only shows a message for
        // now. In pick mode the "填回" button is used instead (no submit).
        if (def.isSelector && pendingRows.isNotEmpty()) {
            if (pickMode) {
                showError("请点选后按「填回」")
                return
            }
            if (selectedRow < 0) {
                showError("请先点一行选中")
                return
            }
            showError("选行提交尚未验证（TODO），暂不可用")
            diag("选择器提交 ${def.screenName} 行 $selectedRow 未实现 (TODO)")
            return
        }
        val values = collectValues()
        // Required check (client-side; the server re-checks).
        val missing = def.sendFields.firstOrNull {
            it.isRequired && values[it.name].isNullOrBlank()
        }
        if (missing != null) {
            showError("请填写：${missing.label}")
            return
        }
        if (def.noXmit) {
            // NOXMIT screen: no EXEC is sent, and the values must stay —
            // the framework never clears them on exit. Route via SENDIF
            // with no reply (only TRUE matches), e.g. STDPK11 ->
            // STDPK11X, STDPK21 -> STDPK21X.
            val target = ScreenEngine.routeOnExit(def) { diag(it) }
            if (target != null) {
                pushState()
                showScreen(target)
            }
            return
        }
        btnF1.isEnabled = false
        session.submitScreen(def, values) { resp ->
            runOnUiThread {
                btnF1.isEnabled = true
                if (resp is WmsResponse.Error && resp.message.contains("NO SESSION")) {
                    session.clearToken()
                    showLogin("会话已失效，请重新登录")
                    return@runOnUiThread
                }
                routeResponse(def, resp)
            }
        }
    }

    /**
     * Route an EXEC reply through the generic engine ([ScreenEngine]).
     * The caller screen (for lookup returns) is the top of the back stack.
     */
    private fun routeResponse(def: ScreenDef, resp: WmsResponse) {
        val callerName = screenStack.lastOrNull()?.name
        // Resolve the caller def (for the lookup return rule) from the
        // stack top, if this screen is a lookup screen.
        if (def.isLookupScreen && callerName != null) {
            session.fetchScreen(callerName) { caller ->
                runOnUiThread { applyRoute(def, resp, caller) }
            }
        } else {
            applyRoute(def, resp, null)
        }
    }

    private fun applyRoute(def: ScreenDef, resp: WmsResponse, caller: ScreenDef?) {
        // Pick mode (SNL01 lookup from STDPK21): no data means "no serials
        // found" — go back to the caller, NOT to the caller's SENDIF target
        // (that target is the caller's own submit flow, e.g. STDPK21X).
        if (pickMode && def.isLookupScreen) {
            val rows = when (resp) {
                is WmsResponse.Data -> resp.rows
                is WmsResponse.Data2 -> resp.rows
                else -> null
            }
            if (rows != null && rows.none { row -> row.any { it.isNotBlank() } }) {
                diag("查序列号无数据 -> 回 ${pickCaller}")
                Toast.makeText(this, "没有查到序列号", Toast.LENGTH_SHORT).show()
                val callerName = pickCaller
                pickMode = false
                pickCaller = null
                pickField = null
                if (callerName != null) popToScreen(callerName) else goBack()
                return
            }
        }
        val callerTaskgroup = caller?.let { fieldValues["taskgroup"] }
        val route = ScreenEngine.routeAfterExec(def, resp, caller, callerTaskgroup) { diag(it) }
        when (route) {
            is ScreenEngine.Route.Stay -> showError(route.message)
            is ScreenEngine.Route.FlowDone -> {
                Toast.makeText(this, "完成", Toast.LENGTH_SHORT).show()
                // The flow ended — clear the back stack so Back on M2 does
                // not walk back into the finished flow.
                screenStack.clear()
                fieldValues.clear()
                showScreen("M2")
            }
            is ScreenEngine.Route.NewDef -> {
                val next = ScreenDefParser.parse(def.screenName, route.defText)
                pushState()
                renderScreen(next)
            }
            is ScreenEngine.Route.Go -> {
                if (route.note.isNotEmpty()) {
                    Toast.makeText(this, route.note, Toast.LENGTH_SHORT).show()
                }
                // Map the reply data to the target's RECEIVE fields only
                // when this screen maps data to it (SETIFRECEIVE /
                // SETRETIFRECEIVE with source RECEIVE); otherwise the
                // target's fields come from the by-name carry.
                // pushState() first: the mapped values are the TARGET's
                // RECEIVE fields and must not overwrite the current
                // screen's saved SEND values in fieldValues.
                session.fetchScreen(route.screen) { targetDef ->
                    runOnUiThread {
                        if (targetDef == null) {
                            showError("取不到屏 ${route.screen}，请重试")
                            return@runOnUiThread
                        }
                        pushState()
                        if (route.rows.isNotEmpty() && !targetDef.isSelector &&
                            def.mapsDataTo(route.screen)
                        ) {
                            val mapped = ScreenEngine.mapRowsToReceive(targetDef, route.rows)
                            fieldValues.putAll(mapped)
                            diag("数据映射到 ${route.screen}: ${mapped.keys.joinToString(",")}")
                        }
                        showScreen(route.screen, route.rows)
                    }
                }
            }
        }
    }

    private fun pushState() {
        val def = currentDef ?: return
        screenStack.addLast(
            ScreenState(def.screenName, collectValues(), pendingRows)
        )
    }

    /** Pop back to the named screen (used by the pick-mode fill-back).
     * [apply] runs after the saved values are restored, so the fill-back
     * value wins over the restored value. */
    private fun popToScreen(name: String, apply: (() -> Unit)? = null) {
        while (screenStack.isNotEmpty() && screenStack.last().name != name) {
            screenStack.removeLast()
        }
        val prev = screenStack.removeLastOrNull()
        if (prev == null) {
            apply?.invoke()
            showScreen(name)
            return
        }
        fieldValues.clear()
        fieldValues.putAll(prev.values)
        apply?.invoke()
        showScreen(prev.name, prev.rows)
    }

    private fun goBack() {
        // Leaving a pick-mode selector abandons the pick.
        if (pickMode && currentDef?.isSelector == true) {
            pickMode = false
            pickCaller = null
            pickField = null
            autoSubmitLookup = false
        }
        val prev = screenStack.removeLastOrNull()
        if (prev == null) {
            // At the top: back to the main menu (or finish on the login).
            if (currentDef?.screenName == "M2") finish() else showScreen("M2")
            return
        }
        fieldValues.clear()
        fieldValues.putAll(prev.values)
        showScreen(prev.name, prev.rows)
    }

    override fun onBackPressed() {
        // The framework's CANCEL target (e.g. STDPK21 -> STDPKESC);
        // otherwise the normal back stack. A CANCEL target equal to the
        // current screen (e.g. STDPKESC -> STDPKESC) means "no cancel" —
        // fall through to the back stack instead of looping.
        val target = currentDef?.cancelTarget
        if (target != null && target != currentDef?.screenName) {
            diag("${currentDef?.screenName} CANCEL -> $target")
            pushState()
            showScreen(target)
        } else {
            goBack()
        }
    }

    // ------------------------------------------------------------------
    // F2 lookup / F4
    // ------------------------------------------------------------------

    /** F4: the screen's KEYSTROKE(F4) target (e.g. STDPK21 -> STDPK2F4),
     * else the normal back stack. */
    private fun onF4() {
        val target = currentDef?.keystrokeTarget("F4")
        if (target != null) {
            diag("${currentDef?.screenName} KEYSTROKE(F4) -> $target")
            pushState()
            showScreen(target)
        } else {
            goBack()
        }
    }

    private fun lookupFocused() {
        val field = focusedField ?: return
        val lkup = field.lkup
        if (lkup.isBlank()) return
        // LKUP is a screen name (may carry a step suffix, e.g. "STDPK11X-1",
        // "RTXRECHECK1-X" — META01 accepts the full string).
        diag("${currentDef?.screenName}.${field.name} F2 -> 查找屏 $lkup")
        pushState()
        showScreen(lkup)
    }

    // ------------------------------------------------------------------
    // Serial query (STDPK21 / STDPK2 "查序列号")
    // ------------------------------------------------------------------

    /** Button shown on the STDPK21 (and STDPK2) screen. */
    private fun renderSerialQueryButton() {
        content.addView(Button(this).apply {
            text = "查序列号"
            textSize = 18f
            setPadding(0, 20, 0, 20)
            setOnClickListener { openSerialQuery() }
        })
    }

    /**
     * Open the framework lookup flow to pick serials: STDPK21 ->
     * SNL01IDLKUP (the lookup screen from the 2026-11-28 log; its EXEC
     * returns OT,00 and its IFRECEIVE routes to SNL01S) -> SNL01S
     * (multi-select in pick mode) -> fill back into the caller's serial
     * field. No direct EXEC bypassing the framework (the old custom
     * "查序列号" direct send is removed, report §10 diff 10).
     */
    private fun openSerialQuery() {
        val def = currentDef ?: return
        val values = collectValues()
        val loc = findValueByHint(def, values, listOf("loc", "库位"))
        val sku = findValueByHint(def, values, listOf("sku", "物料", "货品"))
        if (loc.isNullOrBlank() && sku.isNullOrBlank()) {
            showError("请先输入库位和物料")
            return
        }
        // The serial field to fill back into (name/label heuristic).
        val serialField = def.sendFields.firstOrNull {
            val h = (it.name + it.label).lowercase()
            h.contains("sn") || h.contains("serial") || h.contains("序列号") || h.contains("箱")
        } ?: focusedField
        if (serialField == null) {
            showError("找不到序列号字段")
            return
        }
        diag("查序列号: ${def.screenName} -> SNL01IDLKUP (loc=$loc sku=$sku)")
        pickMode = true
        pickCaller = def.screenName
        pickField = serialField.name
        autoSubmitLookup = true
        pushState()
        showScreen("SNL01IDLKUP")
    }

    /** Find a SEND value by field-name/label hints (e.g. loc/库位, sku/物料). */
    private fun findValueByHint(
        def: ScreenDef,
        values: Map<String, String>,
        hints: List<String>
    ): String? {
        for (f in def.sendFields) {
            val h = (f.name + f.label).lowercase()
            if (hints.any { h.contains(it.lowercase()) }) {
                val v = values[f.name]
                if (!v.isNullOrBlank()) return v
            }
        }
        return null
    }
}
