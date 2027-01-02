package com.ultron.phone

import android.app.Activity
import android.app.ActivityManager
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Channel
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.runBlocking

@InvokeArg
class CloudArgs {
    var url: String = ""
    var key: String = ""
    var body: String = ""
    lateinit var onData: Channel
}

@InvokeArg
class Turn {
    var role: String = ""
    var text: String = ""
}

@InvokeArg
class GemmaArgs {
    var system: String = ""
    var turns: Array<Turn> = emptyArray()
    var ask: String = ""
    var image: String = "" // base64 JPEG
    lateinit var onData: Channel
}

@InvokeArg
class GemmaGetArgs {
    var model: String = "gemma4"
}

@InvokeArg
class OpenArgs {
    var page: String = ""
}

@InvokeArg
class VaultArgs {
    var data: String = ""
}

/**
 * Roohu's brain on the phone, without the PC.
 * cloud: a chat request to an AI service that refuses calls from web pages (no CORS),
 *   only the ones listed in CLOUDS. Answers line by line.
 * gemma: Google's Gemma, running on this phone (LiteRT-LM). Nothing leaves the phone.
 * gemmawarm: loads it before you ask, so the first answer comes sooner.
 * gemmaget / gemmastatus / gemmadelete: its one-time download, by Android's own
 *   DownloadManager (goes on in the background, resumes), checked before use.
 * open / paste: the key pages in the browser, and the key you copied there.
 */
@TauriPlugin
class BrainPlugin(private val activity: Activity) : Plugin(activity) {
    companion object {
        @Volatile var active: BrainPlugin? = null

        private val CLOUDS = setOf("integrate.api.nvidia.com", "api.anthropic.com", "api.z.ai", "openrouter.ai", "generativelanguage.googleapis.com", "api.openai.com")
        private val PAGES = mapOf(
            "openrouter" to "https://openrouter.ai/settings/keys",
            "nvidia" to "https://build.nvidia.com/settings/api-keys",
            "google" to "https://aistudio.google.com/apikey",
            "claude" to "https://platform.claude.com/settings/keys",
            "openai" to "https://platform.openai.com/api-keys",
            "star" to "https://github.com/roohukhan01-designer/RoohuApp-updated",
            "problem" to "https://github.com/roohukhan01-designer/RoohuApp-updated/issues/new",
            "releases" to "https://github.com/roohukhan01-designer/RoohuApp-updated/releases",
            "privacy" to "https://github.com/roohukhan01-designer/RoohuApp-updated#privacy",
            "credits" to "https://github.com/roohukhan01-designer/RoohuApp-updated/blob/main/android/CREDITS.md",
        )
        private const val GEMMA4_URL = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/c6a1202a829ddd234650c1adaebfa7215c935c8b/gemma-4-E2B-it.litertlm"
        private const val GEMMA4_SIZE = 2_481_831_936L
        private const val GEMMA4_SHA256 = "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415"
        private const val GEMMA3_URL = "https://huggingface.co/zendevvv/odoko-gemma3-1b/resolve/e99e6e5/Gemma3-1B-IT_multi-prefill-seq_q4_ekv4096.litertlm"
        private const val GEMMA3_SIZE = 584_417_280L
        private const val GEMMA3_SHA256 = "1325ae366d31950f137c9c357b9fa89448b176d76998180c08ceaca78bba98be"
        private const val MODEL = "model"
        private const val ID = "download"
        private const val FAILED = "failed"
        private const val DL_STATE = "download_state"
        private const val DL_BYTES = "download_bytes"
        private const val DL_TOTAL = "download_total"
        private const val DL_ERROR = "download_error"
        private const val GPU_STRIKES = "gpu_strikes"
        private const val VAULT_ALIAS = "com.ultron.phone.vault"
        private const val VAULT_IV = "iv"
        private const val VAULT_CT = "ct"
    }

    init { active = this }

    private val work = Executors.newCachedThreadPool()
    @Volatile private var stopNow: () -> Unit = {}
    @Volatile private var pilotStopNow: () -> Unit = {}

