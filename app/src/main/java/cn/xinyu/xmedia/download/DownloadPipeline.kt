package cn.xinyu.xmedia.download

import cn.xinyu.xmedia.core.MediaItem
import cn.xinyu.xmedia.core.MediaKind
import cn.xinyu.xmedia.core.ResolvedPost
import cn.xinyu.xmedia.core.Variant
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A request belongs to the service from the moment it is confirmed, including post lookup. */
internal class DownloadPipeline(
    private val resolve: suspend (String) -> ResolvedPost,
    private val select: suspend (MediaItem) -> Variant,
    private val save: suspend (MediaItem, Variant) -> Unit,
    private val update: suspend (TaskState) -> Unit,
) {
    suspend fun run(request: DownloadRequest): SelectionRequest? {
        val items = request.items.ifEmpty {
            val link = requireNotNull(request.link)
            update(TaskState(true, "正在读取帖子…"))
            val post = resolve(link)
            currentCoroutineContext().ensureActive()
            if (post.items.size > 1) return SelectionRequest(link, post)
            post.items
        }
        check(items.isNotEmpty()) { "此帖子没有可下载的媒体。" }
        var uncertain = false
        items.forEachIndexed { i, item ->
            currentCoroutineContext().ensureActive()
            val label = if (item.kind == MediaKind.VIDEO) "正在比较视频画质" else "准备下载"
            update(TaskState(true, "$label · ${i + 1}/${items.size}", uncertain = uncertain))
            val variant = select(item)
            currentCoroutineContext().ensureActive()
            uncertain = uncertain || (item.kind == MediaKind.VIDEO && variant.uncertain)
            update(TaskState(true, "正在下载 · ${i + 1}/${items.size}", uncertain = uncertain))
            save(item, variant)
        }
        update(TaskState(message = "已保存 ${items.size} 个文件到相册", uncertain = uncertain))
        return null
    }
}
