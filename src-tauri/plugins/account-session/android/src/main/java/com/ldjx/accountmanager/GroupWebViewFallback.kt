package com.ldjx.accountmanager

import android.annotation.SuppressLint
import android.app.Activity
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.tauri.annotation.InvokeArg
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSObject
import org.json.JSONObject
import org.json.JSONTokener

@InvokeArg
class GroupWebViewFallbackArgs {
    var providerId: String = ""
    var providerName: String = ""
    var uuid: String = ""
    var alias: String = ""
    var entryUrl: String = ""
    var targetUrl: String = ""
    var allowedHosts: Array<String> = emptyArray()
    var proxyUrl: String? = null
    var timezoneInitScript: String? = null
    var initScript: String = ""
    var preSendScripts: Array<String> = emptyArray()
    var preSendCheckScripts: Array<String> = emptyArray()
    var newChatScript: String? = null
    var newChatUrl: String? = null
    var threadUrlPatterns: Array<String> = emptyArray()
    var hasThreadBinding: Boolean = false
    var sendScript: String = ""
    var pollScript: String = ""
    var keepAliveMaxViews: Int = 2
    var keepAliveIdleReclaimMins: Int = 30
    var isolateSameProxyKeepAlive: Boolean = false
    var proxyGroup: String = ""
    var timeoutMs: Long = 180_000L
    var queueTimeoutMs: Long = 240_000L
}

/**
 * Serialized background WebView transport for group members on Android.
 *
 * Android's WebView proxy override is process-global, so fallback turns must
 * never overlap each other or a visible account page. Each turn reuses the
 * account's MULTI_PROFILE page when possible and parks it again afterwards,
 * respecting the same warm-page cap as normal account browsing. Proxied
 * pages are destroyed instead of parked, matching AccountWebActivity.
 */
internal object GroupWebViewFallback {
    private val handler = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<Job>()
    private var active: Session? = null

    fun isBusy(): Boolean = active != null || queue.isNotEmpty()

    private data class Job(
        val activity: Activity,
        val args: GroupWebViewFallbackArgs,
        val invoke: Invoke,
        val enqueuedAt: Long,
    )

    fun enqueue(activity: Activity, args: GroupWebViewFallbackArgs, invoke: Invoke) {
        handler.post {
            queue.addLast(Job(activity, args, invoke, SystemClock.elapsedRealtime()))
            startNext()
        }
    }

    private fun startNext() {
        if (active != null) return
        while (queue.isNotEmpty()) {
            val job = queue.removeFirst()
            val waited = SystemClock.elapsedRealtime() - job.enqueuedAt
            if (waited > job.args.queueTimeoutMs.coerceIn(10_000L, 600_000L)) {
                resolve(job.invoke, "queue_timeout", error = "等待 WebView 回退超时")
                continue
            }
            val session = Session(job) {
                active = null
                startNext()
            }
            active = session
            session.start()
            return
        }
    }

    private fun resolve(
        invoke: Invoke,
        status: String,
        text: String = "",
        error: String? = null,
        pollJson: String? = null,
        currentUrl: String? = null,
    ) {
        val ret = JSObject().apply {
            put("status", status)
            put("text", text)
            if (!error.isNullOrEmpty()) put("error", error)
            if (!pollJson.isNullOrEmpty()) put("pollJson", pollJson)
            if (!currentUrl.isNullOrEmpty()) put("currentUrl", currentUrl)
        }
        invoke.resolve(ret)
    }

