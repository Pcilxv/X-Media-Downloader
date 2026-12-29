package cn.xinyu.xmedia.core

import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Loads only the selected post in a temporary WebView; no cookies or login fields leave the WebView. */
object WebTweetCapture {
    suspend fun capture(context: Context, postId: String): String = captureInternal(context, postId, null)

    internal suspend fun captureInternal(context: Context, postId: String, syntheticJson: String?): String {
        require(postId.matches(Regex("\\d+"))) { "帖子编号无效。" }
        return try {
            withTimeout(18_000) {
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine { continuation ->
                        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) ||
                            !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                            continuation.resumeWithException(IllegalStateException("手机网页组件不支持备用解析，请更新 Android System WebView。"))
                            return@suspendCancellableCoroutine
                        }
                        // This view only reads the requested page. It owns no Activity or window.
                        val view = WebView(context.applicationContext)
                        var cleaned = false
                        fun cleanup() {
                            if (cleaned) return
                            cleaned = true
                            view.stopLoading(); view.destroy()
                        }
                        fun fail(error: Exception) {
                            if (!continuation.isActive) return
                            cleanup(); continuation.resumeWithException(error)
                        }
                        try {
                            view.settings.javaScriptEnabled = true
                            view.settings.domStorageEnabled = true
                            view.settings.allowFileAccess = false
                            view.settings.allowContentAccess = false
                            view.settings.blockNetworkImage = true
                            view.settings.mediaPlaybackRequiresUserGesture = true
                            view.setBackgroundColor(Color.TRANSPARENT)
                            view.alpha = 0f; view.translationX = -10000f
                            view.isFocusable = false; view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                            val origins = setOf("https://x.com", "https://twitter.com")
                            WebViewCompat.addWebMessageListener(view, "XMediaResult", origins) { _, message, origin, isMainFrame, _ ->
                                if (!continuation.isActive || !isMainFrame || origin.scheme != "https" || origin.host !in setOf("x.com", "twitter.com")) return@addWebMessageListener
                                val value = message.data ?: return@addWebMessageListener
                                when (value) {
                                    "login" -> return@addWebMessageListener fail(LoginRequired("X 登录已失效，请登录后继续。"))
                                    "limited" -> return@addWebMessageListener fail(IllegalStateException("X 请求过于频繁，请稍后重试。"))
                                    "unavailable" -> return@addWebMessageListener fail(IllegalStateException("帖子不存在或当前账号无权查看。"))
                                    "no_media" -> return@addWebMessageListener fail(IllegalStateException("这个帖子没有可下载的媒体。"))
                                }
                                if (value.length > 2_000_000 || !value.contains("\"rest_id\":\"$postId\"")) return@addWebMessageListener
                                cleanup(); continuation.resume(value)
                            }
                            WebViewCompat.addDocumentStartJavaScript(view, captureScript(postId), origins)
                            view.webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                    val host = request.url.host?.lowercase().orEmpty()
                                    return request.url.scheme != "https" || host !in setOf("x.com", "twitter.com", "www.x.com", "www.twitter.com")
                                }
                                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                                    if (syntheticJson == null && url != null && Uri.parse(url).path?.startsWith("/i/flow/login") == true) {
                                        fail(LoginRequired("X 登录已失效，请重新登录后再试。"))
                                    }
                                }
                                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                                    if (!request.isForMainFrame) return
                                    fail(when (response.statusCode) {
                                        401 -> LoginRequired("X 登录已失效，请登录后继续。")
                                        403 -> IllegalStateException("X 暂时拒绝访问，请在账户页确认登录或验证。")
                                        404 -> IllegalStateException("帖子不存在，或当前账号无权查看。")
                                        429 -> IllegalStateException("X 请求过于频繁，请稍后重试。")
                                        else -> IllegalStateException("X 网页暂时不可用（HTTP ${response.statusCode}）。")
                                    })
                                }
                                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                                    fail(IllegalStateException("手机网页组件已退出，请重试。"))
                                    return true
                                }
                                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                    if (request.isForMainFrame) fail(IllegalStateException("无法打开 X 帖子，请检查手机网络。"))
                                }
                                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                                    if (syntheticJson != null && request.url.path?.contains("/i/api/graphql/") == true) {
                                        return WebResourceResponse("application/json", "UTF-8", ByteArrayInputStream(syntheticJson.toByteArray()))
                                    }
                                    return null
                                }
                            }
                            view.layout(0, 0, 360, 740)
                            continuation.invokeOnCancellation { Handler(Looper.getMainLooper()).post { cleanup() } }
                            if (syntheticJson == null) view.loadUrl("https://x.com/i/web/status/$postId")
                            else view.loadDataWithBaseURL("https://x.com/", "<html><script>fetch('/i/api/graphql/test/TweetDetail?focalTweetId=$postId');</script></html>", "text/html", "UTF-8", null)
                        } catch (error: Exception) { fail(IllegalStateException("启动 X 网页解析失败。", error)) }
                    }
                }
            }
        } catch (_: TimeoutCancellationException) {
            throw IllegalStateException("读取 X 帖子超时，请检查网络或在账户页确认登录后重试。")
        }
    }

    internal fun captureScript(id: String): String = """
        (() => {
          if (window !== window.top) return;
          const target = '$id';
          let sent = false;
          const send = value => { if (!sent) { sent = true; window.XMediaResult.postMessage(value); } };
          const matches = u => {
            try { const x = new URL(u, location.href); return (x.hostname === 'x.com' || x.hostname === 'twitter.com' || x.hostname === 'api.x.com') && x.pathname.includes('/graphql/'); }
            catch (_) { return false; }
          };
          const emit = text => {
            if (typeof text !== 'string' || !text.includes(target)) return;
            try {
              const stack = [JSON.parse(text)]; let seen = 0;
              while (stack.length && seen++ < 50000) {
                const v = stack.pop(); if (!v || typeof v !== 'object') continue;
                if (String(v.rest_id || '') === target) {
                  const tweet = v.result?.tweet || v.result || v;
                  if (tweet.__typename === 'TweetUnavailable' || tweet.__typename === 'TweetTombstone') {
                    send('unavailable'); return;
                  }
                  if (String(tweet.rest_id || '') === target && (tweet.media_entities2?.length ||
                    tweet.legacy?.extended_entities?.media?.length || tweet.quoted_status_result ||
                    tweet.quoted_status_results || tweet.legacy?.retweeted_status_result || tweet.retweeted_status_result)) {
                    send(JSON.stringify({data:{items:[tweet]}})); return;
                  }
                  if (tweet.details && Array.isArray(tweet.media_entities2) && !tweet.media_entities2.length) {
                    send('no_media'); return;
                  }
                }
                for (const child of Object.values(v)) if (child && typeof child === 'object') stack.push(child);
              }
            } catch (_) {}
          };
          const inspect = node => {
            if (sent || !node) return;
            if (node.nodeType === 3) node = node.parentElement;
            if (node?.matches?.('script[data-graphql-request-stream],script[type="application/json"]')) emit(node.textContent);
            node?.querySelectorAll?.('script[data-graphql-request-stream],script[type="application/json"]').forEach(s => emit(s.textContent));
          };
          const watch = new MutationObserver(changes => {
            if (sent) return watch.disconnect();
            for (const c of changes) for (const n of c.addedNodes) inspect(n);
          });
          watch.observe(document, {subtree:true, childList:true});
          document.addEventListener('DOMContentLoaded', () => inspect(document), {once:true});
          const status = (u,code) => {
            if (!String(u).includes(target)) return;
            if (code === 401) send('login');
            if (code === 429) send('limited');
          };
          const originalFetch = window.fetch;
          window.fetch = function(...args) {
            return originalFetch.apply(this, args).then(response => {
              if (!sent && matches(response.url)) {
                status(response.url,response.status);
                if (response.ok) response.clone().text().then(emit).catch(() => {});
              }
              return response;
            });
          };
          const originalOpen = XMLHttpRequest.prototype.open;
          const originalSend = XMLHttpRequest.prototype.send;
          XMLHttpRequest.prototype.open = function(method, url, ...rest) { this.__xmediaUrl = String(url); return originalOpen.call(this, method, url, ...rest); };
          XMLHttpRequest.prototype.send = function(...args) {
            if (!sent && matches(this.__xmediaUrl)) this.addEventListener('load', () => {
              status(this.__xmediaUrl,this.status);
              if (this.responseType === 'json') emit(JSON.stringify(this.response));
              else if (!this.responseType || this.responseType === 'text') emit(this.responseText);
            });
            return originalSend.apply(this, args);
          };
        })();
    """.trimIndent()
}
