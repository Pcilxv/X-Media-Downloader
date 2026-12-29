package cn.xinyu.xmedia.download

import android.content.ContentValues
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.media3.common.MediaItem as PlayerMediaItem
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import cn.xinyu.xmedia.XMediaApp
import cn.xinyu.xmedia.core.MediaItem
import cn.xinyu.xmedia.core.MediaKind
import cn.xinyu.xmedia.core.MediaFileNames
import cn.xinyu.xmedia.core.PostLinks
import cn.xinyu.xmedia.core.Variant
import cn.xinyu.xmedia.core.readCancellable
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URI
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class MediaSaver(
    private val app: XMediaApp,
    private val client: OkHttpClient,
    private val update: (String, Int?) -> Unit,
) {
    private val cacheDir get() = app.cacheDir
    private val contentResolver get() = app.contentResolver

    suspend fun save(item: MediaItem, selected: Variant) {
        val stem = MediaFileNames.stem(item, System.currentTimeMillis())
        val temporary = File(cacheDir, "xmedia-${UUID.randomUUID()}.part")
        val converted = File(cacheDir, "xmedia-${UUID.randomUUID()}.gif")
        val manifest = File(cacheDir, "xmedia-${UUID.randomUUID()}.m3u8")
        var published: Uri? = null
        try {
            if (selected.isHls) {
                update("正在下载并封装高清视频…", null)
                val source = if (selected.hlsManifest != null) {
                    manifest.writeText(selected.hlsManifest); Uri.fromFile(manifest).toString()
                } else selected.url
                withTimeoutOrNull(30 * 60_000L) { exportHls(source, temporary, selected) }
                    ?: error("高清视频处理超时，请检查网络后重试。")
            } else download(selected.url, temporary)
            currentCoroutineContext().ensureActive()
            val file = if (item.kind == MediaKind.GIF) {
                update("正在转换 GIF…", null)
                GifConverter.convert(app, temporary, converted) { update(it, null) }; converted
            } else temporary
            val mime = when (item.kind) {
                MediaKind.GIF -> "image/gif"
                MediaKind.VIDEO -> "video/mp4"
                MediaKind.PHOTO -> when {
                    selected.url.contains("format=png", true) -> "image/png"
                    selected.url.contains("format=webp", true) -> "image/webp"
                    else -> "image/jpeg"
                }
            }
            val extension = when (mime) { "image/gif" -> "gif"; "image/png" -> "png"; "image/webp" -> "webp"; "video/mp4" -> "mp4"; else -> "jpg" }
            val collection = if (item.kind == MediaKind.VIDEO) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$stem.$extension"); put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, (if (item.kind == MediaKind.VIDEO) "Movies" else "Pictures") + "/X媒体下载")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            update("正在保存到相册…", null)
            published = contentResolver.insert(collection, values) ?: error("无法在手机相册中创建文件。")
            contentResolver.openOutputStream(published)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: error("无法写入手机相册。")
            currentCoroutineContext().ensureActive()
            val completed = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            check(contentResolver.update(published, completed, null, null) > 0) { "无法完成媒体保存。" }
            val quality = when {
                item.kind != MediaKind.VIDEO -> ""
                selected.uncertain -> listOfNotNull(if (selected.height > 0) "${selected.width}×${selected.height}" else null, "最高画质未确认").joinToString(" · ")
                selected.height > 0 -> "${selected.width}×${selected.height}"
                selected.bitrate > 0 -> "${selected.bitrate / 1000} kbps"
                else -> "画质未知"
            }
            app.history.add(published.toString(), item.postUrl, item.title, item.author, item.kind, quality)
            published = null
        } finally {
            published?.let { runCatching { contentResolver.delete(it, null, null) } }
            temporary.delete(); converted.delete(); manifest.delete()
        }
    }

    private suspend fun download(source: String, target: File) {
        var url = source
        repeat(4) { attempt ->
            require(PostLinks.safeCdn(url)) { "媒体地址不安全。" }
            val call = client.newCall(Request.Builder().url(url).build())
            val owner = currentCoroutineContext()
            val next = call.readCancellable { r ->
                if (r.code in 300..399) {
                    if (attempt == 3) error("媒体地址跳转过多。")
                    URI(url).resolve(r.header("Location") ?: error("媒体跳转地址无效。" )).toString()
                } else {
                    if (!r.isSuccessful) error("下载失败（HTTP ${r.code}），请稍后重试。")
                    val body = r.body
                    if (body.contentType()?.type == "text" || body.contentType()?.subtype == "json") error("媒体地址已失效，请重新解析帖子。")
                    val size = body.contentLength()
                    var count = 0L; var lastPercent = -1
                    body.byteStream().use { input -> target.outputStream().buffered().use { output ->
                        val buf = ByteArray(64*1024)
                        while (true) {
                            owner.ensureActive()
                            val read = input.read(buf); if (read < 0) break
                            output.write(buf, 0, read); count += read
                            if (size > 0) {
                                val percent = ((count * 100 / size).toInt()).coerceIn(0,100)
                                if (percent != lastPercent) { update("正在下载…", percent); lastPercent = percent }
                            }
                        }
                    } }
                    if (count == 0L || (size > 0 && count != size)) error("下载未完成，请重试。")
                    null
                }
            }
            url = next ?: return
        }
    }

    private suspend fun exportHls(url: String, target: File, selected: Variant) = suspendCancellableCoroutine<Unit> { continuation ->
        val handler = Handler(Looper.getMainLooper())
        var transformer: Transformer? = null
        val progress = ProgressHolder()
        val poll = object : Runnable {
            override fun run() {
                if (!continuation.isActive) return
                if (transformer?.getProgress(progress) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    update("正在下载并封装高清视频…", progress.progress.coerceIn(0, 100))
                }
                handler.postDelayed(this, 500)
            }
        }
        handler.post {
            if (!continuation.isActive) return@post
            try {
                transformer = Transformer.Builder(app).addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        if (!continuation.isActive) return
                        val dimensionsMismatch = selected.width > 0 && selected.height > 0 && exportResult.width > 0 && exportResult.height > 0 &&
                            setOf(selected.width, selected.height) != setOf(exportResult.width, exportResult.height)
                        val expectedAudio = selected.hlsManifest?.lineSequence()?.any {
                            it.startsWith("#EXT-X-MEDIA:") && Regex("(?:^|,)TYPE=AUDIO(?:,|$)").containsMatchIn(it.substringAfter(':'))
                        } == true
                        when {
                            exportResult.videoConversionProcess != ExportResult.CONVERSION_PROCESS_TRANSMUXED ->
                                continuation.resumeWithException(IllegalStateException("当前设备不能无损封装最高画质，未自动降级。"))
                            dimensionsMismatch -> continuation.resumeWithException(IllegalStateException("导出视频分辨率与所选画质不一致，已取消保存。"))
                            expectedAudio && exportResult.audioMimeType == null -> continuation.resumeWithException(IllegalStateException("无法保存流媒体音轨，已取消保存。"))
                            else -> continuation.resume(Unit)
                        }
                    }
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        if (continuation.isActive) continuation.resumeWithException(IllegalStateException("最高画质流媒体保存失败，未自动降级。", exportException))
                    }
                }).build()
                transformer.start(PlayerMediaItem.fromUri(url), target.absolutePath)
                handler.post(poll)
            } catch (e: Exception) { if (continuation.isActive) continuation.resumeWithException(e) }
        }
        continuation.invokeOnCancellation { handler.post { transformer?.cancel() } }
    }

}