    private fun text(channel: Channel, text: String) = channel.send(JSObject().apply { put("text", text) })
    /** Sent through the channel, not as the command's result: that one may overtake the last words. */
    private fun end(channel: Channel) = channel.send(JSObject().apply { put("end", true) })

    // ---------------------------------------------------------------- cloud
    @Command
    fun cloud(invoke: Invoke) {
        val args = invoke.parseArgs(CloudArgs::class.java)
        val uri = Uri.parse(args.url)
        if (uri.scheme != "https" || uri.authority !in CLOUDS || uri.path?.endsWith("/chat/completions") != true)
            return invoke.reject("Not an AI service Roohu knows")
        work.execute {
            var c: HttpURLConnection? = null
            try {
                c = URL(args.url).openConnection() as HttpURLConnection
                val conn = c
                stopNow = { work.execute { conn.disconnect() } }
                conn.instanceFollowRedirects = false // the key goes nowhere else
                conn.connectTimeout = 10_000
                conn.readTimeout = 30_000
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Authorization", "Bearer ${args.key}")
                conn.outputStream.use { it.write(args.body.toByteArray()) }
                if (conn.responseCode != 200) return@execute invoke.reject("${conn.responseCode}")
                conn.inputStream.bufferedReader().forEachLine { if (it.isNotEmpty()) text(args.onData, it) }
                end(args.onData)
                invoke.resolve()
            } catch (e: Exception) {
                invoke.reject(e.javaClass.simpleName) // never the message: it may hold the address
            } finally {
                c?.disconnect()
            }
        }
    }

    @Command
    fun aistop(invoke: Invoke) {
        stopNow()
        invoke.resolve()
    }

    // ---------------------------------------------------------------- gemma
    private val prefs = activity.getSharedPreferences("gemma", Context.MODE_PRIVATE)
    private val selectedModel get() = prefs.getString(MODEL, "gemma4") ?: "gemma4"
    private val model get() = File(activity.getExternalFilesDir(null), if (selectedModel == "gemma3-1b") "gemma3-1b.litertlm" else "gemma.litertlm")
    private val modelSize get() = if (selectedModel == "gemma3-1b") GEMMA3_SIZE else GEMMA4_SIZE
    private val modelSha get() = if (selectedModel == "gemma3-1b") GEMMA3_SHA256 else GEMMA4_SHA256
    private val modelUrl get() = if (selectedModel == "gemma3-1b") GEMMA3_URL else GEMMA4_URL
    private val part get() = File(activity.getExternalFilesDir(null), if (selectedModel == "gemma3-1b") "gemma3-1b.part" else "gemma4.part")
    private fun clearParts() {
        activity.getExternalFilesDir(null)?.let { dir ->
            listOf("gemma.part", "gemma4.part", "gemma3-1b.part").forEach { File(dir, it).delete() }
        }
    }
    @Volatile private var downloadRunning = false
    @Volatile private var cancelDownload = false
    @Volatile private var downloadConnection: HttpURLConnection? = null
    private val lock = Any()
    private var engine: Engine? = null
    private var onGpu = false
    @Volatile private var checking = false
    @Volatile private var engineStatus = "not_loaded"
    @Volatile private var engineError: String? = null

    /**
     * The graphics chip is faster, but a bad driver can crash the whole app. Each risky step
     * counts a strike first and clears it when it ends well; after two in a row (crashes, not
     * just you closing the app once) the processor does the work.
     */
    private fun strike() = prefs.edit().putInt(GPU_STRIKES, prefs.getInt(GPU_STRIKES, 0) + 1).commit()
    private fun clearStrikes() { if (prefs.getInt(GPU_STRIKES, 0) != 0) prefs.edit().putInt(GPU_STRIKES, 0).apply() }

