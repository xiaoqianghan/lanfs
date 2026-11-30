package com.lanfs.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.lanfs.R

class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var url: TextView
    private lateinit var urlHint: TextView
    private lateinit var error: TextView
    private lateinit var toggle: Button
    private lateinit var mode: RadioGroup
    private lateinit var rootInfo: TextView
    private lateinit var rootAction: Button
    private lateinit var port: EditText
    private lateinit var screenOn: Switch

    /** Error from a pre-start check in this activity (shown until the next attempt). */
    private var localError: String? = null

    private val listener: (ServerState.Status) -> Unit = { render(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        status = findViewById(R.id.status)
        url = findViewById(R.id.url)
        urlHint = findViewById(R.id.urlHint)
        error = findViewById(R.id.error)
        toggle = findViewById(R.id.toggle)
        mode = findViewById(R.id.mode)
        rootInfo = findViewById(R.id.rootInfo)
        rootAction = findViewById(R.id.rootAction)
        port = findViewById(R.id.port)
        screenOn = findViewById(R.id.screenOn)

        port.setText(prefs.port.toString())
        mode.check(if (prefs.mode == Prefs.MODE_ALL) R.id.modeAll else R.id.modeTree)
        mode.setOnCheckedChangeListener { _, id ->
            prefs.mode = if (id == R.id.modeAll) Prefs.MODE_ALL else Prefs.MODE_TREE
            renderRoot()
        }
        rootAction.setOnClickListener { onRootAction() }
        toggle.setOnClickListener { onToggle() }
        url.setOnClickListener {
            val text = url.text.toString().lineSequence().first()
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("LanFS", text))
            Toast.makeText(this, "已复制 $text", Toast.LENGTH_SHORT).show()
        }
        screenOn.isChecked = prefs.keepScreenOn
        screenOn.setOnCheckedChangeListener { _, on ->
            prefs.keepScreenOn = on
            applyScreenOn()
        }
        applyScreenOn()

        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
    }

    override fun onStart() {
        super.onStart()
        ServerState.observe(listener)
        renderRoot()
    }

    override fun onStop() {
        ServerState.remove(listener)
        super.onStop()
    }

    private fun applyScreenOn() {
        if (prefs.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun onToggle() {
        if (ServerState.status is ServerState.Status.Running) {
            ServerService.stop(this)
            return
        }
        localError = null
        val p = port.text.toString().trim().toIntOrNull()
        if (p == null || p !in 1024..65535) return showLocalError("端口需为 1024–65535 之间的数字")
        prefs.port = p
        val ready = if (prefs.mode == Prefs.MODE_ALL) StorageAccess.hasAllFilesAccess(this)
        else StorageAccess.hasTreeAccess(this, prefs.treeUri)
        if (!ready) {
            showLocalError(if (prefs.mode == Prefs.MODE_ALL) "请先授予“所有文件访问”权限" else "请先选择要共享的目录")
            onRootAction()
            return
        }
        if (NetUtil.lanIPv4().isEmpty()) return showLocalError("没有可用的局域网 IPv4 地址，请先连接 Wi-Fi 或开启热点")
        ServerState.set(ServerState.Status.Stopped) // clear a previous failure message
        ServerService.start(this)
    }

    private fun showLocalError(msg: String) {
        localError = msg
        render(ServerState.status)
    }

    private fun onRootAction() {
        if (prefs.mode == Prefs.MODE_TREE) {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_TREE)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            try {
                startActivity(intent)
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), REQ_STORAGE)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_TREE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        // Drop the grant for the previously chosen folder, keep this one across restarts.
        prefs.treeUri?.takeIf { it != uri }?.let { old ->
            try { contentResolver.releasePersistableUriPermission(old, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        }
        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        prefs.treeUri = uri
        localError = null
        renderRoot()
        render(ServerState.status)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        renderRoot()
    }

    private fun renderRoot() {
        val running = ServerState.status is ServerState.Status.Running
        if (prefs.mode == Prefs.MODE_TREE) {
            val uri = prefs.treeUri
            rootInfo.text = if (StorageAccess.hasTreeAccess(this, uri)) "当前目录：${StorageAccess.treeLabel(uri!!)}" else "尚未选择目录"
            rootAction.text = if (uri == null) "选择目录…" else "更换目录…"
            rootAction.visibility = View.VISIBLE
        } else {
            val ok = StorageAccess.hasAllFilesAccess(this)
            rootInfo.text = if (ok) "已授权：将共享整个内部存储" else "未授权：需要在系统设置中允许“所有文件访问”"
            rootAction.text = "去授权…"
            rootAction.visibility = if (ok) View.GONE else View.VISIBLE
        }
        // Settings take effect on the next start; lock them while running to avoid confusion.
        for (i in 0 until mode.childCount) mode.getChildAt(i).isEnabled = !running
        rootAction.isEnabled = !running
        port.isEnabled = !running
    }

    private fun render(s: ServerState.Status) {
        when (s) {
            is ServerState.Status.Running -> {
                status.text = "● 运行中 · 共享“${s.rootLabel}”"
                status.setTextColor(0xFF1E8E3E.toInt())
                url.text = s.urls.joinToString("\n")
                url.visibility = View.VISIBLE
                urlHint.visibility = View.VISIBLE
                toggle.text = "停止服务"
            }
            else -> {
                status.text = "● 已停止"
                status.setTextColor(0xFF6B7385.toInt())
                url.visibility = View.GONE
                urlHint.visibility = View.GONE
                toggle.text = "启动服务"
            }
        }
        val err = localError ?: (s as? ServerState.Status.Failed)?.message
        error.text = err ?: ""
        error.visibility = if (err == null) View.GONE else View.VISIBLE
        renderRoot()
    }

    companion object {
        private const val REQ_TREE = 1
        private const val REQ_STORAGE = 2
        private const val REQ_NOTIFY = 3
    }
}
