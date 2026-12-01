package com.marquis.wifiheatmap.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

val AppJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    prettyPrint = false
}

/** Sessions are stored as one folder each: session.json + floorplan.jpg + heatmap.jpg. */
class SessionRepository(private val context: Context) {

    private val root: File get() = File(context.filesDir, "sessions").apply { mkdirs() }

    fun dir(id: String): File = File(root, id).apply { mkdirs() }

    fun save(session: TestSession) {
        val f = File(dir(session.id), "session.json")
        val tmp = File(f.parentFile, "session.json.tmp")
        tmp.writeText(AppJson.encodeToString(session))
        if (!tmp.renameTo(f)) { f.writeText(tmp.readText()); tmp.delete() }
    }

    fun load(id: String): TestSession? = runCatching {
        AppJson.decodeFromString<TestSession>(File(dir(id), "session.json").readText())
    }.getOrNull()

    fun all(): List<TestSession> = (root.listFiles() ?: emptyArray())
        .filter { it.isDirectory }
        .mapNotNull { d -> runCatching { AppJson.decodeFromString<TestSession>(File(d, "session.json").readText()) }.getOrNull() }
        .sortedByDescending { it.createdAt }

    fun delete(id: String) { File(root, id).deleteRecursively() }

    fun file(id: String, name: String): File = File(dir(id), name)

    fun saveBitmap(id: String, name: String, bmp: Bitmap, quality: Int = 92): File {
        val f = file(id, name)
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
        return f
    }

    fun loadBitmap(id: String, name: String?): Bitmap? {
        if (name == null) return null
        val f = file(id, name)
        if (!f.exists()) return null
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inMutable = false }
        return BitmapFactory.decodeFile(f.absolutePath, opts)
    }
}

/** Up to 5 user IDs. Passwords stored as salted SHA-256. */
class UserStore(context: Context) {
    private val prefs = context.getSharedPreferences("users", Context.MODE_PRIVATE)

    companion object {
        const val MAX_USERS = 5
        const val DEFAULT_ADMIN = "admin"
        const val DEFAULT_ADMIN_PASSWORD = "admin@123"

        fun hash(userId: String, password: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            val bytes = md.digest("wifiheatmap:${userId.trim().lowercase()}:$password".toByteArray())
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }

    fun users(): List<UserAccount> {
        val raw = prefs.getString("list", null)
        val list = raw?.let { runCatching { AppJson.decodeFromString<List<UserAccount>>(it) }.getOrNull() }
        if (list.isNullOrEmpty()) {
            val seeded = listOf(UserAccount(DEFAULT_ADMIN, hash(DEFAULT_ADMIN, DEFAULT_ADMIN_PASSWORD), "admin"))
            persist(seeded)
            return seeded
        }
        return list
    }

    private fun persist(list: List<UserAccount>) {
        prefs.edit().putString("list", AppJson.encodeToString(list)).apply()
    }

    fun authenticate(userId: String, password: String): UserAccount? {
        val id = userId.trim().lowercase()
        val h = hash(id, password)
        return users().firstOrNull { it.userId.lowercase() == id && it.passwordHash == h }
    }

    /** Returns null on success, or an error message. */
    fun addOrUpdate(userId: String, password: String, role: String): String? {
        val id = userId.trim().lowercase()
        if (id.isBlank() || password.length < 4) return "User ID required and password must be ≥ 4 characters"
        val list = users().toMutableList()
        val idx = list.indexOfFirst { it.userId.lowercase() == id }
        val acc = UserAccount(id, hash(id, password), role)
        if (idx >= 0) list[idx] = acc
        else {
            if (list.size >= MAX_USERS) return "Maximum $MAX_USERS user IDs allowed"
            list += acc
        }
        persist(list)
        return null
    }

    fun remove(userId: String): String? {
        val list = users().toMutableList()
        val target = list.firstOrNull { it.userId == userId } ?: return "Not found"
        if (target.role == "admin" && list.count { it.role == "admin" } <= 1) return "At least one admin is required"
        list.remove(target)
        persist(list)
        return null
    }

    /** Replace with list pulled from the Google Sheet "Users" tab (max 5). */
    fun replaceAll(remote: List<UserAccount>) {
        val trimmed = remote.take(MAX_USERS)
        if (trimmed.isNotEmpty()) persist(trimmed)
    }

    var currentUser: String?
        get() = prefs.getString("current", null)
        set(v) { prefs.edit().putString("current", v).apply() }
}

class AppSettings(context: Context) {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var scriptUrl: String
        get() = p.getString("scriptUrl", "") ?: ""
        set(v) = p.edit().putString("scriptUrl", v.trim()).apply()

    var apiKey: String
        get() = p.getString("apiKey", "MARQUIS-ONT-HEATMAP") ?: ""
        set(v) = p.edit().putString("apiKey", v.trim()).apply()