    private fun engine(): Engine {
        engine?.let { return it }
        engineStatus = "loading"
        engineError = null
        fun start(b: Backend) = Engine(
            EngineConfig(model.path, b, visionBackend = b, maxNumTokens = 4096, cacheDir = activity.cacheDir.path)
        ).also { it.initialize() }
        if (prefs.getInt(GPU_STRIKES, 0) < 2) {
            strike()
            try {
                return start(Backend.GPU()).also { engine = it; onGpu = true; engineStatus = "loaded_gpu"; clearStrikes() }
            } catch (_: Throwable) { noGpu() } // no usable graphics chip: the processor below
        }
        return start(Backend.CPU()).also { engine = it; onGpu = false; engineStatus = "loaded_cpu" }
    }

    private fun noGpu() = prefs.edit().putInt(GPU_STRIKES, 2).commit()

    @Command
    fun gemmawarm(invoke: Invoke) {
        if (model.exists()) work.execute {
            try { synchronized(lock) { engine() } } catch (e: Throwable) { engineStatus = "failed"; engineError = "${e.javaClass.simpleName}: ${e.message ?: "Engine initialization failed"}".take(240); Log.w("Roohu", "Gemma", e) }
        }
        invoke.resolve()
    }

    @Command
    fun gemma(invoke: Invoke) {
        val args = invoke.parseArgs(GemmaArgs::class.java)
        if (!model.exists()) return invoke.reject("Gemma is not on this phone yet")
        work.execute {
            var stopped = false
            var spoke = false
            stopNow = { stopped = true } // Stop works while the model is still loading, too
            try {
                fun reply() = synchronized(lock) {
                    val chat = ConversationConfig(
                        systemInstruction = Contents.of(args.system),
                        initialMessages = args.turns.map { if (it.role == "assistant") Message.model(it.text) else Message.user(it.text) },
                        samplerConfig = SamplerConfig(topK = 40, topP = 0.95, temperature = 0.6),
                    )
                    engine().createConversation(chat).use { c ->
                        stopNow = { stopped = true; c.cancelProcess() }
                        if (stopped) throw InterruptedException()
                        val ask = buildList {
                            if (args.image.isNotEmpty()) {
                if (selectedModel == "gemma3-1b") throw IllegalArgumentException("Gemma 3 1B is text-only. Add a vision-capable AI key to understand pictures.")
                add(Content.ImageBytes(Base64.decode(args.image, Base64.DEFAULT)))
            }
                            add(Content.Text(args.ask))
                        }
                        if (onGpu) strike()
                        runBlocking {
                            c.sendMessageAsync(Contents.of(ask)).collect {
                                if (!spoke && onGpu) clearStrikes()
                                spoke = true
                                text(args.onData, it.toString())
                            }
                        }
                        stopNow = {}
                    }
                }
                try {
                    reply()
                } catch (e: Throwable) {
                    if (stopped || spoke || !onGpu) throw e
                    // The graphics chip loaded it but can't run it: once more, on the processor.
                    Log.w("Roohu", "Gemma on the graphics chip", e)
                    synchronized(lock) { noGpu(); engine?.close(); engine = null }
                    reply()
                }
                end(args.onData)
                invoke.resolve()
            } catch (e: Throwable) {
                if (stopped && onGpu) clearStrikes() // you stopped it, it didn't crash
                engineStatus = "failed"
                engineError = "${e.javaClass.simpleName}: ${e.message ?: "Inference failed"}".take(240)
                Log.w("Roohu", "Gemma", e)
                invoke.reject(if (stopped) "Stopped" else e.message?.takeIf { it.startsWith("Gemma 3 1B is text-only") } ?: "Gemma couldn’t run on this phone. Close other apps and try again, or add a free AI key.")
            }
        }
    }

