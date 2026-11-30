package com.example.data.workspace

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.example.data.local.McpToolEntity
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * `fetch_page`: the browser-backed sibling of `read_url` (WorkspaceWeb).
 * Where read_url fetches raw HTML with OkHttp and runs no JavaScript,
 * fetch_page loads the page in a hidden, offscreen WebView — JavaScript
 * enabled, image loading blocked to stay light on RAM — waits for the
 * load plus a short settle, then hands the model the rendered page's
 * readable text (title, final URL after redirects, body text), capped
 * like read_url. For JavaScript-heavy pages that come back sparse from
 * read_url. Read-only: nothing is written anywhere, so the parent loop
 * runs it without the approval sheet, like the other workspace reads.
 *
 * All WebView work happens on the main thread via a Handler, following
 * the JsSandboxExecutor pattern: the WebView is created, driven and
 * destroyed on the main looper while the caller suspends.
 */
object WorkspacePageReader {

    private const val MAX_OUTPUT_CHARS = 12_000
    private const val LOAD_TIMEOUT_MS = 30_000L

    // shortcut: fixed settle after onPageFinished rather than network-idle
    // detection — good enough for typical JS rendering; raise if pages with
    // slow async rendering come back sparse.
    private const val SETTLE_MS = 1_500L

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0.0.0 Mobile Safari/537.36"

