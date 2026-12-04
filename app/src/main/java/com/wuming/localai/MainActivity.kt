package com.wuming.localai

import android.os.Bundle
import android.webkit.WebChromeClient
import org.json.JSONObject
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    private lateinit var web: WebView
    private lateinit var bridge: WumingNativeBridge
    private var pickRequestId: String? = null
    private var pendingBackupExport: String? = null

    private val openBackupDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            reportBackupResult(false, "已取消选择备份文件")
            return@registerForActivityResult
        }
        lifecycleScope.launch {
            try {
                val raw = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(64 * 1024)
                        var total = 0
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            total += n
                            if (total > 15 * 1024 * 1024) throw IllegalStateException("备份文件超过 15 MB")
                            out.write(buffer, 0, n)
                        }
                        String(out.toByteArray(), Charsets.UTF_8)
                    } ?: throw IllegalStateException("无法读取所选备份文件")
                }
                val parsed = JSONObject(raw)
                if (parsed.length() == 0) throw IllegalStateException("备份文件为空")
                deliverBackupText(raw)
            } catch (e: Exception) {
                reportBackupResult(false, "备份读取失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private val createBackupDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val raw = pendingBackupExport
        pendingBackupExport = null
        if (uri == null || raw == null) {
            reportBackupResult(false, "已取消保存备份")
            return@registerForActivityResult
        }
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri, "w")?.bufferedWriter(Charsets.UTF_8)?.use { it.write(raw) }
                        ?: throw IllegalStateException("无法创建备份文件")
                }
                reportBackupResult(true, "备份已保存到你选择的位置")
            } catch (e: Exception) {
                reportBackupResult(false, "备份保存失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private val openModel = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val id = pickRequestId ?: return@registerForActivityResult
        pickRequestId = null
        if (uri == null) {
            bridge.event(id, "error", message = "已取消选择文件")
            return@registerForActivityResult
        }
        lifecycleScope.launch {
            try {
                try { contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) { }
                val copied = withContext(Dispatchers.IO) {
                    val folder = File(filesDir, "models").apply { mkdirs() }
                    val displayName = try {
                        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                            if (cursor.moveToFirst()) cursor.getString(0) else null
                        }
                    } catch (_: Exception) { null }
                    val name = (displayName ?: uri.lastPathSegment ?: "model.gguf").substringAfterLast('/')
                    val cleaned = name.replace(Regex("[\\/:*?\"<>|]"), "_").trim().take(120)
                    val safeName = if (cleaned.isBlank()) "model.gguf" else if (cleaned.endsWith(".gguf", true)) cleaned else "$cleaned.gguf"
                    var dest = File(folder, safeName)
                    if (dest.exists()) {
                        val base = safeName.substringBeforeLast('.', safeName)
                        val ext = safeName.substringAfterLast('.', "gguf")
                        var index = 1
                        do { dest = File(folder, "$base ($index).$ext"); index++ } while (dest.exists())
                    }
                    val staging = File(folder, dest.name + ".partial")
                    val available = folder.usableSpace
                    contentResolver.openInputStream(uri)?.use { input ->
                        staging.outputStream().buffered().use { output ->
                            val buffer = ByteArray(1024 * 1024)
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                if (folder.usableSpace < n + 512L * 1024L * 1024L)
                                    throw IllegalStateException("存储空间不足：导入需保留至少 512 MB 空间")
                                output.write(buffer, 0, n)
                            }
                        }
                    } ?: throw IllegalStateException("无法读取所选文件")
                    if (staging.length() < 4) throw IllegalStateException("文件太小，不是有效 GGUF")
                    staging.inputStream().use { input ->
                        val magic = ByteArray(4); if (input.read(magic) != 4 || String(magic) != "GGUF") throw IllegalStateException("文件头无效：不是 GGUF 模型")
                    }
                    if (!staging.renameTo(dest)) throw IllegalStateException("导入完成但无法保存模型文件")
                    dest
                }
                bridge.selectedModel(id, copied.absolutePath, copied.name, copied.length())
            } catch (e: Exception) {
                File(filesDir, "models").listFiles()?.filter { it.name.endsWith(".partial") }?.forEach { it.delete() }
                bridge.event(id, "error", message = "导入失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    fun requestBackupImport() {
        try { openBackupDocument.launch(arrayOf("application/json", "text/json", "text/plain", "*/*")) }
        catch (e: Exception) { reportBackupResult(false, "无法打开文件选择器：${e.message ?: e.javaClass.simpleName}") }
    }

    fun requestBackupExport(raw: String) {
        if (raw.toByteArray(Charsets.UTF_8).size > 15 * 1024 * 1024) { reportBackupResult(false, "备份超过 15 MB，未导出"); return }
        try {
            JSONObject(raw)
            pendingBackupExport = raw
            createBackupDocument.launch("无名_本地数据备份.json")
        } catch (e: Exception) {
            pendingBackupExport = null
            reportBackupResult(false, "备份数据格式无效：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun deliverBackupText(raw: String) {
        // Keep each WebView bridge evaluation small; a single 15 MB JavaScript call can
        // exceed Android Binder transaction limits.
        web.post {
            web.evaluateJavascript("window.__wumingBackupImportBegin && window.__wumingBackupImportBegin();", null)
            var index = 0
            while (index < raw.length) {
                val end = minOf(index + 24000, raw.length)
                val chunk = raw.substring(index, end)
                val quoted = JSONObject.quote(chunk)
                web.evaluateJavascript("window.__wumingBackupImportChunk && window.__wumingBackupImportChunk($quoted);", null)
                index = end
            }
            web.evaluateJavascript("window.__wumingBackupImportEnd && window.__wumingBackupImportEnd();", null)
        }
    }

    fun reportBackupResult(success: Boolean, message: String) {
        if (!::web.isInitialized) return
        val js = "window.__wumingBackupExportResult && window.__wumingBackupExportResult(${if (success) "true" else "false"},${JSONObject.quote(message)});"
        web.post { if (!isFinishing && !isDestroyed) web.evaluateJavascript(js, null) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = true
        web.settings.allowContentAccess = false
        web.settings.allowFileAccessFromFileURLs = false
        web.settings.allowUniversalAccessFromFileURLs = false
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = !url.startsWith("file:///android_asset/")
        }
        web.webChromeClient = WebChromeClient()
        bridge = WumingNativeBridge(this, web) { requestId ->
            pickRequestId = requestId
            openModel.launch(arrayOf("application/octet-stream", "application/x-gguf", "*/*"))
        }
        web.addJavascriptInterface(bridge, "WumingNativeAI")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
    }

    override fun onDestroy() {
        bridge.close()
        web.destroy()
        super.onDestroy()
    }
}