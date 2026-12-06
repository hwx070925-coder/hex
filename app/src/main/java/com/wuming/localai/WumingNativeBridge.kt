package com.wuming.localai

import android.app.ActivityManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.tensai.llamakt.ChatMessage
import com.tensai.llamakt.LlamaEngine
import com.tensai.llamakt.SamplingParams
import com.tensai.llamakt.chat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Native bridge. All engine lifecycle operations are serialized to prevent free/load/chat races. */
class WumingNativeBridge(
    private val activity: MainActivity,
    private val web: WebView,
    private val pick: (String) -> Unit
) {
    private val engine = LlamaEngine()
    private val engineMutex = Mutex()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val scope = (activity as LifecycleOwner).lifecycleScope
    // Cleanup must survive Activity lifecycle cancellation so native memory is freed after
    // an in-flight decode releases the engine mutex.
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var loadedPath: String? = null
    @Volatile private var loadedName: String? = null
    @Volatile private var closing = false
    @Volatile private var activeChatId: String? = null
    @Volatile private var activeLoadId: String? = null

    private val backupExportBuffers = ConcurrentHashMap<String, StringBuilder>()

    // Durable mirror for WebView localStorage. Files live in app-private storage and
    // are atomically replaced; this preserves the synchronous Storage API expected by
    // the existing HTML application while removing WebView storage as the only copy.
    private fun webStorageFolder(): File = File(activity.filesDir, "web_storage").apply { mkdirs() }

    private fun webStorageFile(key: String): File {
        require(key.isNotBlank() && key.length <= 512) { "存储键无效" }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { b -> "%02x".format(b) }
        return File(webStorageFolder(), "$digest.dat")
    }

    @JavascriptInterface
    fun getPersistentWebValue(key: String): String {
        if (closing) return "__WUMING_NATIVE_STORAGE_CLOSING__"
        return try {
            val file = webStorageFile(key)
            if (!file.exists()) "__WUMING_NATIVE_STORAGE_MISSING__"
            else {
                if (!file.isFile || file.length() > 32L * 1024L * 1024L)
                    throw IllegalStateException("原生存储文件无效或超过 32 MB")
                file.readText(Charsets.UTF_8)
            }
        } catch (e: Exception) {
            "__WUMING_NATIVE_STORAGE_ERROR__:" + (e.message ?: e.javaClass.simpleName).take(300)
        }
    }

    @JavascriptInterface
    fun setPersistentWebValue(key: String, raw: String): Boolean {
        if (closing) return false
        return try {
            val bytes = raw.toByteArray(Charsets.UTF_8)
            if (bytes.size > 32 * 1024 * 1024) return false
            val target = webStorageFile(key)
            val temp = File(target.parentFile, target.name + ".tmp")
            java.io.FileOutputStream(temp).use { stream ->
                stream.write(bytes)
                stream.fd.sync()
            }
            try {
                java.nio.file.Files.move(
                    temp.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Exception) {
                java.nio.file.Files.move(temp.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
            target.isFile && target.length() == bytes.size.toLong() &&
                target.readText(Charsets.UTF_8) == raw
        } catch (_: Exception) {
            false
        }
    }

    @JavascriptInterface
    fun removePersistentWebValue(key: String): Boolean {
        if (closing) return false
        return try {
            val file = webStorageFile(key)
            !file.exists() || file.delete()
        } catch (_: Exception) {
            false
        }
    }

    // Serialize all vector-file operations. WebView JavaScript bridge calls may arrive
    // concurrently; sharing one .partial path without a lock can interleave writes.
    private val memVecIoLock = Any()

    // Dedicated native persistence for semantic-memory vectors and probe metadata.
    private fun memVecStoreFolder(): File =
        File(activity.filesDir, "native_store").apply { if (!exists()) mkdirs() }

    private fun memVecStoreFile(name: String): File {
        require(name == "mem_vecs.json" || name == "mem_vec_probe.json") { "向量存储文件名无效" }
        return File(memVecStoreFolder(), name)
    }

    private fun readMemVecJson(name: String, maxBytes: Long): String = synchronized(memVecIoLock) {
        if (closing) return@synchronized "__WUMING_MEM_VEC_CLOSING__"
        try {
            val file = memVecStoreFile(name)
            if (!file.exists()) return@synchronized "__WUMING_MEM_VEC_MISSING__"
            if (!file.isFile || file.length() > maxBytes) throw IllegalStateException("向量存储文件无效或超过限制")
            val raw = file.readText(Charsets.UTF_8)
            JSONObject(raw)
            raw
        } catch (e: Exception) {
            "__WUMING_MEM_VEC_ERROR__:" + (e.message ?: e.javaClass.simpleName).take(300)
        }
    }

    private fun writeMemVecJson(name: String, raw: String, maxBytes: Int): Boolean = synchronized(memVecIoLock) {
        if (closing) return@synchronized false
        try {
            val bytes = raw.toByteArray(Charsets.UTF_8)
            if (bytes.isEmpty() || bytes.size > maxBytes) return@synchronized false
            JSONObject(raw)
            val target = memVecStoreFile(name)
            val partial = File(target.parentFile, target.name + ".partial")
            java.io.FileOutputStream(partial).use { stream ->
                stream.write(bytes)
                stream.fd.sync()
            }
            try {
                java.nio.file.Files.move(
                    partial.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Exception) {
                java.nio.file.Files.move(
                    partial.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                )
            }
            target.isFile && target.length() == bytes.size.toLong() &&
                target.readText(Charsets.UTF_8) == raw
        } catch (_: Exception) {
            false
        }
    }

    @JavascriptInterface
    fun getMemVecStore(): String = readMemVecJson("mem_vecs.json", 64L * 1024L * 1024L)

    @JavascriptInterface
    fun saveMemVecStore(raw: String): Boolean =
        writeMemVecJson("mem_vecs.json", raw, 64 * 1024 * 1024)

    @JavascriptInterface
    fun getMemVecProbe(): String = readMemVecJson("mem_vec_probe.json", 1024L * 1024L)

    @JavascriptInterface
    fun saveMemVecProbe(raw: String): Boolean =
        writeMemVecJson("mem_vec_probe.json", raw, 1024 * 1024)

    @JavascriptInterface
    fun clearMemVecStore(): Boolean = synchronized(memVecIoLock) {
        if (closing) return@synchronized false
        try {
            val vectors = memVecStoreFile("mem_vecs.json")
            val probe = memVecStoreFile("mem_vec_probe.json")
            val vectorsOk = !vectors.exists() || vectors.delete()
            val probeOk = !probe.exists() || probe.delete()
            vectorsOk && probeOk
        } catch (_: Exception) {
            false
        }
    }

    /** Read-only diagnostic for memory-vector persistence; never mutates files. */
    @JavascriptInterface
    fun getMemVecStoreDiagnostic(): String {
        return try {
            val vectors = memVecStoreFile("mem_vecs.json")
            val probe = memVecStoreFile("mem_vec_probe.json")
            val folder = memVecStoreFolder()
            fun countKeys(file: File): Int {
                if (!file.isFile) return -1
                return try {
                    JSONObject(file.readText(Charsets.UTF_8)).length()
                } catch (_: Exception) {
                    -1
                }
            }
            JSONObject()
                .put("closing", closing)
                .put("folder", folder.absolutePath)
                .put("folderExists", folder.exists())
                .put("vectorsExists", vectors.exists())
                .put("vectorsBytes", if (vectors.exists()) vectors.length() else -1L)
                .put("vectorsModifiedAt", if (vectors.exists()) vectors.lastModified() else 0L)
                .put("vectorsKeyCount", countKeys(vectors))
                .put("probeExists", probe.exists())
                .put("probeBytes", if (probe.exists()) probe.length() else -1L)
                .put("probeModifiedAt", if (probe.exists()) probe.lastModified() else 0L)
                .put("packageName", activity.packageName)
                .put("filesDir", activity.filesDir.absolutePath)
                .toString()
        } catch (e: Exception) {
            JSONObject()
                .put("error", (e.message ?: e.javaClass.simpleName).take(300))
                .toString()
        }
    }

    @JavascriptInterface
    fun requestBackupImport() {
        if (closing) return
        activity.runOnUiThread { activity.requestBackupImport() }
    }

    @JavascriptInterface
    fun beginBackupExport(id: String) {
        if (closing || id.isBlank() || id.length > 100) return
        backupExportBuffers[id] = StringBuilder()
    }

    @JavascriptInterface
    fun appendBackupExportChunk(id: String, chunk: String, last: Boolean) {
        if (closing || id.isBlank() || chunk.length > 24000) return
        val buffer = backupExportBuffers[id] ?: return
        synchronized(buffer) {
            if (buffer.length + chunk.length > 15 * 1024 * 1024) {
                backupExportBuffers.remove(id)
                activity.runOnUiThread { activity.reportBackupResult(false, "备份超过 15 MB，未导出") }
                return
            }
            buffer.append(chunk)
            if (last) {
                backupExportBuffers.remove(id)
                val raw = buffer.toString()
                activity.runOnUiThread { activity.requestBackupExport(raw) }
            }
        }
    }

    @JavascriptInterface
    fun postMessage(raw: String) {
        if (closing) return
        val command = try { JSONObject(raw) } catch (_: Exception) { return }
        val id = command.optString("id").take(128)
        if (id.isBlank()) return
        when (command.optString("type")) {
            "pickModel" -> pick(id)
            "listModels" -> listModels(id)
            "selectModel" -> selectModel(id, command.optString("path"))
            "saveSettings" -> saveSettings(command.optJSONObject("settings") ?: JSONObject())
            "getSettings" -> sendSettings(id)
            "loadModel" -> load(id, command.optString("uri"), command.optInt("context", 4096), command.optInt("threads", 0), command.optInt("gpuLayers", 0))
            "unloadModel" -> unload(id)
            "chat" -> chat(id, command.optJSONArray("messages") ?: JSONArray(), command.optJSONObject("params") ?: JSONObject())
            "cancel" -> cancel(id)
            "status" -> event(id, "status", loadedPath != null, loadedName?.let { "模型已加载：$it" } ?: "原生引擎就绪")
        }
    }

    private val prefs by lazy { activity.getSharedPreferences("wuming_native_ai", android.content.Context.MODE_PRIVATE) }
    // Persist diagnostics separately so profile-store failures leave evidence after restart.
    private val profileDiagPrefs by lazy {
        activity.getSharedPreferences("wuming_profile_diag", android.content.Context.MODE_PRIVATE)
    }
    @Volatile private var profileStoreLastOperation: String = "startup"
    @Volatile private var profileStoreLastResult: String = "not_checked"
    @Volatile private var profileStoreLastError: String = ""
    @Volatile private var profileStoreLastOperationAt: Long = System.currentTimeMillis()

    private fun profileStoreRecord(operation: String, result: String, error: String = "", raw: String? = null) {
        profileStoreLastOperation = operation
        profileStoreLastResult = result
        profileStoreLastError = error.take(500)
        profileStoreLastOperationAt = System.currentTimeMillis()
        if (operation == "save") {
            val digest = raw?.toByteArray(Charsets.UTF_8)?.let {
                java.security.MessageDigest.getInstance("SHA-256").digest(it)
                    .joinToString("") { b -> "%02x".format(b) }
            } ?: ""
            runCatching {
                profileDiagPrefs.edit()
                    .putString("last_save_result", result)
                    .putString("last_save_error", error.take(500))
                    .putLong("last_save_at", profileStoreLastOperationAt)
                    .putInt("last_save_profile_count", runCatching {
                        JSONObject(raw ?: "").optJSONArray("profiles")?.length() ?: -1
                    }.getOrDefault(-1))
                    .putInt("last_save_bytes", raw?.toByteArray(Charsets.UTF_8)?.size ?: -1)
                    .putString("last_save_sha256", digest)
                    .commit()
            }
        }
        runCatching {
            val edit = profileDiagPrefs.edit()
            if (operation == "read") {
                edit.putString("last_read_result", result)
                    .putString("last_read_error", error.take(500))
                    .putLong("last_read_at", profileStoreLastOperationAt)
            } else {
                edit.putString("last_operation", operation)
                    .putString("last_result", result)
                    .putString("last_error", error.take(500))
                    .putLong("last_operation_at", profileStoreLastOperationAt)
            }
            edit.commit()
        }
    }

    private fun profileStoreFile(): File =
        File(activity.applicationInfo.dataDir, "shared_prefs/wuming_native_ai.xml")

    /** Synchronous, app-private persistence for the small AI profile bundle.
     *  One SharedPreferences key keeps profiles + active ID atomic across restarts.
     */
    @JavascriptInterface
    fun getAIProfileStore(): String {
        if (closing) {
            profileStoreRecord("read", "blocked_closing", "Activity 正在关闭，拒绝把生命周期状态伪装成空档案")
            return "__WUMING_AI_PROFILE_CLOSING__"
        }
        return try {
            val raw = prefs.getString("ai_profiles_bundle", "") ?: ""
            val count = try { JSONObject(raw).optJSONArray("profiles")?.length() ?: 0 } catch (_: Exception) { 0 }
            profileStoreRecord("read", if (raw.isBlank()) "empty" else "ok", if (raw.isBlank()) "" else "")
            raw
        } catch (e: Exception) {
            profileStoreRecord("read", "error", e.message ?: e.javaClass.simpleName)
            "__WUMING_AI_PROFILE_READ_ERROR__"
        }
    }

    @JavascriptInterface
    fun saveAIProfileStore(raw: String): Boolean {
        if (closing) {
            profileStoreRecord("save", "blocked_closing", "Activity 正在关闭")
            return false
        }
        if (raw.length > 512 * 1024) {
            profileStoreRecord("save", "rejected_size", "档案 JSON 超过 512 KB", raw)
            return false
        }
        return try {
            val obj = JSONObject(raw)
            val profiles = obj.optJSONArray("profiles")
            if (profiles == null || profiles.length() > 100 || !obj.has("activeProfileId") || obj.optString("activeProfileId").length > 128) {
                profileStoreRecord("save", "rejected_format", "档案结构不符合要求", raw)
                return false
            }
            for (i in 0 until profiles.length()) if (profiles.optJSONObject(i) == null) {
                profileStoreRecord("save", "rejected_profile", "第 ${i + 1} 个档案不是对象", raw)
                return false
            }
            val normalized = obj.toString()
            val committed = prefs.edit().putString("ai_profiles_bundle", normalized).commit()
            if (!committed) {
                profileStoreRecord("save", "commit_failed", "SharedPreferences.commit() 返回 false", raw)
                return false
            }
            val readBack = prefs.getString("ai_profiles_bundle", null)
            val verified = readBack == normalized
            profileStoreRecord("save", if (verified) "committed_verified" else "readback_mismatch", if (verified) "" else "写入后读回内容不一致", normalized)
            verified
        } catch (e: Exception) {
            profileStoreRecord("save", "error", e.message ?: e.javaClass.simpleName, raw)
            false
        }
    }

    @JavascriptInterface
    fun getAIProfileStoreDiagnostic(): String {
        return try {
            val raw = prefs.getString("ai_profiles_bundle", "") ?: ""
            val count = try { JSONObject(raw).optJSONArray("profiles")?.length() ?: 0 } catch (_: Exception) { -1 }
            val dataFile = profileStoreFile()
            val diagFile = File(activity.applicationInfo.dataDir, "shared_prefs/wuming_profile_diag.xml")
            JSONObject()
                .put("lastOperation", profileDiagPrefs.getString("last_operation", profileStoreLastOperation))
                .put("lastResult", profileDiagPrefs.getString("last_result", profileStoreLastResult))
                .put("lastError", profileDiagPrefs.getString("last_error", profileStoreLastError))
                .put("lastOperationAt", profileDiagPrefs.getLong("last_operation_at", profileStoreLastOperationAt))
                .put("lastSaveResult", profileDiagPrefs.getString("last_save_result", "none"))
                .put("lastSaveError", profileDiagPrefs.getString("last_save_error", ""))
                .put("lastSaveAt", profileDiagPrefs.getLong("last_save_at", 0L))
                .put("lastSaveProfileCount", profileDiagPrefs.getInt("last_save_profile_count", -1))
                .put("lastSaveBytes", profileDiagPrefs.getInt("last_save_bytes", -1))
                .put("lastSaveSha256", profileDiagPrefs.getString("last_save_sha256", ""))
                .put("storedProfileCount", count)
                .put("storedBytes", raw.toByteArray(Charsets.UTF_8).size)
                .put("storedSha256", if (raw.isBlank()) "" else java.security.MessageDigest.getInstance("SHA-256")
                    .digest(raw.toByteArray(Charsets.UTF_8)).joinToString("") { b -> "%02x".format(b) })
                .put("hasData", raw.isNotBlank())
                .put("packageName", activity.packageName)
                .put("dataFileExists", dataFile.exists())
                .put("dataFileBytes", if (dataFile.exists()) dataFile.length() else -1L)
                .put("dataFileModifiedAt", if (dataFile.exists()) dataFile.lastModified() else 0L)
                .put("diagFileExists", diagFile.exists())
                .put("diagFileBytes", if (diagFile.exists()) diagFile.length() else -1L)
                .put("diagFileModifiedAt", if (diagFile.exists()) diagFile.lastModified() else 0L)
                .put("closing", closing)
                .toString()
        } catch (e: Exception) {
            JSONObject().put("diagnosticError", e.message ?: e.javaClass.simpleName).toString()
        }
    }

    private fun modelFolder(): File = File(activity.filesDir, "models").apply { mkdirs() }

    private fun listModels(id: String) {
        val files = modelFolder().listFiles()?.filter { it.isFile && it.extension.equals("gguf", true) && it.length() > 4L }
            ?.sortedBy { it.name.lowercase() } ?: emptyList()
        val selected = prefs.getString("last_model_path", null)
        val array = JSONArray()
        files.forEach { f -> array.put(JSONObject().put("path", f.absolutePath).put("name", f.name).put("bytes", f.length())) }
        event(id, "modelsList", message = if (files.isEmpty()) "尚未保存 GGUF 模型" else "已保存 ${files.size} 个模型", text = JSONObject().put("models", array).put("selected", selected ?: "").toString())
    }

    private fun selectModel(id: String, path: String) {
        val file = File(path).canonicalFile
        val root = modelFolder().canonicalFile
        if (!file.path.startsWith(root.path + File.separator) || !file.isFile || !file.extension.equals("gguf", true)) {
            event(id, "error", message = "所选模型不在无名的模型保存目录，或文件不存在")
            return
        }
        prefs.edit().putString("last_model_path", file.absolutePath).apply()
        event(id, "modelSelected", uri = file.absolutePath, name = file.name, message = "已选择保存模型：${file.name}")
        event(id, "complete", text = file.name)
    }

    private fun saveSettings(settings: JSONObject) {
        prefs.edit()
            .putInt("context", settings.optInt("context", 4096).coerceIn(1024, 8192))
            .putInt("threads", settings.optInt("threads", 0).coerceIn(0, 8))
            .putInt("gpuLayers", settings.optInt("gpuLayers", 0).coerceIn(0, 32))
            .apply()
    }

    private fun sendSettings(id: String) {
        val obj = JSONObject().put("context", prefs.getInt("context", 4096))
            .put("threads", prefs.getInt("threads", 0)).put("gpuLayers", prefs.getInt("gpuLayers", 0))
        event(id, "nativeSettings", text = obj.toString())
    }

    private fun cancel(id: String) {
        val job = jobs[id]
        if (job != null) {
            event(id, "status", message = "正在停止生成…")
            job.cancel()
            // llama.cpp generation is native; interrupt is needed in addition to coroutine cancellation.
            try { engine.interrupt() } catch (_: Exception) { }
        } else if (activeChatId == id) {
            try { engine.interrupt() } catch (_: Exception) { }
        }
    }

    private fun cancelActiveChats(reason: String) {
        val chatId = activeChatId ?: return
        jobs[chatId]?.let { job ->
            event(chatId, "status", message = reason)
            job.cancel()
            try { engine.interrupt() } catch (_: Exception) { }
        }
    }

    private fun cancelActiveLoad(reason: String) {
        val loadId = activeLoadId ?: return
        jobs[loadId]?.let { job ->
            event(loadId, "status", message = reason)
            job.cancel()
            // Interrupt native work as well as cancelling the coroutine. The progress
            // callback also observes the Job state and returns false to abort loading.
            try { engine.interrupt() } catch (_: Exception) { }
        }
    }

    private fun load(id: String, path: String, context: Int, threads: Int, gpuLayers: Int) {
        if (path.isBlank()) { event(id, "error", message = "模型路径为空"); return }
        if (loadedPath == path) {
            event(id, "modelLoaded", true, "模型已经在内存中，无需重复加载：${loadedName ?: File(path).name}")
            event(id, "complete", text = "模型已就绪")
            return
        }
        if (activeLoadId != null) {
            event(id, "error", message = "已有模型正在加载，请等待完成或取消后再试")
            return
        }
        cancelActiveChats("模型切换：正在停止当前生成")
        activeLoadId = id
        val task = scope.launch(start = CoroutineStart.LAZY) {
            val loadJob = coroutineContext[Job]
            try {
                val modelFile = File(path)
                if (!modelFile.isFile || modelFile.length() < 4L) throw IllegalArgumentException("模型文件不存在或不完整")
                val memoryManager = activity.getSystemService(ActivityManager::class.java)
                    ?: throw IllegalStateException("无法获取系统内存信息")
                val memory = ActivityManager.MemoryInfo()
                memoryManager.getMemoryInfo(memory)
                val availableMb = memory.availMem / (1024L * 1024L)
                val modelMb = modelFile.length() / (1024L * 1024L)
                val ctx = context.coerceIn(1024, 8192)
                val estimatedMb = modelMb + 700L + (ctx * 0.35).toLong()
                event(id, "memoryEstimate", message = "模型约 ${modelMb} MB；加载额外内存估算约 ${estimatedMb} MB；系统可用 ${availableMb} MB")
                if (availableMb < estimatedMb + 400L) event(id, "memoryWarning", message = "内存可能不足：建议关闭后台应用、降低上下文长度后再加载。估算仅供参考。")
                saveSettings(JSONObject().put("context", ctx).put("threads", threads.coerceIn(0, 8)).put("gpuLayers", gpuLayers.coerceIn(0, 32)))
                event(id, "status", message = "正在准备引擎…（CPU线程 ${threads.coerceIn(0, 8)}；GPU卸载 ${gpuLayers.coerceIn(0, 32)} 层）")
                engineMutex.withLock {
                    withContext(Dispatchers.IO) {
                        engine.free()
                        loadedPath = null
                        loadedName = null
                        try {
                            engine.load(
                                path = path, nGpuLayers = gpuLayers.coerceIn(0, 32), nCtx = ctx, nThreads = threads.coerceIn(0, 8),
                                onProgress = object : com.tensai.llamakt.LoadProgressCallback {
                                    override fun onProgress(progress: Float): Boolean {
                                        event(id, "loadProgress", message = "读取模型权重 ${((progress.coerceIn(0f, 1f) * 100).toInt())}%", text = progress.toString())
                                        // JNI loading is not coroutine-cooperative. Returning false lets the
                                        // native loader abort when the user cancels or another operation supersedes it.
                                        return !closing && loadJob?.isActive == true
                                    }
                                    override fun onStage(stage: Int) {
                                        val stageName = when (stage) {
                                            0 -> "正在读取模型权重…"
                                            1 -> "正在分配上下文与缓存…"
                                            2 -> "正在进行首次预热…"
                                            3 -> "模型准备完成"
                                            else -> "模型加载阶段 $stage"
                                        }
                                        event(id, "loadStage", message = stageName, text = stage.toString())
                                    }
                                }
                            )
                        } catch (loadError: Throwable) {
                            // Failed/cancelled native loads may leave partial native state.
                            runCatching { engine.free() }
                            loadedPath = null
                            loadedName = null
                            if (gpuLayers > 0 && loadJob?.isActive == true && !closing) {
                                event(id, "status", message = "GPU后端加载失败，自动改用CPU模式重试…")
                                try {
                                    engine.load(
                                        path = path, nGpuLayers = 0, nCtx = ctx, nThreads = threads.coerceIn(0, 8),
                                        onProgress = object : com.tensai.llamakt.LoadProgressCallback {
                                            override fun onProgress(progress: Float): Boolean {
                                                event(id, "loadProgress", message = "CPU模式读取模型 ${((progress.coerceIn(0f, 1f) * 100).toInt())}%", text = progress.toString())
                                                return !closing && loadJob?.isActive == true
                                            }
                                            override fun onStage(stage: Int) {
                                                event(id, "loadStage", message = when(stage) {
                                                    0 -> "CPU模式正在读取权重…"
                                                    1 -> "CPU模式正在分配缓存…"
                                                    2 -> "CPU模式首次预热…"
                                                    3 -> "CPU模式准备完成"
                                                    else -> "CPU加载阶段 $stage"
                                                }, text = stage.toString())
                                            }
                                        }
                                    )
                                    event(id, "status", message = "GPU失败，CPU模式已成功加载。可先使用CPU运行。")
                                } catch (cpuError: Throwable) {
                                    runCatching { engine.free() }
                                    loadedPath = null
                                    loadedName = null
                                    throw cpuError
                                }
                            } else {
                                throw loadError
                            }
                        }
                    }
                    loadedPath = path
                    loadedName = modelFile.name
                    prefs.edit().putString("last_model_path", path)
                        .putInt("context", ctx).putInt("threads", threads.coerceIn(0, 8))
                        .putInt("gpuLayers", gpuLayers.coerceIn(0, 32)).apply()
                }
                val backend = try { engine.activeBackend() } catch (_: Exception) { "未知" }
                event(id, "modelLoaded", true, "模型已加载：$loadedName；实际后端：$backend")
                event(id, "complete", text = "加载成功")
            } catch (e: CancellationException) {
                loadedPath = null
                loadedName = null
                if (!closing) event(id, "cancelled", message = "模型加载已取消")
            } catch (e: OutOfMemoryError) {
                loadedPath = null
                loadedName = null
                event(id, "modelLoaded", false, "模型加载失败")
                event(id, "error", message = "加载失败：手机内存不足。请降低上下文或关闭后台应用后重试。")
            } catch (e: Exception) {
                val detail = if (e is IllegalArgumentException) e.message ?: "模型参数或文件无效"
                    else "${e.javaClass.simpleName}: ${e.message ?: "未知错误"}"
                event(id, "modelLoaded", false, "模型加载失败")
                val nativeDetail = try { LlamaEngine.lastLoadError().take(500) } catch (_: Exception) { "" }
                event(id, "error", message = "加载失败：$detail${if (nativeDetail.isNotBlank()) "\n原生诊断：$nativeDetail" else ""}")
            } finally {
                jobs.remove(id)
                if (activeLoadId == id) activeLoadId = null
            }
        }
        jobs[id] = task
        task.start()
    }

    private fun unload(id: String) {
        cancelActiveLoad("正在卸载模型，加载已停止")
        cancelActiveChats("正在卸载模型，生成已停止")
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                engineMutex.withLock {
                    withContext(Dispatchers.IO) { engine.free() }
                    loadedPath = null
                    loadedName = null
                }
                event(id, "modelLoaded", false, "模型已卸载")
                event(id, "complete", text = "已卸载")
            } catch (e: Exception) {
                event(id, "error", message = "卸载失败：${e.message ?: e.javaClass.simpleName}")
            } finally { jobs.remove(id) }
        }
        jobs[id] = task
        task.start()
    }

    private fun chat(id: String, rawMessages: JSONArray, params: JSONObject) {
        if (loadedPath == null) { event(id, "error", message = "请先加载 GGUF 模型"); return }
        if (activeChatId != null) {
            event(id, "error", message = "当前已有生成任务，请等待完成或先停止生成")
            return
        }
        val messages = (0 until rawMessages.length()).mapNotNull { i ->
            rawMessages.optJSONObject(i)?.let { obj ->
                val role = obj.optString("role", "user")
                val content = obj.optString("content", "")
                if (role in setOf("system", "user", "assistant") && content.isNotBlank() && content.length <= 20000)
                    ChatMessage(role, content) else null
            }
        }.takeLast(48)
        if (messages.isEmpty()) { event(id, "error", message = "没有有效的对话内容"); return }
        val sampling = SamplingParams(
            nPredict = params.optInt("maxTokens", 1024).coerceIn(32, 2048),
            temperature = params.optDouble("temperature", 0.85).toFloat().coerceIn(0f, 2f)
        )
        activeChatId = id
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val full = StringBuilder()
            try {
                engineMutex.withLock {
                    if (loadedPath == null) throw IllegalStateException("模型已卸载，请重新加载")
                    event(id, "status", message = "正在生成…")
                    engine.chat(messages, sampling, enableThinking = false).collect { token ->
                        full.append(token)
                        event(id, "token", token = token)
                    }
                }
                event(id, "complete", text = full.toString())
            } catch (e: CancellationException) {
                event(id, "cancelled", message = "已停止生成")
            } catch (e: OutOfMemoryError) {
                event(id, "error", message = "推理内存不足。建议缩短上下文或减少生成长度。")
            } catch (e: Exception) {
                event(id, "error", message = "推理失败：${e.message ?: e.javaClass.simpleName}")
            } finally {
                if (activeChatId == id) activeChatId = null
                jobs.remove(id)
            }
        }
        jobs[id] = job
        job.start()
    }

    fun selectedModel(id: String, path: String, name: String, bytes: Long) {
        prefs.edit().putString("last_model_path", path).apply()
        event(id, "modelSelected", uri = path, name = name, message = "已保存模型：$name（${bytes / (1024 * 1024)} MB）")
        event(id, "complete", text = name)
    }

    fun close() {
        closing = true
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        backupExportBuffers.clear()
        try { engine.interrupt() } catch (_: Exception) { }
        // Do not skip free when the mutex is busy: wait on a separate scope after the
        // cancelled decode/load has left the critical section.
        cleanupScope.launch {
            try {
                engineMutex.withLock { engine.free() }
            } catch (_: Exception) { }
            loadedPath = null
            loadedName = null
            activeChatId = null
            activeLoadId = null
            cleanupScope.coroutineContext[Job]?.cancel()
        }
    }

    fun event(id: String, type: String, loaded: Boolean? = null, message: String? = null, text: String? = null, token: String? = null, uri: String? = null, name: String? = null) {
        val obj = JSONObject().put("id", id).put("type", type)
        if (loaded != null) obj.put("loaded", loaded)
        if (message != null) obj.put("message", message)
        if (text != null) obj.put("text", text)
        if (token != null) obj.put("token", token)
        if (uri != null) obj.put("uri", uri)
        if (name != null) obj.put("name", name)
        val js = "window.dispatchEvent(new CustomEvent('WumingNativeAIEvent',{detail:${obj}}));"
        web.post { if (!closing) web.evaluateJavascript(js, null) }
    }
}