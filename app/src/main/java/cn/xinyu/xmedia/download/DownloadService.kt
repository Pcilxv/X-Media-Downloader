package cn.xinyu.xmedia.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import cn.xinyu.xmedia.MainActivity
import cn.xinyu.xmedia.XMediaApp
import cn.xinyu.xmedia.core.LoginRequired
import cn.xinyu.xmedia.core.MediaItem
import cn.xinyu.xmedia.core.PostLinks
import cn.xinyu.xmedia.core.WebTweetCapture
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.json.JSONArray
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    // Only the main thread owns the queue, the current job and the notification lifecycle.
    private val queue = ArrayDeque<DownloadRequest>()
    private var current: DownloadRequest? = null
    private var active: Job? = null
    private var lastStartId = 0
    private var lastNotification = 0L
    private var generation = 0
    private var lastState = TaskState()
    private val app get() = application as XMediaApp

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "下载进度", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == CANCEL) {
            if (active == null) stopSelfResult(startId)
            else if (!intent.hasExtra(RUN) || intent.getIntExtra(RUN, 0) == generation) {
                publish(lastState.copy(message = "正在取消…", percent = null))
                active?.cancel()
            }
            return START_NOT_STICKY
        }

        if (active == null) {
            val starting = TaskState(true, "准备下载…")
            try {
                startForeground(NOTIFICATION_ID, notification(starting))
                DownloadState.state.value = starting
                notifications.cancel(RESULT_ID)
            } catch (_: RuntimeException) {
                DownloadState.state.value = TaskState(message = "系统未允许启动下载，请回到首页重试。", error = true)
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
        }
        val request = try {
            val link = intent?.getStringExtra(LINK)?.let(PostLinks::postUrl)
            val items = intent?.getStringExtra(ITEMS)?.let {
                val data = JSONArray(it)
                List(data.length()) { index -> MediaItem.fromJson(data.getJSONObject(index)) }
            }.orEmpty()
            DownloadRequest(link, items)
        } catch (_: Exception) {
            if (active == null) finish(TaskState(message = "下载请求无效，请重新选择。", error = true))
            return START_NOT_STICKY
        }
        if (current?.key != request.key && queue.none { it.key == request.key }) queue.addLast(request)
        if (active == null) next() else publish(lastState)
        return START_NOT_STICKY
    }

    private fun next() {
        val request = queue.removeFirst()
        current = request
        val run = ++generation
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var result = TaskState(message = "已取消当前下载")
            try {
                val saver = MediaSaver(app, client) { label, percent ->
                    scope.launch {
                        if (generation == run && active?.isActive == true)
                            publish(lastState.copy(message = label, percent = percent))
                    }
                }
                val pending = withContext(Dispatchers.IO) {
                    DownloadPipeline(
                        resolve = { link ->
                            app.resolver.resolve(link) { id ->
                                withContext(Dispatchers.Main) { publish(TaskState(true, "正在用 X 网页读取媒体…")) }
                                WebTweetCapture.capture(app, id)
                            }
                        },
                        select = app.resolver::selectVariant,
                        save = saver::save,
                        update = { state -> withContext(Dispatchers.Main) {
                            if (generation == run && active?.isActive == true) {
                                if (state.running) publish(state) else result = state
                            }
                        } }
                    ).run(request)
                }
                if (pending != null) {
                    DownloadState.addSelection(pending)
                    result = TaskState(message = "发现 ${pending.post.items.size} 项媒体，点此返回选择", link = pending.link)
                }
            } catch (_: CancellationException) {
                result = TaskState(message = "已取消当前下载")
            } catch (e: LoginRequired) {
                result = TaskState(message = e.message.orEmpty(), link = request.link, needsLogin = true)
            } catch (e: Exception) {
                val message = when (e) {
                    is SocketTimeoutException -> "网络超时，请检查手机连接后重试。"
                    is IOException -> if (e.message?.contains("ENOSPC") == true) "手机空间不足，请清理后重试。" else "网络或文件读写中断，请检查网络和手机空间。"
                    is IllegalStateException, is IllegalArgumentException -> e.message?.takeIf { !it.contains("://") }?.take(140)
                    else -> null
                }
                result = TaskState(message = message ?: "处理媒体失败，请重试。", error = true, link = request.link)
            } finally {
                if (scope.isActive && generation == run) {
                    active = null
                    current = null
                    if (queue.isEmpty()) finish(result) else {
                        if (result.error || result.needsLogin) notifyResult(result)
                        next()
                    }
                }
            }
        }
        active = job
        publish(TaskState(true, if (request.items.isEmpty()) "正在读取帖子…" else "准备下载…"))
        job.start()
    }

    private fun publish(state: TaskState) {
        val previous = lastState
        lastState = state.copy(queued = queue.size, link = current?.link)
        DownloadState.state.value = lastState
        val now = SystemClock.elapsedRealtime()
        if (previous.message == state.message && previous.queued == state.queued && now - lastNotification < 400 && state.percent != 100) return
        lastNotification = now
        if (notifications.areNotificationsEnabled()) notifications.notify(NOTIFICATION_ID, notification(lastState))
    }

    private fun finish(state: TaskState) {
        DownloadState.state.value = state
        stopForeground(STOP_FOREGROUND_REMOVE)
        val wait = DownloadState.selections.value.firstOrNull()
        if (wait != null) notifyResult(TaskState(message = "有多个媒体待选择，点此返回应用", link = wait.link))
        else if (state.error || state.needsLogin || state.uncertain) notifyResult(state)
        stopSelfResult(lastStartId)
    }

    private fun notifyResult(state: TaskState) {
        if (notifications.areNotificationsEnabled()) notifications.notify(RESULT_ID, notification(state))
    }

    private fun notification(state: TaskState): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).setAction(OPEN),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val label = state.message + (state.percent?.let { " $it%" } ?: "") +
            (if (state.queued > 0) " · ${state.queued} 项等待" else "") +
            (if (state.uncertain) " · 最高画质未确认" else "")
        val builder = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("X 媒体下载").setContentText(label).setContentIntent(open).setOnlyAlertOnce(true)
            .setOngoing(state.running).setAutoCancel(!state.running)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (state.running) {
            val cancel = PendingIntent.getService(this, generation, Intent(this, DownloadService::class.java)
                .setAction(CANCEL).putExtra(RUN, generation), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            builder.setProgress(100, state.percent ?: 0, state.percent == null).addAction(0, "取消当前", cancel)
        }
        return builder.build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        queue.clear()
        scope.cancel()
        finish(TaskState(message = "系统已暂停长时间后台下载，回到应用后可重试。", error = true, link = current?.link))
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val LINK = "link"
        const val ITEMS = "items"
        const val CANCEL = "cancel"
        const val OPEN = "cn.xinyu.xmedia.PROGRESS"
        private const val RUN = "run"
        private const val CHANNEL = "xmedia_downloads"
        private const val NOTIFICATION_ID = 47
        const val RESULT_ID = 48
    }
}
