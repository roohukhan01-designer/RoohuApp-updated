package com.ultron.phone

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.Settings
import android.view.KeyEvent
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

@InvokeArg
class CommandArgs {
    var action: String = ""
    var text: String = ""
    var number: Int = -1
    var hour: Int = -1
    var minute: Int = -1
    var app: String = ""
}

@InvokeArg
class LookupArgs {
    var kind: String = ""
    var query: String = ""
}

/**
 * The instant commands (frontend/src/lib/commands.ts), with what every app may do: no permission is
 * asked for. Media keys and volume are adapted from Vikas Kashyap's Ultron phone app (Player.kt).
 */
@TauriPlugin
class CommandPlugin(private val activity: Activity) : Plugin(activity) {
    private val work = Executors.newSingleThreadExecutor()
    private val audio get() = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val musicPrefs get() = activity.getSharedPreferences("roohu_music", Context.MODE_PRIVATE)

    @Command
    fun run(invoke: Invoke) {
        val a = invoke.parseArgs(CommandArgs::class.java)
        val said = try { act(a) } catch (_: ActivityNotFoundException) { if (a.action in CLOCK) "Your clock app doesn't let me set that. Please set it there yourself." else null }
            catch (_: SecurityException) { "Your phone didn't allow that." }
        val answer = { text: String? -> invoke.resolve(JSObject().apply { if (text != null) put("said", text) }) }
        val sound = when (a.action) { "play", "next", "previous" -> true; "pause" -> false; else -> null }
        if (said == null || sound == null || said == SILENT) return answer(said)
        // A music app may ignore the key, or none may be open: say what really happened.
        Handler(Looper.getMainLooper()).postDelayed({ answer(if (audio.isMusicActive == sound) said else if (sound) "Nothing started playing. Open your music app first." else "It's still playing. Please pause it in its app.") }, 1500)
    }

    /** A search page or news feed for frontend/src/lib/skills.ts. Only these two addresses, and no redirects: a web page can't send Roohu anywhere. */
    @Command
    fun lookup(invoke: Invoke) {
        val a = invoke.parseArgs(LookupArgs::class.java)
        val base = LOOKUPS[a.kind] ?: return invoke.reject("Unknown lookup")
        val india = Locale.getDefault().country == "IN"
        val where = if (a.kind == "news") (if (india) "&hl=en-IN&gl=IN&ceid=IN:en" else "&hl=en-US&gl=US&ceid=US:en") else ""
        val url = if (a.kind == "news" && a.query.isBlank()) "https://news.google.com/rss?${where.drop(1)}" else base + Uri.encode(a.query.take(200)) + where
        work.execute {
            var c: HttpURLConnection? = null
            try {
                c = URL(url).openConnection() as HttpURLConnection
                c.instanceFollowRedirects = false
                c.connectTimeout = 6_000
                c.readTimeout = 8_000
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Mobile Safari/537.36")
                if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
                val page = c.inputStream.reader().use { r ->
                    val out = StringBuilder()
                    val part = CharArray(8192)
                    while (out.length < 400_000) { val n = r.read(part); if (n < 0) break; out.append(part, 0, n) }
                    out.toString()
                }
                invoke.resolve(JSObject().apply { put("page", page) })
            } catch (e: Exception) {
                invoke.reject("lookup failed: ${e.message}")
            } finally {
                c?.disconnect()
            }
        }
    }

