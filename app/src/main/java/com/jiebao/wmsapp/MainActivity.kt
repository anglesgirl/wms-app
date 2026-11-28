package com.jiebao.wmsapp

import android.app.Activity
import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * WMS 数据收集版（data-collect 分支）。
 *
 * 与 main 分支的 WebView 壳相同：13 个 Infor 客户端文件打包在 assets 里，
 * 页面以 BASE_URL 为基准加载，WebSocket 与登录全走捆绑的 JS。
 * 唯一差别：注入一个 WebSocket 包装器，把每一条 WS 收发消息（带时间戳）
 * 写进日志文件，供重做原生版时分析。日志不含密码明文以外的任何过滤——
 * 登录 EXEC 里含密码，分析后请勿外传原文件。
 *
 * 日志文件：getExternalFilesDir(null)/wms-ws.log（应用专属外部目录，无需权限）。
 * 走完所有流程后，点菜单「导出日志」分享文件（Telegram/微信/邮件均可），
 * 或直接用文件管理器到该目录取文件。
 *
 * 用法：正常登录、正常操作，把所有菜单/流程都走一遍；做完点「导出日志」发回。
 */
class MainActivity : Activity() {

    companion object {
        /** Live page URL the client was captured from; used as the base URL. */
        const val BASE_URL = "https://wms.pantum.com/wm/sce/mobile-web-client/"

        /** Asset path prefixes served locally instead of fetched live. */
        private val LOCAL_PREFIXES = listOf(
            "https://wms.pantum.com/svc_wm/app/js/mobile-web-client/",
            "https://wms.pantum.com/svc_wm/app/css/mobile-web-client/"
        )

        private const val LOG_FILE_NAME = "wms-ws.log"

        /**
         * 注入到页面 <head> 最前面的 WebSocket 包装器。必须在框架 JS 创建
         * WebSocket 之前运行，所以直接拼进要加载的 HTML，而不是等 onPageFinished
         * 再 evaluateJavascript（那时 WS 可能已经建好）。
         * 包装思路：替换 window.WebSocket 为 LoggingWS，new 出来的仍是真 WS 实例
         * （构造函数返回 ws 对象），只是 send 被包了一层、并多挂了一个 message
         * 监听器；框架用 onmessage 还是 addEventListener 都能抓到。
         */
        private val WS_WRAPPER_JS = """
            <script>
            (function(){
              try {
                var OrigWS = window.WebSocket;
                if (!OrigWS || window.__wmsWsWrapped) return;
                window.__wmsWsWrapped = true;
                function LoggingWS(url, protocols) {
                  var ws = protocols ? new OrigWS(url, protocols) : new OrigWS(url);
                  try { WmsLog.logEvent('WS OPEN ' + url); } catch(e) {}
                  var origSend = ws.send.bind(ws);
                  ws.send = function(data) {
                    try { WmsLog.log('OUT', String(data)); } catch(e) {}
                    return origSend(data);
                  };
                  ws.addEventListener('message', function(ev) {
                    try { WmsLog.log('IN', String(ev.data)); } catch(e) {}
                  });
                  ws.addEventListener('close', function(ev) {
                    try { WmsLog.logEvent('WS CLOSE code=' + ev.code + ' reason=' + ev.reason); } catch(e) {}
                  });
                  ws.addEventListener('error', function() {
                    try { WmsLog.logEvent('WS ERROR ' + url); } catch(e) {}
                  });
                  return ws;
                }
                LoggingWS.prototype = OrigWS.prototype;
                LoggingWS.CONNECTING = OrigWS.CONNECTING;
                LoggingWS.OPEN = OrigWS.OPEN;
                LoggingWS.CLOSING = OrigWS.CLOSING;
                LoggingWS.CLOSED = OrigWS.CLOSED;
                window.WebSocket = LoggingWS;
              } catch(e) {}
            })();
            </script>
        """.trimIndent()
    }

