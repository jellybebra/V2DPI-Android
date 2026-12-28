package app.v2dpi.mobile

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

internal class InvalidCatalog : Exception()

internal data class PendingCatalog(val catalog: Catalog, val envelope: ByteArray)

internal data class CatalogStatus(
    val busy: Boolean = false,
    val available: Long? = null,
    val message: String? = null,
    val error: Boolean = false,
)

/**
 * One instance shared by the activity and VPN service. Only a verified envelope
 * is kept across launches. Never deserialize desktop routes or touch the vault.
 */
internal class CatalogStore(private val app: Context) {
    private val file = AtomicFile(File(app.noBackupFilesDir, "routing-v3.json"))
    private val lock = Mutex()
    private var current: Catalog? = null
    var offlineError = false
        private set

    private suspend fun decode(raw: ByteArray, installed: Catalog): Catalog? {
        try {
            require(raw.size in 1..CATALOG_LIMIT)
            val verified = app.oneShot("verify-catalog", 10_000) { p ->
                p.outputStream.use { it.write(raw) }
                val result = p.inputStream.use { it.readNBytes(160 * 1024) }
                check(result.size in 1 until 160 * 1024 && p.waitFor() == 0)
                result.toString(Charsets.UTF_8)
            }
            return Catalog.newer(verified, installed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnsupportedCatalog) {
            throw e
        } catch (_: Exception) {
            throw InvalidCatalog()
        }
    }

    suspend fun active(): Catalog = withContext(Dispatchers.IO) {
        lock.withLock {
            current?.let { return@withLock it }
            val bundled = Catalog.bundled
            val saved = try {
                if (!file.baseFile.exists()) null else {
                    val raw = file.openRead().use { it.readNBytes(CATALOG_LIMIT + 1) }
                    decode(raw, bundled)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                offlineError = true
                null
            }
            (saved ?: bundled).also { current = it }
        }
    }

    suspend fun check(): PendingCatalog? = withContext(Dispatchers.IO) {
        val raw = GitHubRelease().catalog()
        decode(raw, active())?.let { PendingCatalog(it, raw) }
    }

    private suspend fun validate(config: String) {
        app.oneShot("check", 10_000) { p ->
            p.outputStream.bufferedWriter().use { it.write(config); it.newLine() }
            check(p.inputStream.bufferedReader().use { it.readLine() } == "OK" && p.waitFor() == 0)
        }
    }

    suspend fun install(update: PendingCatalog, profile: Profile): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            val previous = requireNotNull(current)
            val next = update.catalog
            require(next.revision > previous.revision)
            val config = networkOptions(profile, next)
            val changed = config != networkOptions(profile, previous)
            // Validate both the standard plan and the current user's configuration.
            val standard = networkOptions(Profile(), next)
            validate(standard)
            if (config != standard) validate(config)
            val stream = file.startWrite()
            try {
                stream.write(update.envelope)
                file.finishWrite(stream)
            } catch (e: Exception) {
                file.failWrite(stream)
                throw e
            }
            check(file.openRead().use { it.readNBytes(CATALOG_LIMIT + 1) }.contentEquals(update.envelope))
            current = next
            offlineError = false
            changed
        }
    }
}
