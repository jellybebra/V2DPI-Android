package app.v2dpi.mobile

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.core.content.FileProvider
import androidx.core.content.edit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import java.io.File
import java.io.IOException
import javax.net.ssl.HttpsURLConnection

class MobileApplication : Application() {
    internal val updates by lazy { AppUpdates(this) }
    internal val catalogs by lazy { CatalogStore(this) }
}

class UpdateProvider : FileProvider()

internal enum class UpdateStep { Idle, Checking, Downloading, Verifying }

internal data class UpdateStatus(
    val automatic: Boolean,
    val prefetch: Boolean,
    val checked: Long,
    val release: AndroidRelease? = null,
    val ready: Boolean = false,
    val step: UpdateStep = UpdateStep.Idle,
    val percent: Int? = null,
    val problem: String? = null,
)

internal const val DAY_MS = 86_400_000L

internal fun isDue(then: Long, now: Long) = then <= 0L || now < then || now - then >= DAY_MS

internal fun canPrefetch(s: UpdateStatus, unmetered: Boolean) =
    s.automatic && s.prefetch && unmetered && s.release != null && !s.ready

internal fun validatePackage(installedId: String, installedCode: Long, installedKey: ByteArray?,
                            expected: AndroidRelease, id: String, code: Long, version: String?, key: ByteArray?) {
    if (installedId != id || installedCode >= code || expected.version != version ||
        installedKey == null || installedKey.isEmpty() || key == null || !installedKey.contentEquals(key)) throw InvalidRelease()
}

internal class AppUpdates(private val app: Application) {
    private val prefs = app.getSharedPreferences("github-updates", 0)
    private val root = File(app.cacheDir, "updates")
    private val files = File(root, "verified")
    private fun local(item: AndroidRelease) = File(files, item.filename)
    private val mutex = Mutex()
    private val saved = runCatching { AndroidRelease.decode(prefs.getString("release", null).orEmpty()) }
        .getOrNull()?.takeIf { it.newerThan(BuildConfig.VERSION_NAME) }
    private val status = MutableStateFlow(UpdateStatus(
        automatic = prefs.getBoolean("automatic", !BuildConfig.DEBUG), prefetch = prefs.getBoolean("prefetch", true),
        checked = if (prefs.getInt("installed", -1) == BuildConfig.VERSION_CODE) prefs.getLong("checked", 0L) else 0L,
        release = saved, ready = saved != null && local(saved).isFile,
    ))
    val state = status.asStateFlow()

    fun automatic(enabled: Boolean) {
        prefs.edit { putBoolean("automatic", enabled) }
        status.update { it.copy(automatic = enabled) }
        scheduleCheck(app, enabled)
    }

    fun prefetch(enabled: Boolean) {
        prefs.edit { putBoolean("prefetch", enabled) }
        status.update { it.copy(prefetch = enabled) }
    }

    fun message(text: String?) { status.update { it.copy(problem = text) } }

    // One writer for foreground actions and the scheduled job, including final revalidation.
    private suspend fun <T> exclusive(wait: Boolean = false, block: suspend () -> T): T? {
        if (wait) mutex.lock() else if (!mutex.tryLock()) return null
        return try {
            withContext(Dispatchers.IO) { block() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: InvalidRelease) {
            message("Проверка обновления не пройдена. Установка отменена.")
            null
        } catch (_: Exception) {
            message(when (status.value.step) {
                UpdateStep.Downloading -> "Не удалось скачать обновление. Попробуйте ещё раз."
                UpdateStep.Verifying -> "Не удалось проверить APK. Скачайте его заново."
                else -> "Нет ответа от GitHub. Проверьте подключение и повторите."
            })
            null
        } finally {
            status.update { it.copy(step = UpdateStep.Idle, percent = null) }
            mutex.unlock()
        }
    }

    private fun unmetered(network: Network?): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val active = network ?: cm.activeNetwork ?: return false
        return cm.getNetworkCapabilities(active)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
    }