    private class Session(
        private val job: Job,
        private val onFinished: () -> Unit,
    ) {
        private val args = job.args
        private val activity = job.activity
        private val deadline =
            SystemClock.elapsedRealtime() + args.timeoutMs.coerceIn(30_000L, 300_000L)
        private var finished = false
        private var proxyTouched = false
        private var webView: WebView? = null
        private var spec: AndroidAccountSessionSpec? = null
        private var pageWaitGeneration = 0
        private var pageReadyCallback: (() -> Unit)? = null
        private var pageSettleRunnable: Runnable? = null
        private var mainFrameError: String? = null
        private var sendAttempts = 0
        private var pollMisses = 0
        private var lastPollText = ""

        private val timeoutRunnable = Runnable {
            finish("timeout", error = "等待 WebView 回复超时", destroyView = true)
        }

        fun start() {
            handler.postDelayed(timeoutRunnable, (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
            if (AccountSessionCoordinator.currentActiveSpec() != null) {
                finish("error", error = "账号页面正在打开，无法同时使用 WebView 回退", destroyView = true)
                return
            }
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                finish("error", error = "系统 WebView 不支持 MULTI_PROFILE", destroyView = true)
                return
            }
            val sessionSpec = AndroidAccountSessionSpec(
                providerId = args.providerId,
                providerName = args.providerName,
                uuid = args.uuid,
                alias = args.alias,
                autoAlias = false,
                entryUrl = args.entryUrl,
                allowedHosts = args.allowedHosts.toList(),
                proxyUrl = args.proxyUrl,
                switchSeq = 0L,
                viewInstanceId = 0L,
                isColdStart = false,
                keepAliveMaxViews = args.keepAliveMaxViews,
                keepAliveIdleReclaimMins = args.keepAliveIdleReclaimMins,
                isolateSameProxyKeepAlive = args.isolateSameProxyKeepAlive,
                proxyGroup = args.proxyGroup,
            )
            spec = sessionSpec
            RecentAccountPages.configure(sessionSpec)
            if (!args.proxyUrl.isNullOrBlank()) {
                // A parked page was loaded without this account's proxy (or
                // under another one); never reuse it for a proxied turn.
                RecentAccountPages.discardAll()
            }
            applyProxy { prepareView(sessionSpec) }
        }

        private fun remainingMs(): Long = deadline - SystemClock.elapsedRealtime()

        private fun isSupportedProxyRule(rule: String): Boolean {
            if (rule.isEmpty() || rule.any { it.isWhitespace() } || rule.contains('@')) return false
            val lower = rule.lowercase()
            return lower.startsWith("http://") ||
                lower.startsWith("https://") ||
                lower.startsWith("socks://") ||
                lower.startsWith("socks4://") ||
                lower.startsWith("socks5://")
        }

        private fun applyProxy(onReady: () -> Unit) {
            val cleaned = args.proxyUrl?.trim()?.trimEnd('/').orEmpty()
            val supported = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
            if (cleaned.isEmpty() && !supported) {
                onReady()
                return
            }
            val executor = java.util.concurrent.Executor { r -> handler.post(r) }
            proxyTouched = true
            try {
                if (cleaned.isEmpty()) {
                    ProxyController.getInstance().clearProxyOverride(executor) {
                        if (!finished) onReady()
                    }
                } else {
                    check(supported && isSupportedProxyRule(cleaned)) {
                        "Android WebView 无法应用账号代理"
                    }
                    val cfg = ProxyConfig.Builder()
                        .addProxyRule(cleaned)
                        .addBypassRule("localhost")
                        .addBypassRule("127.0.0.1")
                        .addBypassRule("[::1]")
                        .addBypassRule("tauri.localhost")
                        .addBypassRule("*.localhost")
                        .build()
                    ProxyController.getInstance().setProxyOverride(cfg, executor) {
                        if (!finished) onReady()
                    }
                }
            } catch (t: Throwable) {
                finish(
                    "error",
                    error = t.message ?: "Android WebView 无法应用账号代理",
                    destroyView = true,
                )
            }
        }

        private fun clearProxy() {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return
            try {
                ProxyController.getInstance().clearProxyOverride({ it.run() }, {})
            } catch (_: Throwable) {
            }
        }

        @SuppressLint("SetJavaScriptEnabled")
        private fun prepareView(sessionSpec: AndroidAccountSessionSpec) {
            if (finished) return
            try {
                val cached = if (args.proxyUrl.isNullOrBlank()) {
                    RecentAccountPages.take(activity, sessionSpec)
                } else {
                    null
                }
                val view = cached ?: run {
                    RecentAccountPages.makeRoomForBackgroundView()
                    WebView(MutableContextWrapper(activity.applicationContext)).also {
                        WebViewCompat.setProfile(it, sessionSpec.uuid)
                    }
                }
                webView = view
                if (WebViewCompat.getProfile(view).name != sessionSpec.uuid) {
                    finish("error", error = "Android WebView Profile 核对不匹配，已阻止加载", destroyView = true)
                    return
                }
                (view.context as? MutableContextWrapper)?.baseContext = activity.applicationContext
                view.visibility = View.INVISIBLE
                view.isFocusable = false
                view.isFocusableInTouchMode = false
                configureSettings(view, fresh = cached == null)
                installClients(view, sessionSpec)
                layoutView(view)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    view.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                }
                view.onResume()
                navigateIfNeeded(view, cached != null)
            } catch (t: Throwable) {
                finish(
                    "error",
                    error = "打开 WebView 回退页面失败: ${t.message ?: t.javaClass.simpleName}",
                    destroyView = true,
                )
            }
        }

        private fun configureSettings(view: WebView, fresh: Boolean) {
            runCatching {
                val cm = WebViewCompat.getProfile(view).cookieManager
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(view, true)
            }
            if (!fresh) return
            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
                allowFileAccess = false
                allowContentAccess = false
                mediaPlaybackRequiresUserGesture = false
                useWideViewPort = true
                loadWithOverviewMode = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                val cleanUa = userAgentString
                    .replace("; wv)", ")")
                    .replace(Regex("""Version/\d+(?:\.\d+)*\s+"""), "")
                if (cleanUa != userAgentString) userAgentString = cleanUa
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                val scripts = listOfNotNull(args.timezoneInitScript, args.initScript)
                    .filter { it.isNotBlank() }
                for (script in scripts) {
                    runCatching {
                        WebViewCompat.addDocumentStartJavaScript(view, script, setOf("*"))
                    }
                }
            }
        }

