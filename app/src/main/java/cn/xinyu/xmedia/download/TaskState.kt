package cn.xinyu.xmedia.download

import cn.xinyu.xmedia.core.MediaItem
import cn.xinyu.xmedia.core.ResolvedPost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

data class TaskState(
    val running: Boolean = false,
    val message: String = "",
    val percent: Int? = null,
    val error: Boolean = false,
    val queued: Int = 0,
    val link: String? = null,
    val needsLogin: Boolean = false,
    val uncertain: Boolean = false,
)

data class SelectionRequest(val link: String, val post: ResolvedPost)

object DownloadState {
    val state = MutableStateFlow(TaskState())
    val selections = MutableStateFlow<List<SelectionRequest>>(emptyList())

    fun addSelection(request: SelectionRequest) {
        selections.update { current -> current.filterNot { it.post.postId == request.post.postId } + request }
    }
    fun dismissSelection(postId: String) {
        selections.update { current -> current.filterNot { it.post.postId == postId } }
    }
}

internal data class DownloadRequest(val link: String?, val items: List<MediaItem> = emptyList()) {
    init { require(link != null || items.isNotEmpty()) { "没有可下载的内容。" } }
    val key: String get() = if (items.isEmpty()) link.orEmpty() else items.joinToString { "${it.postId}:${it.id}" }
}
