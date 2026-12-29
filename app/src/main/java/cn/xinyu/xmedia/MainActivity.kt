package cn.xinyu.xmedia

import android.Manifest
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import cn.xinyu.xmedia.core.MediaItem
import cn.xinyu.xmedia.core.PostLinks
import cn.xinyu.xmedia.core.XSession
import cn.xinyu.xmedia.download.DownloadService
import cn.xinyu.xmedia.download.DownloadState
import cn.xinyu.xmedia.download.FrameCapture
import cn.xinyu.xmedia.download.SelectionRequest
import cn.xinyu.xmedia.download.TaskState
import cn.xinyu.xmedia.data.HistoryEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.security.MessageDigest

class MainActivity : ComponentActivity() {
    var input by mutableStateOf("")
        private set
    var message by mutableStateOf("")
        private set
    var confirmation by mutableStateOf<String?>(null)
        private set
    var accountStatusVisible by mutableStateOf(false)
        private set
    var capturingFrame by mutableStateOf(false)
        private set
    var showDownloadPageRequest by mutableIntStateOf(0)
        private set
    private var pendingLoginLink: String? = null
    private var clipboardCheckPending = false
    private var skipClipboardOnNextResume = false
    private val login = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val link = pendingLoginLink
        pendingLoginLink = null
        if (result.resultCode == RESULT_OK) {
            if (link != null) startDownload(link) else message = "登录信息已保存在手机。"
        } else if (link != null) message = "登录尚未完成，可稍后继续下载。"
    }
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (!allowed) message = "下载仍可继续。启用通知后，可以在其他应用中查看进度。"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        input = savedInstanceState?.getString("input").orEmpty()
        confirmation = savedInstanceState?.getString("confirmation")
        pendingLoginLink = savedInstanceState?.getString("pendingLogin")
        setContent { AppUi(this, application as XMediaApp) }
        if (savedInstanceState == null) handleIntent(intent)
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("input", input)
        outState.putString("confirmation", confirmation)
        outState.putString("pendingLogin", pendingLoginLink)
        super.onSaveInstanceState(outState)
    }
    override fun onResume() {
        super.onResume()
        clipboardCheckPending = !skipClipboardOnNextResume
        skipClipboardOnNextResume = false
        window.decorView.post { inspectClipboardIfReady() }
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) inspectClipboardIfReady()
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); handleIntent(intent) }
    private fun handleIntent(intent: Intent?) {
        if (intent?.action == DownloadService.OPEN) {
            skipClipboardOnNextResume = true
            clipboardCheckPending = false
            showDownloadPageRequest++
            return
        }
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            skipClipboardOnNextResume = true
            clipboardCheckPending = false
            confirmation = null
            val text = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            if (text.isNotBlank()) resolve(text)
        }
    }
    private fun inspectClipboardIfReady() {
        if (!clipboardCheckPending || !hasWindowFocus() || accountStatusVisible || pendingLoginLink != null) return
        clipboardCheckPending = false
        val clip = getSystemService(ClipboardManager::class.java).primaryClip ?: return
        if (clip.itemCount == 0) return
        val text = clip.getItemAt(0).text?.toString() ?: return
        val link = PostLinks.clipboardPost(text) ?: return
        val identity = "${clip.description.timestamp}|${PostLinks.postId(link)}"
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it) }
        val prefs = getSharedPreferences("clipboard", MODE_PRIVATE)
        if (prefs.getString("last_processed", null) == fingerprint) return
        prefs.edit().putString("last_processed", fingerprint).apply()
        input = link
        message = ""
        showDownloadPageRequest++
        confirmation = PostLinks.postUrl(link)
    }
    fun dismissConfirmation() { confirmation = null }
    fun confirmDownload() {
        val link = confirmation ?: return
        confirmation = null
        resolve(link)
    }
    fun updateInput(value: String) { input = value; message = "" }
    fun openAccount() {
        if (XSession.hasSavedCookies()) accountStatusVisible = true else launchLogin()
    }
    fun dismissAccountStatus() { accountStatusVisible = false; inspectClipboardIfReady() }
    fun launchLogin() {
        accountStatusVisible = false
        skipClipboardOnNextResume = true
        login.launch(Intent(this, LoginActivity::class.java))
    }
    fun loginAndResume(link: String) {
        input = link
        pendingLoginLink = link
        launchLogin()
    }
    fun resolve(value: String = input) {
        val link = try { PostLinks.postUrl(value) } catch (e: IllegalArgumentException) {
            message = e.message.orEmpty()
            return
        }
        input = link
        showDownloadPageRequest++
        if (!XSession.hasSavedCookies()) loginAndResume(link) else startDownload(link)
    }

    fun dismissSelection(request: SelectionRequest) {
        DownloadState.dismissSelection(request.post.postId)
        if (DownloadState.selections.value.isEmpty()) {
            getSystemService(NotificationManager::class.java).cancel(DownloadService.RESULT_ID)
            val previous = DownloadState.state.value
            if (!previous.running && previous.link == request.link && !previous.error && !previous.needsLogin)
                DownloadState.state.compareAndSet(previous, TaskState())
        }
    }
    fun queue(request: SelectionRequest, items: List<MediaItem>) {
        if (items.isEmpty()) return
        if (startDownload(request.link, items)) dismissSelection(request)
    }

    private fun startDownload(link: String, items: List<MediaItem> = emptyList()): Boolean {
        val intent = Intent(this, DownloadService::class.java).putExtra(DownloadService.LINK, link)
        if (items.isNotEmpty()) intent.putExtra(DownloadService.ITEMS, JSONArray(items.map { it.toJson() }).toString())
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (_: RuntimeException) {
            message = "无法启动后台下载，请回到应用后重试。"
            return false
        }
        message = ""
        showDownloadPageRequest++
        // Android does not require notification permission to start a user-initiated service.
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            val prefs = getSharedPreferences("notifications", MODE_PRIVATE)
            if (!prefs.getBoolean("asked", false)) {
                prefs.edit().putBoolean("asked", true).apply()
                skipClipboardOnNextResume = true
                notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else message = "已关闭通知，回到首页可查看下载进度。"
        }
        return true
    }
    fun cancelDownload() { startService(Intent(this, DownloadService::class.java).setAction(DownloadService.CANCEL)) }
    fun captureFrame(entry: HistoryEntry, positionMs: Long) {
        if (capturingFrame) return
        capturingFrame = true
        lifecycleScope.launch {
            try {
                FrameCapture.save(this@MainActivity, entry, positionMs)
                Toast.makeText(this@MainActivity, "截图已保存到相册和图片记录", Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val detail = e.message?.takeIf { it.isNotBlank() }?.take(120) ?: "请检查视频文件和手机可用空间。"
                Toast.makeText(this@MainActivity, "截图失败：$detail", Toast.LENGTH_LONG).show()
            } finally { capturingFrame = false }
        }
    }
}
