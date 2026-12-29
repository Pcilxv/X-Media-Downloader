package cn.xinyu.xmedia.core

import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit

class LoginRequired(message: String = "请先登录 X，然后继续下载。") : Exception(message)

/** Read the selected post itself. No script crawl, unrelated profile, or pinned GraphQL query ID. */
class XResolver(
    private val client: OkHttpClient = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(6, TimeUnit.SECONDS).readTimeout(9, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS).build(),
    private val session: () -> String = { CookieManager.getInstance().getCookie("https://x.com").orEmpty() },
) {
    suspend fun resolve(shared: String, webCapture: suspend (String) -> String): ResolvedPost = withContext(Dispatchers.IO) {
        val normalized = PostLinks.postUrl(shared)
        val url = if (URI(normalized).host == "t.co") {
            val jump = get(normalized, null)
            if (jump.code !in 300..399 || jump.location == null) error("X 短链接未返回有效跳转。")
            PostLinks.postUrl(URI(normalized).resolve(jump.location).toString())
        } else normalized
        val postId = PostLinks.postId(url)
        val cookie = session()
        if (!XSession.isSignedIn(cookie)) throw LoginRequired()
        val direct = try {
            withTimeoutOrNull(12_000) { readPage(url, postId, cookie) }
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            null // The X page may still work with the phone's WebView network stack.
        }
        direct ?: PostParser.parse(webCapture(postId), postId)
    }

    private suspend fun readPage(link: String, postId: String, cookie: String): ResolvedPost? {
        var url = link
        repeat(3) {
            val response = get(url, cookie)
            when (response.code) {
                200 -> return PostParser.fromPage(response.body, postId)
                301, 302, 303, 307, 308 -> {
                    val location = response.location ?: return null
                    val next = URI(url).resolve(location)
                    if (next.host == "x.com" && (next.path.startsWith("/i/flow/login") || next.path == "/login")) {
                        throw LoginRequired("X 要求重新登录，请登录后继续。")
                    }
                    if (!next.scheme.equals("https", true) || next.host !in setOf("x.com", "www.x.com", "twitter.com", "www.twitter.com")) return null
                    val target = try { PostLinks.postUrl(next.toString()) } catch (_: IllegalArgumentException) { return null }
                    require(PostLinks.postId(target) == postId) { "X 返回了另一个帖子的地址，已停止下载。" }
                    if (url == target) return null
                    url = target
                }
                401 -> throw LoginRequired("X 登录已失效，请登录后继续。")
                429 -> error("X 请求过于频繁，请稍后重试。")
                else -> return null
            }
        }
        return null
    }

    private data class Page(val code: Int, val location: String?, val body: String)

    private suspend fun get(url: String, cookie: String?): Page {
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).header("Accept", "text/html")
            .apply {
                if (cookie != null) {
                    check(URI(url).host == "x.com" && url.startsWith("https://x.com/"))
                    header("Cookie", cookie)
                }
            }.build()
        return client.newCall(request).readCancellable { response ->
            val content = if (response.code == 200 && cookie != null) response.peekBody(4L * 1024 * 1024).string() else ""
            Page(response.code, response.header("Location"), content)
        }
    }

    /** Called only for a selected item. A failed playlist cannot block the other items in the post. */
    suspend fun selectVariant(item: MediaItem): Variant {
        val masters = item.variants.filter { it.isHls && it.hlsManifest == null }.distinctBy { it.url }
        if (item.kind != MediaKind.VIDEO || masters.isEmpty()) return VariantPicker.best(item.variants)
        val candidates = item.variants.filterNot { it.isHls && it.hlsManifest == null }.toMutableList()
        var incomplete = false
        for (master in masters) {
            require(PostLinks.safeCdn(master.url)) { "媒体地址无效。" }
            val request = Request.Builder().url(master.url).header("User-Agent", USER_AGENT).build()
            val expanded = try {
                withTimeoutOrNull(5_000) {
                    client.newCall(request).readCancellable { response ->
                        if (!response.isSuccessful) return@readCancellable null
                        val text = response.peekBody(512 * 1024L).string()
                        if (!text.trimStart().startsWith("#EXTM3U")) return@readCancellable null
                        HlsVariants.expand(master, text)
                    }
                }
            } catch (_: IOException) { currentCoroutineContext().ensureActive(); null }
            catch (_: java.net.URISyntaxException) { null }
            if (expanded == null) incomplete = true else candidates.addAll(expanded)
        }
        if (candidates.isEmpty()) error("高清视频清单暂时无法读取，也没有可用的直连视频。请稍后重试。")
        val best = VariantPicker.best(candidates)
        return if (incomplete) best.copy(uncertain = true) else best
    }

    companion object {
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Mobile Safari/537.36"
    }
}