    fun buildToolEntity(): McpToolEntity {
        return McpToolEntity(
            id = "${WorkspaceTools.WORKSPACE_SERVER_ID}:${WorkspaceTools.FETCH_PAGE_TOOL_NAME}",
            serverId = WorkspaceTools.WORKSPACE_SERVER_ID,
            serverName = WorkspaceTools.WORKSPACE_SERVER_NAME,
            toolName = WorkspaceTools.FETCH_PAGE_TOOL_NAME,
            description = "Open one web page in a real browser view (JavaScript runs, so " +
                "JS-heavy pages, web apps and dashboards render) and read its main text. " +
                "Give the full URL. Use this when read_url comes back sparse or a page " +
                "needs JavaScript; prefer read_url for plain documents — it is lighter. " +
                "Returns the page title, the final URL after redirects, and the readable text.",
            inputSchemaJson = """{"type":"object","properties":{"url":{"type":"string","description":"The full http(s) URL to open."}},"required":["url"]}""",
            isReadOnlyHint = true,
            isEnabled = true
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun execute(context: Context, argumentsJson: String): Pair<String, Boolean> {
        val args = runCatching { JSONObject(argumentsJson.ifBlank { "{}" }) }.getOrNull()
            ?: return "Error: arguments were not valid JSON." to false
        val url = args.optString("url").trim()
        if (!url.startsWith("http://", ignoreCase = true) &&
            !url.startsWith("https://", ignoreCase = true)
        ) {
            return "Error: fetch_page needs a full http(s) URL." to false
        }

        val mainHandler = Handler(Looper.getMainLooper())
        var webView: WebView? = null
        val destroyed = AtomicBoolean(false)

        fun destroyWebViewOnMain() {
            if (destroyed.compareAndSet(false, true)) {
                mainHandler.post {
                    runCatching {
                        webView?.apply {
                            stopLoading()
                            loadUrl("about:blank")
                            clearHistory()
                            removeAllViews()
                            destroy()
                        }
                        webView = null
                    }
                }
            }
        }

        val outcome = withTimeoutOrNull(LOAD_TIMEOUT_MS) {
            suspendCancellableCoroutine<Pair<String, Boolean>> { cont ->
                val finished = AtomicBoolean(false)
                fun complete(result: Pair<String, Boolean>) {
                    if (finished.compareAndSet(false, true) && cont.isActive) {
                        cont.resume(result)
                    }
                }
                mainHandler.post {
                    try {
                        val wv = WebView(context.applicationContext)
                        webView = wv
                        wv.settings.apply {
                            javaScriptEnabled = true
                            blockNetworkImage = true
                            allowFileAccess = false
                            allowContentAccess = false
                            domStorageEnabled = true
                            javaScriptCanOpenWindowsAutomatically = false
                            setSupportMultipleWindows(false)
                            userAgentString = USER_AGENT
                        }
                        wv.webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                // Swallow app-link schemes (tel:, intent:, ...) that
                                // have no handler in a headless view; http(s) loads on.
                                val scheme = request?.url?.scheme?.lowercase() ?: return false
                                return scheme != "http" && scheme != "https" && scheme != "about"
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: WebResourceError?
                            ) {
                                if (request?.isForMainFrame == true) {
                                    complete(
                                        "Error: could not load the page: " +
                                            (error?.description?.toString() ?: "network error") + "." to false
                                    )
                                }
                            }

                            override fun onReceivedHttpError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                errorResponse: WebResourceResponse?
                            ) {
                                if (request?.isForMainFrame == true) {
                                    complete(
                                        "Error: the page returned HTTP ${errorResponse?.statusCode ?: 0}." to false
                                    )
                                }
                            }

                            override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                                // First finish wins; the settle lets async JS render
                                // before the text is read.
                                mainHandler.postDelayed({
                                    if (finished.get() || !cont.isActive) return@postDelayed
                                    runCatching {
                                        wv.evaluateJavascript(EXTRACT_SCRIPT) { value ->
                                            complete(decodeResult(value, url))
                                        }
                                    }
                                }, SETTLE_MS)
                            }
                        }
                        wv.loadUrl(url)
                    } catch (t: Throwable) {
                        complete(
                            "Error: could not open the page: ${t.message ?: t.javaClass.simpleName}" to false
                        )
                    }
                }
                cont.invokeOnCancellation { destroyWebViewOnMain() }
            }
        }
        destroyWebViewOnMain()
        return outcome
            ?: ("Error: the page did not finish loading within ${LOAD_TIMEOUT_MS / 1000} seconds." to false)
    }

    private const val EXTRACT_SCRIPT = """
        (function() {
            var bodyText = (document.body && document.body.innerText) ? document.body.innerText : "";
            if (bodyText.length > 60000) bodyText = bodyText.substring(0, 60000);
            return JSON.stringify({
                title: document.title || "",
                url: window.location.href,
                text: bodyText
            });
        })();
    """

    /** Turns the evaluateJavascript result into the (model text, success) pair. */
    private fun decodeResult(rawValue: String?, requestedUrl: String): Pair<String, Boolean> {
        val decoded = rawValue?.let { decodeJsString(it) }.orEmpty()
        val parsed = runCatching { JSONObject(decoded) }.getOrNull()
            ?: return "Error: the page at $requestedUrl could not be read after loading." to false
        val title = parsed.optString("title").trim()
        val finalUrl = parsed.optString("url").trim().ifBlank { requestedUrl }
        val text = parsed.optString("text").trim()
        if (text.isBlank()) {
            return "The page at $finalUrl loaded but returned no readable text." to true
        }
        val capped = if (text.length > MAX_OUTPUT_CHARS) {
            text.substring(0, MAX_OUTPUT_CHARS) +
                "\n[Page text truncated at $MAX_OUTPUT_CHARS characters.]"
        } else {
            text
        }
        val header = buildString {
            if (title.isNotBlank()) appendLine("Title: $title")
            appendLine("URL: $finalUrl")
        }
        return (header + "\n" + capped) to true
    }

    // evaluateJavascript hands back a JSON-quoted string; unwrap it the same
    // way JsSandboxExecutor.decodeEvaluateJavascriptString does.
    private fun decodeJsString(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed == "null") return ""
        return runCatching {
            JSONArray("[$trimmed]").getString(0)
        }.getOrDefault(trimmed.removeSurrounding("\""))
    }
}