    /** Capture window per point in seconds (10–12 as per test procedure). */
    var captureSeconds: Int
        get() = p.getInt("captureSeconds", 12)
        set(v) = p.edit().putInt("captureSeconds", v.coerceIn(10, 12)).apply()

    /** Heat scale: auto (data driven, like the reference image) or fixed −90…−30 dBm. */
    var autoScale: Boolean
        get() = p.getBoolean("autoScale", true)
        set(v) = p.edit().putBoolean("autoScale", v).apply()

    var showWalkPath: Boolean
        get() = p.getBoolean("walkPath", true)
        set(v) = p.edit().putBoolean("walkPath", v).apply()

    // ---------------------------------------------------------------- Test Case 2 – throughput per point

    /** "OOKLA" (Ookla server, default Airtel Gurgaon), "LAN" (WTH1 server: Master app / wifi_test_server.py) or "OFF". */
    var tputMode: String
        get() = p.getString("tputMode2", "OOKLA") ?: "OOKLA"
        set(v) = p.edit().putString("tputMode2", v).apply()

    var ooklaHost: String
        get() = p.getString("ooklaHost", null) ?: com.marquis.wifitest.protocol.SpeedtestConfig.DEFAULT_HOST
        set(v) = p.edit().putString("ooklaHost", v.trim()).apply()

    var ooklaName: String
        get() = p.getString("ooklaName", null) ?: com.marquis.wifitest.protocol.SpeedtestConfig.DEFAULT_NAME
        set(v) = p.edit().putString("ooklaName", v.trim()).apply()

    var ooklaDlSeconds: Int
        get() = p.getInt("ooklaDl", 30)
        set(v) = p.edit().putInt("ooklaDl", v.coerceIn(5, 60)).apply()

    var ooklaGapSeconds: Int
        get() = p.getInt("ooklaGap", 5)
        set(v) = p.edit().putInt("ooklaGap", v.coerceIn(0, 60)).apply()

    /** "TIMED" = DL/gap/UL with the times below; "STANDARD" = one-shot DL+UL test like the Ookla app. */
    var ooklaMode: String
        get() = p.getString("ooklaMode", null) ?: "TIMED"
        set(v) = p.edit().putString("ooklaMode", v).apply()

    /** A failed timed run is automatically redone as one-shot DL+UL. */
    var ooklaAutoFallback: Boolean
        get() = p.getBoolean("ooklaFallback", true)
        set(v) = p.edit().putBoolean("ooklaFallback", v).apply()

    var ooklaUlSeconds: Int
        get() = p.getInt("ooklaUl", 30)
        set(v) = p.edit().putInt("ooklaUl", v.coerceIn(5, 60)).apply()

    /** Blank = auto-discover a Master app on the ONT LAN. */
    var tputHost: String
        get() = p.getString("tputHost", "") ?: ""
        set(v) = p.edit().putString("tputHost", v.trim()).apply()

    var tputPort: Int
        get() = p.getInt("tputPort", 5299)
        set(v) = p.edit().putInt("tputPort", v.coerceIn(1, 65535)).apply()

    var tputSeconds: Int
        get() = p.getInt("tputSeconds", 5)
        set(v) = p.edit().putInt("tputSeconds", v.coerceIn(3, 30)).apply()

    var tputStreams: Int
        get() = p.getInt("tputStreams", 4)
        set(v) = p.edit().putInt("tputStreams", v.coerceIn(1, 16)).apply()

    /** "BOTH" | "DOWN" | "UP" */
    var tputDirection: String
        get() = p.getString("tputDirection", "BOTH") ?: "BOTH"
        set(v) = p.edit().putString("tputDirection", v).apply()

    // ---------------------------------------------------------------- Test Case 3 / slave

    var cdConfigJson: String
        get() = p.getString("cdConfig", "") ?: ""
        set(v) = p.edit().putString("cdConfig", v).apply()

    var slaveEnabled: Boolean
        get() = p.getBoolean("slaveEnabled", false)
        set(v) = p.edit().putBoolean("slaveEnabled", v).apply()

    /** Blank = discover the Master by its UDP beacon. */
    var masterHost: String
        get() = p.getString("masterHost", "") ?: ""
        set(v) = p.edit().putString("masterHost", v.trim()).apply()

    var deviceName: String
        get() = p.getString("deviceName", "") ?: ""
        set(v) = p.edit().putString("deviceName", v.trim()).apply()

    val deviceId: String
        get() = p.getString("deviceId", null) ?: java.util.UUID.randomUUID().toString().take(8).also {
            p.edit().putString("deviceId", it).apply()
        }
}

fun currentDeviceInfo(): DeviceInfo = DeviceInfo(
    manufacturer = Build.MANUFACTURER.replaceFirstChar { it.uppercase() },
    model = Build.MODEL,
    androidVersion = Build.VERSION.RELEASE,
    sdkInt = Build.VERSION.SDK_INT,
    buildFirmware = Build.DISPLAY,
    securityPatch = Build.VERSION.SECURITY_PATCH,
)