    private lateinit var webView: WebView
    private val logLock = Any()
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.getDefault())

    private fun logFile(): File = File(getExternalFilesDir(null), LOG_FILE_NAME)

    /** 写一行日志。JS bridge 的调用在非 UI 线程，加锁串行写。 */
    private fun appendLog(line: String) {
        synchronized(logLock) {
            try {
                logFile().appendText(line + "\n", Charsets.UTF_8)
            } catch (e: Exception) {
                // 日志写失败不影响业务；静默丢弃。
            }
        }
    }

    private fun stamp(): String = timeFormat.format(Date())

    /** JS bridge：页面里的包装器调这个记日志。方法名短，避免与框架冲突。 */
    private inner class WmsLogBridge {
        @JavascriptInterface
        fun log(direction: String, data: String) {
            appendLog("[${stamp()}] $direction $data")
        }

        @JavascriptInterface
        fun logEvent(text: String) {
            appendLog("[${stamp()}] EVENT $text")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Warehouse use: don't let the screen sleep mid-task.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        appendLog("[${stamp()}] EVENT APP START data-collect 1.0-collect")

        webView = WebView(this)
        setContentView(webView)

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            // The client layout is built for a small PDA screen (240px columns);
            // let the WebView scale it to the ST6750 display.
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            // Page is https-based; file access is not needed.
            allowFileAccess = false
        }

        webView.addJavascriptInterface(WmsLogBridge(), "WmsLog")
        webView.webViewClient = AssetWebViewClient()

        val html = assets.open("inforMetaClient.html").bufferedReader().use { it.readText() }
        // 包装器插到 <head> 之后（没有 <head> 就放最前面），保证在框架 JS 之前执行。
        val injected = injectWrapper(html)
        appendLog("[${stamp()}] EVENT PAGE LOAD $BASE_URL wrapper=${if (injected !== html) "injected" else "MISSING-HEAD"}")
        webView.loadDataWithBaseURL(BASE_URL, injected, "text/html", "UTF-8", null)
    }

    /** 把 WS_WRAPPER_JS 插到 <head> 标签之后；找不到 <head> 则放全文最前面。 */
    private fun injectWrapper(html: String): String {
        val headMatch = Regex("(?i)<head[^>]*>").find(html)
        return if (headMatch != null) {
            html.substring(0, headMatch.range.last + 1) + WS_WRAPPER_JS + html.substring(headMatch.range.last + 1)
        } else {
            WS_WRAPPER_JS + html
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(Menu.NONE, 1, Menu.NONE, "导出日志")
        menu.add(Menu.NONE, 2, Menu.NONE, "清空日志")
        menu.add(Menu.NONE, 3, Menu.NONE, "日志信息")
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            1 -> shareLog()
            2 -> clearLog()
            3 -> showLogInfo()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun shareLog() {
        val file = logFile()
        if (!file.exists() || file.length() == 0L) {
            Toast.makeText(this, "日志还是空的，先操作几步再导出", Toast.LENGTH_LONG).show()
            return
        }
        val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "WMS ws.log ${timeFormat.format(Date())}")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "导出 WMS 日志"))
    }

    private fun clearLog() {
        synchronized(logLock) {
            try {
                if (logFile().exists()) logFile().delete()
            } catch (e: Exception) {
            }
        }
        appendLog("[${stamp()}] EVENT LOG CLEARED")
        Toast.makeText(this, "日志已清空，从现在开始重新记", Toast.LENGTH_SHORT).show()
    }

    private fun showLogInfo() {
        val file = logFile()
        val lines = try {
            if (file.exists()) file.readLines().size else 0
        } catch (e: Exception) {
            0
        }
        val sizeKb = if (file.exists()) file.length() / 1024 else 0
        Toast.makeText(
            this,
            "日志：${file.absolutePath}\n$lines 行，约 ${sizeKb}KB",
            Toast.LENGTH_LONG
        ).show()
    }

    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.destroy()
        }
        super.onDestroy()
    }

    /**
     * Serves the bundled mobile-web-client files from assets; everything else
     * (InforUX libs, config/locales JSON, images, WS) goes to the live server.
     */
    private inner class AssetWebViewClient : WebViewClient() {

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            return serveLocal(request.url.toString())
        }

        @Deprecated("Deprecated in Java")
        override fun shouldInterceptRequest(view: WebView, url: String): WebResourceResponse? {
            return serveLocal(url)
        }

        private fun serveLocal(url: String): WebResourceResponse? {
            val prefix = LOCAL_PREFIXES.firstOrNull { url.startsWith(it) } ?: return null
            // Strip query string (?v=11.0.0000) before taking the filename.
            val path = url.substringBefore('?')
            val fileName = path.substringAfterLast('/')
            if (fileName.isEmpty()) return null
            return try {
                val mime = when {
                    fileName.endsWith(".js") -> "text/javascript"
                    fileName.endsWith(".css") -> "text/css"
                    else -> return null
                }
                WebResourceResponse(mime, "UTF-8", assets.open(fileName))
            } catch (e: Exception) {
                // Asset missing: fall through to the live server.
                null
            }
        }
    }
}