    /** Local-only Pilot inference. The phone screenshot never leaves LiteRT-LM. */
    fun answerPilot(system: String, user: String, image: String?): String {
        if (selectedModel != "gemma4")
            throw IllegalStateException("Offline Pilot needs Gemma 4 E2B; Gemma 3 1B is text-only.")
        if (!model.exists()) throw IllegalStateException("Download Gemma 4 E2B first.")

        var stopped = false
        var spoke = false
        val output = StringBuilder()
        pilotStopNow = { stopped = true }

        fun reply() = synchronized(lock) {
            val chat = ConversationConfig(
                systemInstruction = Contents.of(system),
                samplerConfig = SamplerConfig(topK = 40, topP = 0.95, temperature = 0.2),
            )
            engine().createConversation(chat).use { conversation ->
                pilotStopNow = { stopped = true; conversation.cancelProcess() }
                if (stopped) throw InterruptedException()
                val ask = buildList {
                    if (!image.isNullOrBlank()) {
                        add(Content.ImageBytes(Base64.decode(image, Base64.DEFAULT)))
                    }
                    add(Content.Text(user))
                }
                if (onGpu) strike()
                runBlocking {
                    conversation.sendMessageAsync(Contents.of(ask)).collect {
                        if (!spoke && onGpu) clearStrikes()
                        spoke = true
                        output.append(it.toString())
                    }
                }
                pilotStopNow = {}
            }
        }

        try {
            try {
                reply()
            } catch (e: Throwable) {
                if (stopped || spoke || !onGpu) throw e
                Log.w("Roohu", "Gemma Pilot on graphics chip", e)
                synchronized(lock) { noGpu(); engine?.close(); engine = null }
                reply()
            }
            val result = output.toString()
                .replace(Regex("(?s)<think>.*?</think>"), "")
                .trim()
            if (result.isEmpty()) throw IllegalStateException("Gemma returned no Pilot commands.")
            return result
        } catch (e: Throwable) {
            engineStatus = "failed"
            engineError = "${e.javaClass.simpleName}: ${e.message ?: "Pilot inference failed"}".take(240)
            throw e
        } finally {
            pilotStopNow = {}
        }
    }

    fun stopPilot() = pilotStopNow()

    @Command
    fun gemmaget(invoke: Invoke) {
        val args = invoke.parseArgs(GemmaGetArgs::class.java)
        if (args.model !in setOf("gemma4", "gemma3-1b")) return invoke.reject("Unknown Gemma model")
        val dir = activity.getExternalFilesDir(null) ?: return invoke.reject("This phone has no storage for it")
        synchronized(lock) {
            if (downloadRunning) return invoke.reject("A model download is already running.")
            if (engine != null) { engine?.close(); engine = null }
            engineStatus = "not_loaded"
            engineError = null
        }
        if (!prefs.edit().putString(MODEL, args.model).commit()) return invoke.reject("Could not save the selected model.")
        val required = if (args.model == "gemma3-1b") GEMMA3_SIZE else GEMMA4_SIZE
        val target = File(dir, if (args.model == "gemma3-1b") "gemma3-1b.litertlm" else "gemma.litertlm")
        val partial = File(dir, if (args.model == "gemma3-1b") "gemma3-1b.part" else "gemma4.part")
        if (target.exists()) target.delete()
        val remaining = (required - partial.length()).coerceAtLeast(0L)
        if (dir.usableSpace < remaining + 150_000_000L) return invoke.reject("Not enough free storage. Roohu needs space for the remaining model download.")
        cancelDownload = false
        downloadRunning = true
        prefs.edit().putString(DL_STATE, "loading").putLong(DL_BYTES, partial.length()).putLong(DL_TOTAL, required).remove(DL_ERROR).remove(FAILED).commit()
        val url = if (args.model == "gemma3-1b") GEMMA3_URL else GEMMA4_URL
        val expectedSha = if (args.model == "gemma3-1b") GEMMA3_SHA256 else GEMMA4_SHA256
        work.execute {
            try {
                downloadModel(url, partial, required)
                if (partial.length() != required) throw IOException("The model download is incomplete. Tap Download again to resume.")
                checking = true
                val actualSha = try { sha256(partial) } finally { checking = false }
                if (actualSha != expectedSha) {
                    partial.delete()
                    throw IOException("The model checksum did not match. The damaged file was discarded; tap Download to start again.")
                }
                if (target.exists() && !target.delete()) throw IOException("Could not replace the previous model file.")
                if (!partial.renameTo(target)) throw IOException("Download verified, but Android could not save the final model file.")
                prefs.edit().putString(DL_STATE, "ready").putLong(DL_BYTES, required).putLong(DL_TOTAL, required).remove(DL_ERROR).commit()
            } catch (e: Exception) {
                val message = if (cancelDownload) "Download paused. Tap Download again to resume." else (e.message ?: "Network download failed.")
                prefs.edit().putString(DL_STATE, "failed").putLong(DL_BYTES, partial.length()).putLong(DL_TOTAL, required).putString(DL_ERROR, message).commit()
                Log.w("Roohu", "Gemma download", e)
            } finally {
                downloadConnection?.disconnect()
                downloadConnection = null
                downloadRunning = false
            }
        }
        invoke.resolve()
    }

