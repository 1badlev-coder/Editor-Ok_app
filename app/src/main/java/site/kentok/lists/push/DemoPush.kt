package site.kentok.lists.push

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import site.kentok.lists.BuildConfig
import site.kentok.lists.EditorOkApp
import site.kentok.lists.MainActivity
import java.util.concurrent.TimeUnit

/**
 * Push-уведомления администраторам о заходах на демо-страницу редактора.
 * Без Firebase: периодический опрос сайта (JobScheduler, раз в ~15 минут, только при наличии сети).
 */
object DemoPush {
    private const val JOB_ID = 6801
    private const val CHANNEL = "demo_visits"
    private const val PREFS = "editorok_demo_push"

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Вызывается при открытии приложения: для админа включает опрос, для остальных выключает. */
    fun sync(ctx: Context, isAdmin: Boolean) {
        val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        if (!isAdmin) {
            js.cancel(JOB_ID)
            prefs(ctx).edit().clear().apply()
            return
        }
        ensureChannel(ctx)
        if (js.allPendingJobs.any { it.id == JOB_ID }) return
        val info = JobInfo.Builder(JOB_ID, ComponentName(ctx, DemoPushJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(TimeUnit.MINUTES.toMillis(15))
            .setPersisted(true)
            .build()
        js.schedule(info)
    }

    /** Разрешение на уведомления (Android 13+) — спрашиваем один раз. */
    fun askPermission(act: Activity) {
        if (Build.VERSION.SDK_INT < 33) return
        if (ContextCompat.checkSelfPermission(act, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val p = prefs(act)
        if (p.getBoolean("asked", false)) return
        p.edit().putBoolean("asked", true).apply()
        act.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 6802)
    }

    private fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Заходы на демо-страницу", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "Уведомления администратору о заходах на демо-страницу редактора" }
        )
    }

    private class PrefJar(private val ctx: Context) : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val m = load().toMutableMap()
            cookies.forEach { m[it.name] = it.value }
            prefs(ctx).edit().putString("ck", m.entries.joinToString("; ") { "${it.key}=${it.value}" }).apply()
        }
        override fun loadForRequest(url: HttpUrl): List<Cookie> =
            load().map { Cookie.Builder().name(it.key).value(it.value).domain(url.host).path("/").build() }
        private fun load(): Map<String, String> =
            (prefs(ctx).getString("ck", "") ?: "").split("; ").filter { it.contains("=") }
                .associate { it.substringBefore("=") to it.substringAfter("=") }
    }

    private fun base(): String = BuildConfig.BASE_URL.trimEnd('/')

    /** Один проход опроса. Возвращает true, если всё выполнено (без повторов). */
    fun poll(ctx: Context): Boolean {
        val app = ctx.applicationContext as? EditorOkApp ?: return true
        val ses = app.session
        if (ses.role != "admin" || ses.login.isBlank() || ses.password.isBlank()) return true
        val p = prefs(ctx)
        val http = OkHttpClient.Builder().cookieJar(PrefJar(ctx))
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
        val since = p.getLong("last", -1L)
        var res = fetch(http, since)
        if (res == null || res.first == 401 || res.first == 403) {
            val body = JSONObject().put("login", ses.login).put("password", ses.password).put("sessOnly", true).toString()
            val lr = http.newCall(
                Request.Builder().url("${base()}/index.php?api=mobile_login")
                    .post(body.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
            ).execute().use { it.code }
            if (lr !in 200..299) return lr in 400..499   // неверный пароль и т.п. — повтор не нужен
            res = fetch(http, since)
        }
        val (code, text) = res ?: return false
        if (code !in 200..299) return code in 400..499
        val j = JSONObject(text)
        val last = j.optLong("last", since)
        val items = j.optJSONArray("items")
        if (since >= 0 && items != null) {
            for (i in 0 until items.length()) {
                val o = items.getJSONObject(i)
                show(ctx, o.optInt("id"), o.optString("title"), o.optString("text"))
            }
        }
        if (last > since) p.edit().putLong("last", last).apply()
        return true
    }

    private fun fetch(http: OkHttpClient, since: Long): Pair<Int, String>? = try {
        http.newCall(Request.Builder().url("${base()}/index.php?api=demo_new&since=$since").get().build())
            .execute().use { it.code to it.body?.string().orEmpty() }
    } catch (_: Exception) { null }

    private fun show(ctx: Context, id: Int, title: String, text: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        ensureChannel(ctx)
        val pi = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title.ifBlank { "Заход на демо-страницу" })
            .setContentText(text.lineSequence().firstOrNull().orEmpty())
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pi).setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT).build()
        try { NotificationManagerCompat.from(ctx).notify(10000 + id, n) } catch (_: SecurityException) {}
    }
}

class DemoPushJob : JobService() {
    @Volatile private var t: Thread? = null
    override fun onStartJob(params: JobParameters): Boolean {
        t = Thread {
            val done = try { DemoPush.poll(applicationContext) } catch (_: Exception) { false }
            jobFinished(params, !done)
        }.also { it.start() }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { t?.interrupt(); return true }
}