    suspend fun check(manual: Boolean = false, scheduled: Boolean = false, network: Network? = null) {
        if (!manual && !state.value.automatic) return
        exclusive(wait = manual) {
            val client = if (network == null) GitHubRelease() else GitHubRelease {
                network.openConnection(it) as HttpsURLConnection
            }
            val now = System.currentTimeMillis()
            val old = state.value.release
            files.listFiles()?.filter { it.name != old?.filename }?.forEach { it.delete() }
            File(root, "download.apk").delete()
            status.update { it.copy(ready = old != null && local(old).isFile) }
            // JobScheduler already applies the daily interval and may run slightly early.
            if (manual || scheduled || isDue(status.value.checked, now)) {
                status.update { it.copy(step = UpdateStep.Checking, problem = null) }
                val next = client.latest().takeIf { it.newerThan(BuildConfig.VERSION_NAME) }
                currentCoroutineContext().ensureActive()
                if (old != null && (old.version != next?.version || old.sha256 != next.sha256)) local(old).delete()
                prefs.edit {
                    putLong("checked", now)
                    putInt("installed", BuildConfig.VERSION_CODE)
                    putString("release", next?.encode())
                }
                status.update { it.copy(checked = now, release = next, ready = next != null && local(next).isFile) }
                if (next == null) clearUpdateNotice(app)
            }
            val next = status.value.release ?: return@exclusive
            try {
                if (canPrefetch(status.value, unmetered(network))) download(client, next, true, network)
            } finally {
                if (status.value.automatic && !manual && prefs.getString("notified", null) != next.version &&
                    showUpdateNotice(app, next.version, status.value.ready)) {
                    prefs.edit { putString("notified", next.version) }
                }
            }
        }
    }

    suspend fun fetch() {
        exclusive(wait = true) {
            val release = status.value.release ?: return@exclusive
            if (status.value.ready) return@exclusive
            download(GitHubRelease(), release, false, null)
        }
    }

    private suspend fun download(client: GitHubRelease, item: AndroidRelease, background: Boolean, network: Network?) {
        status.update { it.copy(step = UpdateStep.Downloading, ready = false, problem = null, percent = null) }
        if (!files.isDirectory && !files.mkdirs()) throw IOException()
        val tmp = File(root, "download.apk")
        try {
            var last = -1
            tmp.outputStream().use { out ->
                client.download(item, out) { bytes, total ->
                    val n = if (total != null) (bytes * 100 / total).toInt() else (bytes / (256 * 1024)).toInt()
                    if (last != n) {
                        if (background && !canPrefetch(status.value, unmetered(network))) throw CancellationException()
                        last = n
                        if (total != null) status.update { it.copy(percent = n) }
                    }
                }
            }
            status.update { it.copy(step = UpdateStep.Verifying) }
            verifyArchive(tmp, item)
            currentCoroutineContext().ensureActive()
            if (!tmp.setReadOnly() || !tmp.renameTo(local(item))) throw IOException()
            status.update { it.copy(ready = true) }
        } finally { tmp.delete() }
    }

    private fun verifyArchive(file: File, item: AndroidRelease) {
        val pm = app.packageManager
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        val installed = pm.getPackageInfo(app.packageName, flags)
        val archive = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: throw InvalidRelease()
        if (!archive.splitNames.isNullOrEmpty() || (archive.applicationInfo?.minSdkVersion ?: Int.MAX_VALUE) >
            android.os.Build.VERSION.SDK_INT) throw InvalidRelease()
        validatePackage(installed.packageName, installed.longVersionCode,
            installed.signingInfo?.apkContentsSigners?.singleOrNull()?.toByteArray(), item,
            archive.packageName, archive.longVersionCode, archive.versionName,
            archive.signingInfo?.apkContentsSigners?.singleOrNull()?.toByteArray())
    }

    // Only the foreground button calls this. Recheck the file even after a process restart.
    suspend fun installer(expected: String): Intent? = exclusive(wait = true) {
        val item = status.value.release
        if (item == null || item.sha256 != expected || !status.value.ready) {
            message("Версия изменилась. Проверьте обновление ещё раз.")
            return@exclusive null
        }
        val file = local(item)
        status.update { it.copy(step = UpdateStep.Verifying, problem = null) }
        try {
            file.inputStream().use { copyRelease(it, null, item, file.length()) { _, _ -> } }
            verifyArchive(file, item)
        } catch (e: Exception) {
            if (e !is CancellationException) {
                file.delete()
                status.update { it.copy(ready = false) }
            }
            throw e
        }
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.updates", file)
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
