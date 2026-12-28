package com.ultron.phone

import android.app.Activity
import android.app.ActivityManager
import android.app.DownloadManager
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
    private val work = Executors.newCachedThreadPool()
    @Volatile private var stopNow: () -> Unit = {}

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
    private val downloads = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    private val selectedModel get() = prefs.getString(MODEL, "gemma4") ?: "gemma4"
    private val model get() = File(activity.getExternalFilesDir(null), if (selectedModel == "gemma3-1b") "gemma3-1b.litertlm" else "gemma.litertlm")
    private val modelSize get() = if (selectedModel == "gemma3-1b") GEMMA3_SIZE else GEMMA4_SIZE
    private val modelSha get() = if (selectedModel == "gemma3-1b") GEMMA3_SHA256 else GEMMA4_SHA256
    private val modelUrl get() = if (selectedModel == "gemma3-1b") GEMMA3_URL else GEMMA4_URL
    /** Android may save it as gemma-1.part, after a restart for example: clear them all, or 2.5 GB stays behind. */
    private fun clearParts() = activity.getExternalFilesDir(null)?.listFiles { f -> f.name.endsWith(".part") }?.forEach { it.delete() }
    private val lock = Any()
    private var engine: Engine? = null
    private var onGpu = false
    @Volatile private var checking = false

    /**
     * The graphics chip is faster, but a bad driver can crash the whole app. Each risky step
     * counts a strike first and clears it when it ends well; after two in a row (crashes, not
     * just you closing the app once) the processor does the work.
     */
    private fun strike() = prefs.edit().putInt(GPU_STRIKES, prefs.getInt(GPU_STRIKES, 0) + 1).commit()
    private fun clearStrikes() { if (prefs.getInt(GPU_STRIKES, 0) != 0) prefs.edit().putInt(GPU_STRIKES, 0).apply() }

    private fun engine(): Engine {
        engine?.let { return it }
        fun start(b: Backend) = Engine(
            EngineConfig(model.path, b, visionBackend = b, maxNumTokens = 4096, cacheDir = activity.cacheDir.path)
        ).also { it.initialize() }
        if (prefs.getInt(GPU_STRIKES, 0) < 2) {
            strike()
            try {
                return start(Backend.GPU()).also { engine = it; onGpu = true; clearStrikes() }
            } catch (_: Throwable) { noGpu() } // no usable graphics chip: the processor below
        }
        return start(Backend.CPU()).also { engine = it; onGpu = false }
    }

    private fun noGpu() = prefs.edit().putInt(GPU_STRIKES, 2).commit()

    @Command
    fun gemmawarm(invoke: Invoke) {
        if (model.exists()) work.execute {
            try { synchronized(lock) { engine() } } catch (e: Throwable) { Log.w("Roohu", "Gemma", e) }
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
                Log.w("Roohu", "Gemma", e) // the engine's own words help nobody on screen
                invoke.reject(if (stopped) "Stopped" else e.message?.takeIf { it.startsWith("Gemma 3 1B is text-only") } ?: "Gemma couldn’t run on this phone. Close other apps and try again, or add a free AI key.")
            }
        }
    }

    @Command
    fun gemmaget(invoke: Invoke) {
        val args = invoke.parseArgs(GemmaGetArgs::class.java)
        if (args.model !in setOf("gemma4", "gemma3-1b")) return invoke.reject("Unknown Gemma model")
        val dir = activity.getExternalFilesDir(null) ?: return invoke.reject("This phone has no storage for it")
        downloads.remove(prefs.getLong(ID, -1))
        clearParts()
        val required = if (args.model == "gemma3-1b") GEMMA3_SIZE else GEMMA4_SIZE
        val url = if (args.model == "gemma3-1b") GEMMA3_URL else GEMMA4_URL
        if (dir.usableSpace < required + 300_000_000) return invoke.reject("Not enough free storage. Clear space and try again.")
        synchronized(lock) {
            engine?.close()
            engine = null
        }
        if (!prefs.edit().putString(MODEL, args.model).commit()) return invoke.reject("Could not save the selected model.")
        val r = DownloadManager.Request(Uri.parse(url))
            .setTitle("Gemma for Roohu")
            .setDescription("Downloading the verified on-device AI model")
            .setMimeType("application/octet-stream")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(activity, null, "gemma.part")
            .setAllowedOverMetered(true) // The user explicitly started this download; Android may classify Wi-Fi hotspots as metered.
            .setAllowedOverRoaming(false)
            .addRequestHeader("User-Agent", "Roohu-Android/2.0 (LiteRT-LM model download)")
        val id = downloads.enqueue(r)
        // Persist the new ID only after Android accepts the request.
        if (!prefs.edit().putLong(ID, id).remove(GPU_STRIKES).remove(FAILED).commit()) {
            downloads.remove(id)
            return invoke.reject("Could not save the download state. Check phone storage and try again.")
        }
        invoke.resolve()
    }

    /** The setup screen asks this once a second while it shows. */
    @Command
    fun gemmastatus(invoke: Invoke) {
        val out = JSObject()
        val ram = ActivityManager.MemoryInfo().also {
            (activity.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it)
        }.totalMem
        out.put("lowMemory", ram < 5_500_000_000) // phones sold as "6 GB" report a little less
        out.put("done", 0)
        out.put("model", selectedModel)
        out.put("state", when {
            model.exists() -> "ready"
            checking -> "checking"
            else -> downloads.query(DownloadManager.Query().setFilterById(prefs.getLong(ID, -1))).use { q ->
                fun num(column: String) = q.getLong(q.getColumnIndexOrThrow(column))
                if (!q.moveToFirst()) return@use if (prefs.getBoolean(FAILED, false)) "failed" else "none"
                val downloaded = num(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val total = num(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                out.put("done", if (total > 0) downloaded.toDouble() / total else downloaded.toDouble() / modelSize)
                out.put("downloadedBytes", downloaded)
                out.put("totalBytes", if (total > 0) total else modelSize)
                val status = num(DownloadManager.COLUMN_STATUS).toInt()
                val reason = num(DownloadManager.COLUMN_REASON).toInt()
                out.put("downloadReason", reason)
                out.put("downloadStatus", status)
                when (status) {
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        val at = Uri.parse(q.getString(q.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI))).path!!
                        check(File(at))
                        "checking"
                    }
                    DownloadManager.STATUS_FAILED -> "failed"
                    DownloadManager.STATUS_PAUSED -> "waiting"
                    else -> "loading"
                }
            }
        })
        invoke.resolve(out)
    }

    /** Only the exact file Google published is ever loaded. */
    private fun check(part: File) {
        checking = true
        work.execute {
            try {
                val sha = MessageDigest.getInstance("SHA-256")
                part.inputStream().use { f ->
                    val buf = ByteArray(1 shl 20)
                    while (true) { val n = f.read(buf); if (n < 0) break; sha.update(buf, 0, n) }
                }
                val ok = sha.digest().joinToString("") { "%02x".format(it) } == modelSha && part.renameTo(model)
                if (!ok) prefs.edit().putBoolean(FAILED, true).commit()
            } catch (_: Exception) {
                prefs.edit().putBoolean(FAILED, true).commit()
            } finally {
                downloads.remove(prefs.getLong(ID, -1)) // forgets the download; the renamed file stays
                checking = false
            }
        }
    }

    @Command
    fun gemmadelete(invoke: Invoke) {
        work.execute {
            synchronized(lock) {
                engine?.close()
                engine = null
                downloads.remove(prefs.getLong(ID, -1))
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

    private companion object {
        val CLOUDS = setOf("integrate.api.nvidia.com", "api.anthropic.com", "api.z.ai", "openrouter.ai", "generativelanguage.googleapis.com", "api.openai.com")
        val PAGES = mapOf(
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
        // Gemma 4 E2B: text + images. Gemma 3 1B: smaller text-only option.
        const val GEMMA4_URL = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/c6a1202a829ddd234650c1adaebfa7215c935c8b/gemma-4-E2B-it.litertlm"
        const val GEMMA4_SIZE = 2_481_831_936L
        const val GEMMA4_SHA256 = "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415"
        const val GEMMA3_URL = "https://huggingface.co/zendevvv/odoko-gemma3-1b/resolve/e99e6e5/Gemma3-1B-IT_multi-prefill-seq_q4_ekv4096.litertlm"
        const val GEMMA3_SIZE = 584_417_280L
        const val GEMMA3_SHA256 = "1325ae366d31950f137c9c357b9fa89448b176d76998180c08ceaca78bba98be"
        const val MODEL = "model"
        const val ID = "download"
        const val FAILED = "failed"
        const val GPU_STRIKES = "gpu_strikes"
        const val VAULT_ALIAS = "com.ultron.phone.vault"
        const val VAULT_IV = "iv"
        const val VAULT_CT = "ct"
    }
}
