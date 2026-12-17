package com.instyle.github

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import android.provider.Settings
import android.util.Base64
import java.util.zip.ZipInputStream
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.*
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : Activity() {
    private lateinit var prefs: SharedPreferences
    private lateinit var repo: EditText
    private lateinit var token: EditText
    private lateinit var wf: EditText
    private lateinit var ref: EditText
    private lateinit var status: TextView

    @Volatile private var busy = false
    private val action = "com.instyle.github.INSTALL"
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION ->
                    i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)?.let { startActivity(it) }
                PackageInstaller.STATUS_SUCCESS -> status.text = "Установлено."
                else -> status.text = "Не установлено: ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}"
            }
        }
    }

    override fun onDestroy() {
        unregisterReceiver(receiver)
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val key = MasterKey.Builder(this).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        prefs = EncryptedSharedPreferences.create(
            this, "instyle", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 80, 40, 40) }
        box.addView(TextView(this).apply { text = "GitHub InStyle"; textSize = 26f })
        repo = field(box, "Репозиторий (логин/репозиторий)", "repo", false)
        token = field(box, "Токен GitHub", "token", true)
        wf = field(box, "Файл workflow", "wf", false, "build.yml")
        ref = field(box, "Ветка", "ref", false, "main")
        button(box, "Выбрать ZIP и собрать новую версию") {
            save()
            if (!busy) startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 1)
        }
        button(box, "Установить последнюю версию") { save(); task { install("/releases/latest") } }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(receiver, IntentFilter(action))
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status = TextView(this).apply { textSize = 16f; setPadding(0, 30, 0, 0) }
        box.addView(status)
        setContentView(ScrollView(this).apply { addView(box) })
    }

    private fun field(p: LinearLayout, hint: String, k: String, secret: Boolean, def: String = ""): EditText {
        val e = EditText(this)
        e.hint = hint
        e.setText(prefs.getString(k, def))
        e.tag = k
        e.inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT
        p.addView(e)
        return e
    }

    private fun button(p: LinearLayout, label: String, action: () -> Unit) {
        p.addView(Button(this).apply { text = label; setOnClickListener { action() } })
    }

    private fun save() {
        prefs.edit()
            .putString("repo", repo.text.toString().trim())
            .putString("token", token.text.toString().trim())
            .putString("wf", wf.text.toString().trim())
            .putString("ref", ref.text.toString().trim())
            .apply()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (requestCode == 1 && resultCode == RESULT_OK) task { publish(uri) }
    }

    private fun connect(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("Authorization", "Bearer ${token.text.toString().trim()}")
        c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        return c
    }

    private fun api(method: String, path: String, body: JSONObject? = null): JSONObject {
        val c = connect("https://api.github.com/repos/${repo.text.toString().trim()}$path")
        c.requestMethod = method
        c.setRequestProperty("Accept", "application/vnd.github+json")
        if (body != null) {
            c.doOutput = true
            c.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        val code = c.responseCode
        val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
        if (code >= 300) throw Exception("$code $path: $text")
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }

    private fun say(s: String) = runOnUiThread { status.text = s }

    private fun task(block: () -> String) {
        if (busy) return
        busy = true
        status.text = "Подождите..."
        Thread {
            val r = try { block() } catch (e: Exception) { "Ошибка: ${e.message}" }
            busy = false
            say(r)
        }.start()
    }

    private fun unzip(uri: Uri): Map<String, ByteArray> {
        val all = LinkedHashMap<String, ByteArray>()
        var size = 0L
        ZipInputStream(contentResolver.openInputStream(uri)!!).use { z ->
            val skip = setOf("build", ".gradle", ".git", ".idea", "__MACOSX", "..")
            while (true) {
                val e = z.nextEntry ?: break
                val parts = e.name.split('/')
                if (e.isDirectory || parts.any { it in skip }) continue
                val name = parts.last()
                if (name == "local.properties" || name.endsWith(".jks") || name.endsWith(".keystore")) continue
                val bytes = z.readBytes()
                size += bytes.size
                if (size > 40_000_000) throw Exception("Проект больше 40 МБ")
                all[e.name] = bytes
            }
        }
        val root = all.keys.filter { it.substringAfterLast('/').startsWith("settings.gradle") }
            .minByOrNull { it.length } ?: throw Exception("В архиве нет settings.gradle")
        val prefix = root.substring(0, root.lastIndexOf('/') + 1)
        return all.filterKeys { it.startsWith(prefix) }.mapKeys { it.key.removePrefix(prefix) }
            .filterKeys { !it.startsWith(".github/") }
    }

    private fun entry(path: String, sha: String, mode: String = "100644") =
        JSONObject().put("path", path).put("mode", mode).put("type", "blob").put("sha", sha)

    private fun publish(uri: Uri): String {
        val files = unzip(uri)
        val branch = ref.text.toString().trim()
        val workflow = wf.text.toString().trim()
        val head = api("GET", "/git/ref/heads/$branch").getJSONObject("object").getString("sha")
        val oldTree = api("GET", "/git/commits/$head").getJSONObject("tree").getString("sha")
        val tree = JSONArray()
        // Workflow из репозитория сохраняется, остальной код заменяется архивом
        val old = api("GET", "/git/trees/$oldTree?recursive=1").getJSONArray("tree")
        for (i in 0 until old.length()) {
            val o = old.getJSONObject(i)
            val p = o.getString("path")
            if (p.startsWith(".github/") && o.getString("type") == "blob")
                tree.put(entry(p, o.getString("sha"), o.getString("mode")))
        }
        var n = 0
        for ((path, bytes) in files) {
            say("Загрузка файлов: ${++n}/${files.size}")
            val blob = api("POST", "/git/blobs", JSONObject()
                .put("content", Base64.encodeToString(bytes, Base64.NO_WRAP)).put("encoding", "base64"))
            tree.put(entry(path, blob.getString("sha")))
        }
        val newTree = api("POST", "/git/trees", JSONObject().put("tree", tree)).getString("sha")
        val commit = api("POST", "/git/commits", JSONObject().put("message", "Новая версия из ZIP")
            .put("tree", newTree).put("parents", JSONArray().put(head))).getString("sha")
        api("PATCH", "/git/refs/heads/$branch", JSONObject().put("sha", commit))
        api("POST", "/actions/workflows/$workflow/dispatches", JSONObject().put("ref", branch))
        repeat(120) {
            say("Идёт сборка...")
            Thread.sleep(10_000)
            val runs = api("GET", "/actions/workflows/$workflow/runs?head_sha=$commit&per_page=1")
                .getJSONArray("workflow_runs")
            if (runs.length() > 0) {
                val r = runs.getJSONObject(0)
                if (r.getString("status") == "completed") {
                    if (r.getString("conclusion") != "success")
                        return "Сборка не удалась. Лог: ${r.getString("html_url")}"
                    return install("/releases/tags/v${r.getInt("run_number")}")
                }
            }
        }
        return "Сборка идёт слишком долго. Позже нажмите «Установить последнюю версию»."
    }

    private fun install(release: String): String {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            runOnUiThread {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            }
            return "Разрешите установку и нажмите «Установить последнюю версию»."
        }
        val assets = api("GET", release).getJSONArray("assets")
        val asset = (0 until assets.length()).map { assets.getJSONObject(it) }
            .firstOrNull { it.getString("name").endsWith(".apk") } ?: return "В релизе нет APK."
        say("Скачивание APK...")
        var c = connect(asset.getString("url"))
        c.setRequestProperty("Accept", "application/octet-stream")
        c.instanceFollowRedirects = false
        if (c.responseCode in 300..399) c = URL(c.getHeaderField("Location")).openConnection() as HttpURLConnection
        if (c.responseCode != 200) return "Ошибка скачивания: ${c.responseCode}"
        val installer = packageManager.packageInstaller
        val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
        installer.openSession(id).use { s ->
            s.openWrite("app.apk", 0, -1).use { out ->
                c.inputStream.use { it.copyTo(out) }
                s.fsync(out)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            s.commit(PendingIntent.getBroadcast(this, id, Intent(action).setPackage(packageName), flags).intentSender)
        }
        return "Подтвердите обновление."
    }
}
