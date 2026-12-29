package cn.xinyu.xmedia.core

import cn.xinyu.xmedia.download.DownloadPipeline
import cn.xinyu.xmedia.download.DownloadRequest
import cn.xinyu.xmedia.download.TaskState
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

class ResolverFlowTest {
    private val link = "https://x.com/alice/status/123"
    private val variants = """[{"content_type":"application/x-mpegURL","url":"https://video.twimg.com/m/master.m3u8"},
        {"content_type":"video/mp4","url":"https://video.twimg.com/m/364x360/s.mp4","bitrate":832000},
        {"content_type":"video/mp4","url":"https://video.twimg.com/m/728x720/l.mp4","bitrate":2176000}]"""
    private val video = """{"id_str":"42","type":"video","media_url_https":"https://pbs.twimg.com/thumb.jpg","video_info":{"variants":$variants}}"""
    private val gif = """{"id_str":"43","type":"animated_gif","media_url_https":"https://pbs.twimg.com/g.jpg","video_info":{"variants":[{"content_type":"video/mp4","url":"https://video.twimg.com/g.mp4"}]}}"""
    private fun tweet(media: String) = """{"rest_id":"123","details":{"full_text":"the target"},"legacy":{"entities":{"media":[{"expanded_url":"https://x.com/alice/status/123/video/1"}]}},
        "core":{"user_results":{"result":{"core":{"screen_name":"alice"}}}},"media_entities2":[$media]}"""
    private fun page(media: String) = """<html><body><script type="application/json" data-graphql-request-stream>[{"kind":0,"key":"123"}]</script>
        <script type="application/json" data-graphql-request-stream>[{"kind":1,"result":{"value":{"data":{"tweet_result_by_rest_id":{"rest_id":"123","result":${tweet(media)}}}}}}]</script>
        <script type="application/json">[{"rest_id":"999","media_entities2":[$gif]}]</script></body></html>"""
    private val requests = CopyOnWriteArrayList<Request>()
    private fun resolver(reply: (Request) -> Response) = XResolver(
        OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
            requests += chain.request()
            reply(chain.request())
        }.build()
    ) { "auth_token=local-test; ct0=local-test" }

    private fun Request.reply(content: String = "", code: Int = 200, location: String? = null): Response =
        Response.Builder().protocol(Protocol.HTTP_1_1).request(this).message("fixture").code(code)
            .apply { if (location != null) header("Location", location) }.body(content.toResponseBody()).build()

    @Test fun newPageMatchesOnlyTheRequestedPostAndDoesNotFetchAuxiliaryScripts() = runBlocking {
        val subject = resolver { it.reply(page(video)) }
        val post = subject.resolve("分享一段视频 $link/video/1?s=20&t=ignored") { error("no fallback") }
        val item = post.items.single()
        assertEquals(MediaKind.VIDEO, item.kind)
        assertEquals("alice", item.author)
        assertEquals("the target", item.title)
        assertEquals(3, item.variants.size)
        assertEquals(listOf(link), requests.map { it.url.toString() })
        assertNotNull(requests.first().header("Cookie"))
        assertNull(PostParser.fromPage(page(video), "111"))
        assertEquals("42", PostParser.parse(tweet(video), "123").items.single().id)
    }

    @Test fun twoAnimationsKeepBothWithoutTakingAnUnrelatedReply() {
        val post = PostParser.fromPage(page("$gif,${gif.replace("43", "44")}"), "123")!!
        assertEquals(listOf("43", "44"), post.items.map { it.id })
        assertTrue(post.items.all { it.kind == MediaKind.GIF })
    }

    @Test fun redirectsRemainPinnedAndSessionNeverGoesToShortLinksOrMedia() = runBlocking {
        val subject = resolver { request ->
            when (request.url.host) {
                "t.co" -> request.reply(code = 302, location = "https://twitter.com/i/web/status/123")
                "x.com" -> if (request.url.encodedPath.startsWith("/i/")) request.reply(code = 302, location = link)
                    else request.reply(page(video))
                else -> request.reply("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080\nhi.m3u8")
            }
        }
        val selected = subject.selectVariant(subject.resolve("https://t.co/abc") { error("no fallback") }.items.single())
        assertEquals(1920, selected.width)
        assertTrue(selected.isHls)
        assertEquals(listOf("t.co", "x.com", "x.com", "video.twimg.com"), requests.map { it.url.host })
        assertTrue(requests.filter { it.url.host != "x.com" }.all { it.header("Cookie") == null })
        val wrong = resolver { it.reply(code = 302, location = "https://x.com/alice/status/999") }
        assertTrue(runCatching { wrong.resolve(link) { error("no fallback") } }.exceptionOrNull()?.message?.contains("另一个") == true)
    }

    @Test fun loginAndLimitsNeverTriggerASecondRequest() = runBlocking {
        for (status in listOf(401, 429)) {
            val subject = resolver { it.reply(code = status) }
            val error = runCatching { subject.resolve(link) { error("unexpected fallback") } }.exceptionOrNull()
            if (status == 401) assertTrue(error is LoginRequired) else assertTrue(error?.message?.contains("频繁") == true)
        }
        assertEquals(2, requests.size)
    }

    @Test fun oldShellUsesBoundedWebFallbackAndRejectsWrongResult() = runBlocking {
        val subject = resolver { it.reply("<html></html>") }
        val post = subject.resolve(link) { id -> assertEquals("123", id); tweet(video) }
        assertEquals("42", post.items.single().id)
        assertTrue(runCatching { subject.resolve(link) { tweet(video).replace("123", "888") } }.isFailure)
    }

    @Test fun brokenPlaylistRetainsMp4WithExplicitUncertaintyAndFailsWithoutAnAlternative() = runBlocking {
        val subject = resolver { it.reply(code = 503) }
        val item = PostParser.parse(tweet(video), "123").items.single()
        val chosen = subject.selectVariant(item)
        assertFalse(chosen.isHls)
        assertEquals(728, chosen.width)
        assertTrue(chosen.uncertain)
        assertTrue(runCatching { subject.selectVariant(item.copy(variants = item.variants.filter { it.isHls })) }.isFailure)
    }

    @Test fun noPlaylistOrSaveBeforeChoiceThenOnlySelectedMediaDownloads() = runBlocking {
        val subject = resolver { it.reply(page("$gif,$video")) }
        val saved = mutableListOf<String>()
        val flow = DownloadPipeline({ subject.resolve(it) { error("no fallback") } }, subject::selectVariant,
            { item, _ -> saved += item.id }, {})
        val selection = flow.run(DownloadRequest(link))!!
        assertTrue(saved.isEmpty())
        assertEquals(1, requests.size)
        assertNull(flow.run(DownloadRequest(link, listOf(selection.post.items.first()))))
        assertEquals(listOf("43"), saved)
        assertEquals(1, requests.size)
    }

    @Test fun confirmedWorkSurvivesUiCancellationAndReportsCompletionOnlyAfterSave() = runBlocking {
        val events = mutableListOf<TaskState>()
        val entered = CompletableDeferred<Unit>()
        val network = CompletableDeferred<ResolvedPost>()
        val ui = CoroutineScope(Job())
        val saved = mutableListOf<String>()
        val serviceJob = launch {
            DownloadPipeline({ entered.complete(Unit); network.await() }, { VariantPicker.best(it.variants) },
                { item, _ -> assertTrue(events.last().running); saved += item.id }, { events += it }).run(DownloadRequest(link))
        }
        val observer = ui.launch { serviceJob.join() }
        entered.await()
        ui.cancel()
        observer.join()
        assertTrue(serviceJob.isActive)
        assertTrue(events.first().running)
        network.complete(PostParser.parse(tweet(video), "123"))
        serviceJob.join()
        assertEquals(listOf("42"), saved)
        assertFalse(events.last().running)
        assertTrue(events.last().message.contains("已保存"))
    }

    @Test fun cancellingLookupCancelsTheNetworkAndSkipsSave() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Boolean>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            entered.complete(Unit)
            val until = System.nanoTime() + 2_000_000_000L
            while (!chain.call().isCanceled() && System.nanoTime() < until) Thread.sleep(10)
            cancelled.complete(chain.call().isCanceled())
            chain.request().reply(page(video))
        }.build()
        val subject = XResolver(client) { "auth_token=local-test; ct0=local-test" }
        val saved = AtomicBoolean()
        val job = launch {
            DownloadPipeline({ subject.resolve(it) { error("cancelled") } }, subject::selectVariant,
                { _, _ -> saved.set(true) }, {}).run(DownloadRequest(link))
        }
        withTimeout(3_000) { entered.await() }
        job.cancelAndJoin()
        assertTrue(withTimeout(3_000) { cancelled.await() })
        assertFalse(saved.get())
    }

    @Test fun playlistKeepsOnlyAudioAssociatedWithTheChosenStream() {
        val master = Variant("https://video.twimg.com/m/playlist.m3u8","application/x-mpegURL")
        val content = """#EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud-1",URI="low.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud-2",URI="high.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=2100000,RESOLUTION=1280x720,AUDIO="aud-2"
            video.m3u8"""
        val selected = HlsVariants.expand(master, content).single().hlsManifest!!
        assertTrue(selected.contains("high.m3u8"))
        assertFalse(selected.contains("low.m3u8"))
    }
}