    /** Stream large Xet/Hugging Face files directly; retain partial bytes and resume with HTTP Range. */
    private fun downloadModel(url: String, partial: File, expectedSize: Long) {
        var attempt = 0
        while (attempt < 3) {
            if (cancelDownload) throw IOException("Download cancelled")
            val offset = partial.length()
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 30_000
                    readTimeout = 45_000
                    requestMethod = "GET"
                    useCaches = false
                    setRequestProperty("User-Agent", "Roohu-Android/2.1 (LiteRT-LM model downloader)")
                    setRequestProperty("Accept", "application/octet-stream")
                    setRequestProperty("Accept-Encoding", "identity")
                    if (offset > 0L) setRequestProperty("Range", "bytes=$offset-")
                }
                downloadConnection = connection
                val code = connection.responseCode
                if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) throw IOException("Model host returned HTTP $code.")
                val append = code == HttpURLConnection.HTTP_PARTIAL
                if (append) {
                    val range = connection.getHeaderField("Content-Range")
                    val match = Regex("bytes (\\d+)-(\\d+)/(\\d+|\\*)").find(range ?: "") ?: throw IOException("Model host returned an invalid resume response.")
                    if (match.groupValues[1].toLong() != offset) throw IOException("Model host resumed at the wrong byte. Retry the download.")
                    val total = match.groupValues[3].toLongOrNull() ?: expectedSize
                    if (total != expectedSize) throw IOException("Model size does not match the expected model.")
                } else {
                    if (offset > 0L) partial.delete()
                    val length = connection.contentLengthLong
                    if (length > 0L && length != expectedSize) throw IOException("Model host returned an unexpected file size.")
                }
                connection.inputStream.use { input ->
                    FileOutputStream(partial, append).use { output ->
                        val buffer = ByteArray(1024 * 1024)
                        var sinceUpdate = 0L
                        while (true) {
                            if (cancelDownload) throw IOException("Download cancelled")
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            sinceUpdate += count
                            if (sinceUpdate >= 1024 * 1024) {
                                output.flush()
                                prefs.edit().putLong(DL_BYTES, partial.length()).apply()
                                sinceUpdate = 0L
                            }
                        }
                        output.fd.sync()
                    }
                }
                prefs.edit().putLong(DL_BYTES, partial.length()).putLong(DL_TOTAL, expectedSize).apply()
                if (partial.length() == expectedSize) return
                throw IOException("Download ended early (${partial.length()} of $expectedSize bytes). Retrying from the saved point.")
            } catch (e: Exception) {
                if (cancelDownload) throw IOException("Download paused.")
                attempt++
                if (attempt >= 3) throw e
                try { Thread.sleep(1500L * attempt) } catch (_: InterruptedException) { throw IOException("Download paused.") }
            } finally {
                connection?.disconnect()
                if (downloadConnection === connection) downloadConnection = null
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** The setup screen polls this once a second; bytes come from the actual file on disk. */
    @Command
    fun gemmastatus(invoke: Invoke) {
        val out = JSObject()
        val ram = ActivityManager.MemoryInfo().also {
            (activity.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it)
        }.totalMem
        out.put("lowMemory", ram < 5_500_000_000)
        out.put("model", selectedModel)
        out.put("engineStatus", engineStatus)
        engineError?.let { out.put("engineError", it) }
        val expected = modelSize
        val bytes = if (model.exists()) expected else part.length()
        val state = when {
            model.exists() -> "ready"
            checking -> "checking"
            downloadRunning -> "loading"
            prefs.getString(DL_STATE, "none") == "loading" -> "failed"
            else -> prefs.getString(DL_STATE, "none") ?: "none"
        }
        out.put("state", state)
        out.put("downloadedBytes", bytes)
        out.put("totalBytes", expected)
        out.put("done", if (expected > 0L) bytes.toDouble() / expected else 0.0)
        prefs.getString(DL_ERROR, null)?.let { out.put("downloadError", it) }
        invoke.resolve(out)
    }

    @Command
    fun gemmadelete(invoke: Invoke) {
        cancelDownload = true
        downloadConnection?.disconnect()
        work.execute {
            while (downloadRunning) Thread.sleep(100)
            synchronized(lock) {
                engine?.close()
                engine = null
                engineStatus = "not_loaded"
                engineError = null
                clearParts()
                model.delete()
                File(activity.getExternalFilesDir(null), "gemma3-1b.litertlm").delete()
                prefs.edit().clear().commit()
            }
            invoke.resolve()
        }
    }

    // ------------------------------------------------------- getting a key
    @Command
    fun open(invoke: Invoke) {
        val url = PAGES[invoke.parseArgs(OpenArgs::class.java).page] ?: return invoke.reject("Unknown page")
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            invoke.resolve()
        } catch (_: Exception) {
            invoke.reject("No browser on this phone. Open $url on another device.")
        }
    }

    /** Only when you tap Paste (Android shows its own notice too). */
    @Command
    fun paste(invoke: Invoke) {
        activity.runOnUiThread {
            val clip = (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
            val out = JSObject()
            out.put("text", clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(activity)?.toString() ?: "")
            invoke.resolve(out)
        }
    }

    // ------------------------------------------------------- encrypted key vault
    private val vaultPrefs by lazy { activity.getSharedPreferences("ultron_vault", Context.MODE_PRIVATE) }
    private val vaultLock = Any()

    private fun vaultKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(VAULT_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(VAULT_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    @Command
    fun vaultget(invoke: Invoke) {
        work.execute {
            synchronized(vaultLock) {
                val out = JSObject()
                try {
                    val ivB64 = vaultPrefs.getString(VAULT_IV, null)
                    val ctB64 = vaultPrefs.getString(VAULT_CT, null)
                    if (ivB64.isNullOrEmpty() || ctB64.isNullOrEmpty()) {
                        out.put("data", "")
                    } else {
                        val iv = Base64.decode(ivB64, Base64.NO_WRAP)
                        val ct = Base64.decode(ctB64, Base64.NO_WRAP)
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, vaultKey(), GCMParameterSpec(128, iv))
                        out.put("data", String(cipher.doFinal(ct), Charsets.UTF_8))
                    }
                    invoke.resolve(out)
                } catch (e: Exception) {
                    Log.w("Roohu", "Vault read", e)
                    out.put("data", "")
                    invoke.resolve(out)
                }
            }
        }
    }

    @Command
    fun vaultset(invoke: Invoke) {
        val args = invoke.parseArgs(VaultArgs::class.java)
        work.execute {
            synchronized(vaultLock) {
                try {
                    if (args.data.isEmpty()) {
                        vaultPrefs.edit().clear().commit()
                    } else {
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.ENCRYPT_MODE, vaultKey())
                        val ct = cipher.doFinal(args.data.toByteArray(Charsets.UTF_8))
                        vaultPrefs.edit()
                            .putString(VAULT_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                            .putString(VAULT_CT, Base64.encodeToString(ct, Base64.NO_WRAP))
                            .commit()
                    }
                    invoke.resolve()
                } catch (e: Exception) {
                    Log.w("Roohu", "Vault write", e)
                    invoke.reject(e.javaClass.simpleName)
                }
            }
        }
    }

    override fun onDestroy() {
        if (onGpu) clearStrikes() // closed, not crashed
        work.execute { synchronized(lock) { engine?.close(); engine = null } }
        super.onDestroy()
    }

}