    /** What Roohu says, or null when this phone can't: the sentence then goes to the AI. */
    private fun act(a: CommandArgs): String? = when (a.action) {
        "open" -> open(a.text)
        "myapps" -> myApps()
        "callname" -> callName(a.text.take(60).trim(), a.app == "whatsapp")
        "file" -> openFile(a.text.take(60).trim())
        "say" -> a.text
        "assisted" -> if (MainActivity.assisted) { MainActivity.assisted = false; "yes" } else null
        "map" -> try {
            go(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(a.text.take(120)))))
            "Searching the map for ${a.text}."
        } catch (_: ActivityNotFoundException) { "I couldn't open a map app." }
        "install" -> install(a.text.take(60).trim())
        "settings" -> PAGES[a.text]?.let { go(Intent(it)); "Opening settings." }
        "alarm" -> if (a.hour !in 0..23 || a.minute !in 0..59) null else {
            go(Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, a.hour).putExtra(AlarmClock.EXTRA_MINUTES, a.minute)
                .putExtra(AlarmClock.EXTRA_MESSAGE, a.text.take(60)).putExtra(AlarmClock.EXTRA_SKIP_UI, true))
            "Alarm set for ${clock(a.hour, a.minute)}."
        }
        "timer" -> if (a.number !in 1..86400) null else {
            countdown(a.number, "")?.let { "Your clock app doesn't take timers from me, so I set an alarm for $it instead." } ?: "Timer started: ${span(a.number)}."
        }
        "remindat" -> if (a.hour !in 0..23 || a.minute !in 0..59 || a.text.isBlank()) null else {
            go(Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, a.hour).putExtra(AlarmClock.EXTRA_MINUTES, a.minute)
                .putExtra(AlarmClock.EXTRA_MESSAGE, a.text.take(100)).putExtra(AlarmClock.EXTRA_SKIP_UI, true))
            "I'll remind you at ${clock(a.hour, a.minute)}: ${a.text}. It's in your clock app."
        }
        "remindin" -> if (a.number !in 1..86400 || a.text.isBlank()) null else {
            val at = countdown(a.number, a.text.take(100))
            "I'll remind you ${if (at == null) "in ${span(a.number)}" else "at $at"}: ${a.text}. It's in your clock app."
        }
        "pause" -> if (!audio.isMusicActive) SILENT else { key(KeyEvent.KEYCODE_MEDIA_PAUSE); "Paused." }
        "play" -> { key(KeyEvent.KEYCODE_MEDIA_PLAY); "Sent a resume request to the current music app." }
        "resume" -> resumeMusic()
        "next" -> { key(KeyEvent.KEYCODE_MEDIA_NEXT); "Next one." }
        "previous" -> { key(KeyEvent.KEYCODE_MEDIA_PREVIOUS); "The one before." }
        "louder" -> { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); "Louder." }
        "quieter" -> { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); "Quieter." }
        "volume" -> if (a.number !in 0..100) null else volume(a.number)
        "torch" -> torch(a.number == 1)
        "battery" -> battery()
        // The dialer opens with the number: you press call.
        "call" -> if (!Regex("""\+?\d{3,15}""").matches(a.text)) null else { go(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", a.text, null))); "Press call when you're ready." }
        "playthis" -> play(a.text.take(100), a.app)
        "musicchoice" -> chooseMusic(a.text.take(100).ifBlank { "popular songs" }, a.app)
        else -> null
    }

    /** Starts a timer. Samsung's clock takes none from other apps: then it sets an alarm, and gives its time. */
    private fun countdown(seconds: Int, label: String): String? {
        try {
            go(Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, seconds).putExtra(AlarmClock.EXTRA_MESSAGE, label.ifEmpty { null }).putExtra(AlarmClock.EXTRA_SKIP_UI, true))
            return null
        } catch (e: ActivityNotFoundException) {
            val (hour, minute) = alarmFor(Calendar.getInstance(), seconds) ?: throw e
            go(Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, hour).putExtra(AlarmClock.EXTRA_MINUTES, minute)
                .putExtra(AlarmClock.EXTRA_MESSAGE, label.ifEmpty { null }).putExtra(AlarmClock.EXTRA_SKIP_UI, true))
            return clock(hour, minute)
        }
    }

    private fun go(intent: Intent) = activity.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    /** Only an app whose name is that, or starts with it: "open the door" is not for us. */
    private fun open(name: String): String? {
        val pm = activity.packageManager
        val want = name.trim().lowercase()
        if (want.length < 2) return null
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
        val (label, id) = apps.firstOrNull { it.first.lowercase() == want } ?: apps.filter { it.first.lowercase().startsWith("$want ") }.minByOrNull { it.first.length } ?: return null
        go(pm.getLaunchIntentForPackage(id) ?: return null)
        return "Opening $label."
    }

    /** Known apps open on their own Play Store page, so Pilot can't pick an ad or a look-alike. */
    private fun install(name: String): String {
        val id = STORE_IDS[name.lowercase()]
        if (id != null && activity.packageManager.getLaunchIntentForPackage(id) != null) return "$name is already installed."
        val page = if (id != null) "market://details?id=$id" else "market://search?c=apps&q=" + Uri.encode(name)
        return try {
            go(Intent(Intent.ACTION_VIEW, Uri.parse(page)).setPackage("com.android.vending"))
            val pilot = PilotService.on
            if (id == null) "Here's $name in the Play Store. I don't know its exact app, so pick it and press Install."
            else if (pilot == null) "Turn on Roohu Pilot in Accessibility settings and I'll press Install myself. For now, press it once."
            else { pilot.pressInstall(); "Opening $name in the Play Store. I'll press Install." }
        } catch (_: ActivityNotFoundException) { "I couldn't open the Play Store." }
    }

    /** You said "call X": that is the yes. One matching contact is called at once; several, and I ask which. */
    private fun callName(name: String, whatsapp: Boolean): String? {
        val need = arrayOf(android.Manifest.permission.READ_CONTACTS, android.Manifest.permission.CALL_PHONE)
        if (need.any { activity.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }) {
            activity.requestPermissions(need, 71)
            return "Allow contacts and phone calls, then say it again."
        }
        val data = android.provider.ContactsContract.Data.CONTENT_URI
        val type = if (whatsapp) "vnd.android.cursor.item/vnd.com.whatsapp.voip.call" else "vnd.android.cursor.item/phone_v2"
        // contact id -> (name, row id, number), the default number first
        val found = LinkedHashMap<Long, Triple<String, Long, String>>()
        activity.contentResolver.query(data, arrayOf("contact_id", "display_name", "_id", "data1"), "mimetype = ?", arrayOf(type), "is_super_primary DESC")?.use {
            while (it.moveToNext()) found.getOrPut(it.getLong(0)) { Triple(it.getString(1) ?: "", it.getLong(2), it.getString(3) ?: "") }
        }
        val exact = found.values.filter { it.first.equals(name, true) }
        val hits = exact.ifEmpty { found.values.filter { it.first.startsWith("$name ", true) } }
        if (hits.isEmpty()) return null
        if (hits.size > 1) return "I found ${hits.joinToString(", ") { it.first }}. Say the full name."
        val (who, row, number) = hits.first()
        return try {
            if (whatsapp) go(Intent(Intent.ACTION_VIEW).setDataAndType(android.content.ContentUris.withAppendedId(data, row), type).setPackage("com.whatsapp"))
            else go(Intent(Intent.ACTION_CALL, Uri.fromParts("tel", number, null)))
            "Calling $who${if (whatsapp) " on WhatsApp" else ""}."
        } catch (_: ActivityNotFoundException) { "I couldn't start that call." }
    }

    /** Looks through the phone's files by name and opens the newest match. It never changes or deletes one. */
    private fun openFile(name: String): String? {
        if (android.os.Build.VERSION.SDK_INT < 30) return null
        if (!android.os.Environment.isExternalStorageManager()) {
            go(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${activity.packageName}")))
            return "Allow all files access, then say it again."
        }
        val all = android.provider.MediaStore.Files.getContentUri("external")
        val found = ArrayList<Triple<Long, String, String>>()
        activity.contentResolver.query(all, arrayOf("_id", "_display_name", "mime_type"), "_display_name LIKE ? AND mime_type IS NOT NULL", arrayOf("%$name%"), "date_modified DESC")?.use {
            while (found.size < 5 && it.moveToNext()) found.add(Triple(it.getLong(0), it.getString(1) ?: "", it.getString(2) ?: "*/*"))
        }
        if (found.isEmpty()) return "I found no file with $name in its name."
        val (id, label, type) = found.first()
        return try {
            go(Intent(Intent.ACTION_VIEW).setDataAndType(android.content.ContentUris.withAppendedId(all, id), type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            "Opening $label." + if (found.size > 1) " Other matches: ${found.drop(1).joinToString(", ") { it.second }}." else ""
        } catch (_: ActivityNotFoundException) { "I found $label, but no app here can open it." }
    }

    private fun myApps(): String {
        val pm = activity.packageManager
        val names = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.loadLabel(pm).toString() }.distinct().sortedBy { it.lowercase() }
        return "You have ${names.size} apps: ${names.joinToString(", ")}."
    }

    private fun key(code: Int) {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun volume(percent: Int): String {
        val most = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, (percent * most / 100.0).roundToInt().coerceAtLeast(if (percent > 0) 1 else 0), AudioManager.FLAG_SHOW_UI)
        return if (percent == 0) "Muted." else "Volume $percent percent."
    }

    private fun torch(on: Boolean): String {
        val cameras = activity.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val none = "This phone has no flashlight."
        return try {
            val id = cameras.cameraIdList.firstOrNull { cameras.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } ?: return none
            cameras.setTorchMode(id, on)
            if (on) "Flashlight on." else "Flashlight off."
        } catch (_: Exception) {
            "The camera is busy, so I can't switch the flashlight."
        }
    }

    private fun battery(): String {
        val b = activity.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return "Your battery is at ${b.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)} percent${if (b.isCharging) ", and charging" else ""}."
    }

    /** Ask once whether a generic music request means a file on this phone or online music. */
    private fun chooseMusic(query: String = "popular songs", app: String? = null): String {
        // If the user named a service, go straight to its search instead of asking again.
        if (!app.isNullOrBlank()) {
            return play(query, app) ?: "I couldn't open $app. Check that it is installed."
        }
        Handler(Looper.getMainLooper()).post {
            AlertDialog.Builder(activity)
                .setTitle("Where should I find your song?")
                .setItems(arrayOf("Phone storage", "Spotify", "YouTube Music", "YouTube")) { _, choice ->
                    if (choice == 0) {
                        musicPrefs.edit().putString("app", "phone").putString("query", query).apply()
                        val pick = Intent(Intent.ACTION_GET_CONTENT).apply { type = "audio/*" }
                        try {
                            go(Intent.createChooser(pick, "Choose a song"))
                        } catch (_: ActivityNotFoundException) {
                            go(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { type = "audio/*"; addCategory(Intent.CATEGORY_OPENABLE) })
                        }
                    } else {
                        val app = when (choice) { 1 -> "spotify"; 2 -> "youtube_music"; else -> "youtube" }
                        val opened = play(query, app)
                        if (opened == null || opened.contains("isn't installed")) {
                            android.widget.Toast.makeText(activity, opened ?: "Couldn't open that music app.", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        return "Choose phone storage, Spotify, YouTube Music or YouTube."
    }

    /** Resume the last user-selected music source; if it has no active session, reopen its last search. */
    private fun resumeMusic(): String {
        val app = musicPrefs.getString("app", "").orEmpty()
        val query = musicPrefs.getString("query", "popular songs").orEmpty().ifBlank { "popular songs" }
        key(KeyEvent.KEYCODE_MEDIA_PLAY)
        if (app in setOf("spotify", "youtube_music", "youtube")) {
            Handler(Looper.getMainLooper()).postDelayed({
                if (!audio.isMusicActive) {
                    val target = when (app) {
                        "spotify" -> "spotify:search:${Uri.encode(query)}"
                        "youtube_music" -> "https://music.youtube.com/search?q=${Uri.encode(query)}"
                        else -> "https://www.youtube.com/results?search_query=${Uri.encode(query)}"
                    }
                    val packageName = when (app) {
                        "spotify" -> "com.spotify.music"
                        "youtube_music" -> "com.google.android.apps.youtube.music"
                        else -> "com.google.android.youtube"
                    }
                    try {
                        go(Intent(Intent.ACTION_VIEW, Uri.parse(target)).setPackage(packageName))
                    } catch (_: ActivityNotFoundException) {
                        android.widget.Toast.makeText(activity, "Your selected music app is unavailable. Choose another source.", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }, 1500)
            return "Trying to resume your last music source."
        }
        return if (app == "phone") "Sent a resume request to your phone's music player. If no song is active, open one from phone storage first."
        else "Choose a music source first by saying: play any song."
    }

    /** Open a search in the service the user chose. Search results are not falsely reported as playing. */
    private fun play(what: String, app: String): String? {
        if (what.isBlank()) return null
        if (app.isBlank()) return chooseMusic(what)
        val encoded = Uri.encode(what)
        val target = when (app.lowercase()) {
            "spotify" -> "spotify:search:$encoded"
            "youtube_music" -> "https://music.youtube.com/search?q=$encoded"
            "youtube" -> "https://www.youtube.com/results?search_query=$encoded"
            else -> return null
        }
        val packageName = when (app.lowercase()) {
            "spotify" -> "com.spotify.music"
            "youtube_music" -> "com.google.android.apps.youtube.music"
            "youtube" -> "com.google.android.youtube"
            else -> return null
        }
        // Open the selected service's own search directly. Android's generic
        // MEDIA_PLAY_FROM_SEARCH intent is ignored by several music apps: it can
        // launch their home screen without playing anything. Never pretend that
        // opening an app means a song started.
        val search = Intent(Intent.ACTION_VIEW, Uri.parse(target)).setPackage(packageName)
        return try {
            go(search)
            musicPrefs.edit().putString("app", app.lowercase()).putString("query", what).apply()
            "Opened $app search for $what. Choose a result to start playing."
        } catch (_: ActivityNotFoundException) {
            // Do not silently fall back to Chrome: the user chose this music service.
            "$app isn't installed or can't open music searches. Install it or choose another music source."
        }
    }

    companion object {
        private val LOOKUPS = mapOf("web" to "https://html.duckduckgo.com/html/?q=", "news" to "https://news.google.com/rss/search?q=")
        private const val SILENT = "Nothing is playing."
        private val PAGES = mapOf(
            "main" to Settings.ACTION_SETTINGS, "wifi" to Settings.ACTION_WIFI_SETTINGS, "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
            "display" to Settings.ACTION_DISPLAY_SETTINGS, "sound" to Settings.ACTION_SOUND_SETTINGS, "battery" to Intent.ACTION_POWER_USAGE_SUMMARY,
            "storage" to Settings.ACTION_INTERNAL_STORAGE_SETTINGS, "apps" to Settings.ACTION_APPLICATION_SETTINGS,
            "location" to Settings.ACTION_LOCATION_SOURCE_SETTINGS, "notifications" to "android.settings.ALL_APPS_NOTIFICATION_SETTINGS",
        )

        fun clock(h: Int, m: Int) = "${if (h % 12 == 0) 12 else h % 12}:${"%02d".format(m)} ${if (h < 12) "AM" else "PM"}"

        fun span(s: Int): String = listOf(s / 3600 to "hour", s / 60 % 60 to "minute", s % 60 to "second")
            .filter { it.first > 0 }.joinToString(" ") { "${it.first} ${it.second}${if (it.first == 1) "" else "s"}" }
    }
}

private val CLOCK = setOf("alarm", "timer", "remindat", "remindin")

/** The alarm that stands in for a timer: whole minutes, never early. Null when an alarm can't: under a minute, or a day away. */
internal fun alarmFor(now: Calendar, seconds: Int): Pair<Int, Int>? {
    if (seconds !in 60..86_000) return null
    val at = (now.clone() as Calendar).apply { add(Calendar.SECOND, seconds + 59) }
    return at.get(Calendar.HOUR_OF_DAY) to at.get(Calendar.MINUTE)
}

private val STORE_IDS = mapOf(
    "instagram" to "com.instagram.android", "whatsapp" to "com.whatsapp", "facebook" to "com.facebook.katana",
    "messenger" to "com.facebook.orca", "telegram" to "org.telegram.messenger", "snapchat" to "com.snapchat.android",
    "spotify" to "com.spotify.music", "netflix" to "com.netflix.mediaclient", "tiktok" to "com.zhiliaoapp.musically",
)