        private fun layoutView(view: WebView) {
            val metrics = activity.resources.displayMetrics
            val width = metrics.widthPixels.coerceAtLeast(720)
            val height = metrics.heightPixels.coerceAtLeast(1080)
            view.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, width, height)
        }

        private fun installClients(view: WebView, sessionSpec: AndroidAccountSessionSpec) {
            view.webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    runCatching { request.deny() }
                }
            }
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    val uri = request.url
                    val scheme = uri?.scheme?.lowercase().orEmpty()
                    if (scheme in setOf("about", "blob", "data")) return false
                    if (!request.isForMainFrame) return false
                    return !AccountSessionCoordinator.hostMatchesAllowed(uri, sessionSpec.allowedHosts)
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    mainFrameError = null
                    pageSettleRunnable?.let { handler.removeCallbacks(it) }
                    pageSettleRunnable = null
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    val uri = url?.let(Uri::parse)
                    if (!AccountSessionCoordinator.hostMatchesAllowed(uri, sessionSpec.allowedHosts)) {
                        return
                    }
                    val callback = pageReadyCallback ?: return
                    pageSettleRunnable?.let { handler.removeCallbacks(it) }
                    val generation = pageWaitGeneration
                    val settle = Runnable {
                        if (finished || generation != pageWaitGeneration) return@Runnable
                        pageReadyCallback = null
                        pageSettleRunnable = null
                        callback()
                    }
                    pageSettleRunnable = settle
                    handler.postDelayed(settle, 700L)
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError,
                ) {
                    if (request.isForMainFrame) {
                        mainFrameError = error.description?.toString()
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    errorResponse: WebResourceResponse,
                ) {
                    if (request.isForMainFrame && errorResponse.statusCode >= 400) {
                        mainFrameError = "HTTP ${errorResponse.statusCode}"
                    }
                }

                override fun onRenderProcessGone(
                    view: WebView,
                    detail: RenderProcessGoneDetail,
                ): Boolean {
                    finish("error", error = "账号页面已被系统回收，请重试", destroyView = true)
                    return true
                }
            }
        }

        private fun normalizeUrl(raw: String?): String {
            val uri = raw?.let(Uri::parse) ?: return ""
            val scheme = uri.scheme?.lowercase().orEmpty()
            val host = uri.host?.lowercase().orEmpty()
            val path = uri.path.orEmpty().trimEnd('/')
            val query = uri.query?.takeIf { it.isNotEmpty() }?.let { "?$it" }.orEmpty()
            return "$scheme://$host$path$query"
        }

        private fun waitForPage(onReady: () -> Unit) {
            pageWaitGeneration += 1
            val generation = pageWaitGeneration
            pageReadyCallback = onReady
            handler.postDelayed({
                if (finished || generation != pageWaitGeneration || pageReadyCallback == null) {
                    return@postDelayed
                }
                pageReadyCallback = null
                val detail = mainFrameError?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
                finish("error", error = "成员页面加载超时$detail", destroyView = true)
            }, minOf(45_000L, remainingMs()).coerceAtLeast(1L))
        }

        private fun loadAndWait(view: WebView, url: String, onReady: () -> Unit) {
            waitForPage(onReady)
            view.loadUrl(url)
        }

        private fun navigateIfNeeded(view: WebView, wasCached: Boolean) {
            val current = view.url
            val currentUri = current?.let(Uri::parse)
            val currentAllowed = wasCached && current != null &&
                AccountSessionCoordinator.hostMatchesAllowed(currentUri, args.allowedHosts.toList())
            if (!currentAllowed) {
                loadAndWait(view, args.targetUrl.ifBlank { args.entryUrl }) { afterPageReady() }
                return
            }
            if (args.hasThreadBinding &&
                normalizeUrl(current) != normalizeUrl(args.targetUrl)
            ) {
                loadAndWait(view, args.targetUrl) { afterPageReady() }
                return
            }
            val onExistingThread = !args.hasThreadBinding &&
                args.threadUrlPatterns.any { it.isNotEmpty() && current?.contains(it) == true }
            if (!onExistingThread) {
                afterPageReady()
                return
            }
            val newChatScript = args.newChatScript?.takeIf { it.isNotBlank() }
            if (newChatScript != null) {
                evalJson(view, newChatScript) { result ->
                    if (finished) return@evalJson
                    if (result?.optBoolean("clicked") == true) {
                        handler.postDelayed({ if (!finished) afterPageReady() }, 900L)
                    } else {
                        loadNewChatUrlOrProceed(view)
                    }
                }
            } else {
                loadNewChatUrlOrProceed(view)
            }
        }

        private fun loadNewChatUrlOrProceed(view: WebView) {
            val newUrl = args.newChatUrl?.takeIf { it.isNotBlank() }
            if (newUrl != null && normalizeUrl(view.url) != normalizeUrl(newUrl)) {
                loadAndWait(view, newUrl) { afterPageReady() }
            } else {
                afterPageReady()
            }
        }

        private fun afterPageReady() {
            val view = webView ?: return
            if (finished) return
            val scripts = listOfNotNull(args.timezoneInitScript, args.initScript)
                .filter { it.isNotBlank() }
            evalScriptsSequentially(view, scripts, 0) {
                runPreSendScripts(view, 0)
            }
        }

        private fun evalScriptsSequentially(
            view: WebView,
            scripts: List<String>,
            index: Int,
            onDone: () -> Unit,
        ) {
            if (finished) return
            if (index >= scripts.size) {
                onDone()
                return
            }
            view.evaluateJavascript(scripts[index]) {
                evalScriptsSequentially(view, scripts, index + 1, onDone)
            }
        }

        private fun runPreSendScripts(view: WebView, index: Int) {
            if (finished) return
            if (index >= args.preSendScripts.size) {
                attemptSend(view)
                return
            }
            evalJson(view, args.preSendScripts[index]) { result ->
                if (finished) return@evalJson
                if (result?.optBoolean("dispatched") != true) {
                    finish(
                        "attach_failed",
                        error = result?.optString("error")?.takeIf { it.isNotBlank() }
                            ?: "无法在账号页面附加文件",
                        destroyView = false,
                    )
                    return@evalJson
                }
                val check = args.preSendCheckScripts.getOrNull(index)?.takeIf { it.isNotBlank() }
                if (check == null) {
                    runPreSendScripts(view, index + 1)
                } else {
                    checkAttached(view, check, 0) { ready ->
                        if (ready) {
                            runPreSendScripts(view, index + 1)
                        } else {
                            finish(
                                "attach_failed",
                                error = "账号页面附件未能确认上传完成",
                                destroyView = false,
                            )
                        }
                    }
                }
            }
        }

        private fun checkAttached(
            view: WebView,
            checkScript: String,
            attempt: Int,
            onDone: (Boolean) -> Unit,
        ) {
            if (finished) return
            handler.postDelayed({
                if (finished) return@postDelayed
                evalJson(view, checkScript) { result ->
                    if (finished) return@evalJson
                    when {
                        result?.optBoolean("ready") == true -> onDone(true)
                        attempt >= 10 -> onDone(false)
                        else -> checkAttached(view, checkScript, attempt + 1, onDone)
                    }
                }
            }, 450L)
        }

        private fun attemptSend(view: WebView) {
            if (finished) return
            sendAttempts += 1
            evalJson(view, args.sendScript) { result ->
                if (finished) return@evalJson
                if (result == null) {
                    if (sendAttempts >= 6) {
                        finish("error", error = "无法向该账号页面注入消息脚本", destroyView = true)
                    } else {
                        handler.postDelayed({ attemptSend(view) }, 600L)
                    }
                    return@evalJson
                }
                if (result.optBoolean("ok")) {
                    handler.postDelayed({ poll(view) }, 450L)
                    return@evalJson
                }
                val status = result.optString("status", "error")
                if (status == "no_composer" && sendAttempts < 24 && remainingMs() > 5_000L) {
                    handler.postDelayed({ attemptSend(view) }, 500L)
                    return@evalJson
                }
                finish(
                    status,
                    error = result.optString("error").takeIf { it.isNotBlank() }
                        ?: "向该账号发送消息失败",
                    destroyView = status == "page_error",
                )
            }
        }

        private fun poll(view: WebView) {
            if (finished) return
            if (remainingMs() <= 0L) {
                finish("timeout", error = "等待 WebView 回复超时", destroyView = true)
                return
            }
            evalJson(view, args.pollScript) { result ->
                if (finished) return@evalJson
                if (result == null) {
                    pollMisses += 1
                    if (pollMisses >= 6) {
                        finish("error", error = "页面视图已关闭或刷新，连接中断", destroyView = true)
                    } else {
                        handler.postDelayed({ poll(view) }, 450L)
                    }
                    return@evalJson
                }
                pollMisses = 0
                val state = result.optString("state", "streaming")
                val text = result.optString("text").trim()
                if (text.isNotEmpty() && result.optBoolean("transient") != true) {
                    lastPollText = text
                }
                when (state) {
                    "done" -> finish(
                        "done",
                        text = text.ifEmpty { lastPollText },
                        pollJson = result.toString(),
                        destroyView = false,
                    )
                    "waiting_approval" -> finish(
                        "waiting_approval",
                        text = text.ifEmpty { lastPollText },
                        error = result.optJSONObject("approval")?.optString("summary")
                            ?.takeIf { it.isNotBlank() }
                            ?: "页面需要授权或输入确认信息以继续",
                        pollJson = result.toString(),
                        destroyView = false,
                    )
                    "needs_auth", "logged_out" -> finish(
                        state,
                        text = text.ifEmpty { lastPollText },
                        error = result.optString("error").takeIf { it.isNotBlank() }
                            ?: "检测到授权确认弹窗，请前往该账号页面点击允许",
                        pollJson = result.toString(),
                        destroyView = false,
                    )
                    "error", "stalled_retry" -> finish(
                        "error",
                        text = text.ifEmpty { lastPollText },
                        error = result.optString("error").takeIf { it.isNotBlank() }
                            ?: if (state == "stalled_retry") {
                                "发送后页面仍在发送中未发出，请切换至该账号页面检查网络后重试"
                            } else {
                                "生成回复失败"
                            },
                        pollJson = result.toString(),
                        destroyView = false,
                    )
                    else -> handler.postDelayed({ poll(view) }, 450L)
                }
            }
        }

        private fun evalJson(view: WebView, script: String, onResult: (JSONObject?) -> Unit) {
            try {
                view.evaluateJavascript(script) { raw ->
                    if (finished) return@evaluateJavascript
                    onResult(parseEvalJson(raw))
                }
            } catch (_: Throwable) {
                onResult(null)
            }
        }

        private fun parseEvalJson(raw: String?): JSONObject? {
            if (raw.isNullOrBlank() || raw == "null") return null
            return try {
                when (val decoded = JSONTokener(raw).nextValue()) {
                    is JSONObject -> decoded
                    is String -> JSONObject(decoded)
                    else -> null
                }
            } catch (_: Throwable) {
                null
            }
        }

        private fun finish(
            status: String,
            text: String = "",
            error: String? = null,
            pollJson: String? = null,
            destroyView: Boolean,
        ) {
            if (finished) return
            finished = true
            handler.removeCallbacks(timeoutRunnable)
            pageSettleRunnable?.let { handler.removeCallbacks(it) }
            pageReadyCallback = null
            val view = webView
            val sessionSpec = spec
            val currentUrl = view?.url
            webView = null
            if (proxyTouched) clearProxy()
            if (view != null) {
                view.stopLoading()
                view.webChromeClient = null
                view.setDownloadListener(null)
                if (!destroyView && sessionSpec != null && args.proxyUrl.isNullOrBlank()) {
                    view.visibility = View.INVISIBLE
                    view.clearFocus()
                    RecentAccountPages.park(view, sessionSpec)
                } else {
                    view.destroy()
                }
            }
            resolve(job.invoke, status, text, error, pollJson, currentUrl)
            onFinished()
        }
    }
}
