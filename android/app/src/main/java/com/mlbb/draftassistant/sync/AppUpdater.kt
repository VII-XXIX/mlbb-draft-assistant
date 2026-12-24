package com.mlbb.draftassistant.sync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.mlbb.draftassistant.BuildConfig
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

@Serializable
data class GhAsset(
    val name: String = "",
    val size: Long = 0L,
    val digest: String? = null,
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
)

@Serializable
data class GhRelease(
    @SerialName("tag_name") val tagName: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val body: String = "",
    val assets: List<GhAsset> = emptyList(),
)

data class AppReleaseInfo(
    val tagName: String,
    val versionName: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val expectedSha256: String,
    val releaseNotes: String,
)

/**
 * Hardened in-app updater backed by GitHub Releases (VII-XXIX/mlbb-draft-assistant):
 * - Checks ONLY trusted HTTPS GitHub hosts on initial URL and every redirect hop
 * - Skips drafts, prereleases, and data-only releases (like `latest-data`)
 * - Streams APK to cacheDir/updates/ with strict max byte cap (30 MB)
 * - Verifies mandatory SHA-256 digest before handing off to Android's package installer
 * - Preserves Hero Pool & settings seamlessly because every CI APK uses the same release key
 */
object AppUpdater {
    const val RELEASES_API_URL =
        "https://api.github.com/repos/VII-XXIX/mlbb-draft-assistant/releases?per_page=10"
    private const val UPDATE_DIR_NAME = "updates"
    private const val APK_FILE_NAME = "mlbb-draft-coach-update.apk"
    private const val MAX_JSON_BYTES = 512 * 1024
    private const val MAX_APK_BYTES = 30 * 1024 * 1024L

    private val ALLOWED_HOSTS = setOf(
        "api.github.com",
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
    )

    private val json = Json { ignoreUnknownKeys = true }

    fun isTrustedUpdateUrl(url: URL): Boolean =
        url.protocol.equals("https", ignoreCase = true) &&
            url.host.lowercase() in ALLOWED_HOSTS

    fun parseVersionParts(raw: String): List<Int>? {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V")
        val core = cleaned.substringBefore('-').substringBefore('+')
        if (core.isBlank()) return null
        val parts = core.split('.')
        val parsed = parts.map { it.toIntOrNull() ?: return null }
        return if (parsed.isEmpty()) null else parsed
    }

    fun isNewerVersion(remote: String, current: String): Boolean {
        val r = parseVersionParts(remote) ?: return false
        val c = parseVersionParts(current) ?: return false
        val len = maxOf(r.size, c.size)
        for (i in 0 until len) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }

    fun extractSha256Hex(digest: String?): String {
        val raw = digest?.trim().orEmpty()
        return raw.removePrefix("sha256:").removePrefix("SHA256:").lowercase()
            .takeIf { it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' } }
            .orEmpty()
    }

    fun findLatestApkRelease(releasesJson: String, currentVersion: String): AppReleaseInfo? {
        val releases = json.decodeFromString<List<GhRelease>>(releasesJson)
        var best: AppReleaseInfo? = null
        for (rel in releases) {
            if (rel.draft || rel.prerelease) continue
            if (rel.tagName.equals("latest-data", ignoreCase = true)) continue
            if (!isNewerVersion(rel.tagName, currentVersion)) continue

            val apkAsset = rel.assets.firstOrNull { asset ->
                asset.name.endsWith(".apk", ignoreCase = true) &&
                    asset.browserDownloadUrl.startsWith("https://", ignoreCase = true)
            } ?: continue

            val urlOk = runCatching { isTrustedUpdateUrl(URL(apkAsset.browserDownloadUrl)) }.getOrDefault(false)
            if (!urlOk) continue

            val sha = extractSha256Hex(apkAsset.digest)
            if (sha.isEmpty()) continue

            val candidate = AppReleaseInfo(
                tagName = rel.tagName,
                versionName = rel.tagName.removePrefix("v").removePrefix("V"),
                downloadUrl = apkAsset.browserDownloadUrl,
                sizeBytes = apkAsset.size,
                expectedSha256 = sha,
                releaseNotes = rel.body.trim().take(280),
            )
            if (best == null || isNewerVersion(candidate.tagName, best.tagName)) {
                best = candidate
            }
        }
        return best
    }

    fun verifyFileSha256(file: File, expectedHex: String): Boolean {
        val cleanExpected = extractSha256Hex(expectedHex)
        if (cleanExpected.isEmpty() || !file.exists()) return false
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        val actual = md.digest().joinToString("") { "%02x".format(it) }
        return actual == cleanExpected
    }

    private fun updateDir(context: Context): File =
        File(context.cacheDir, UPDATE_DIR_NAME).apply { mkdirs() }

    fun cleanupStaleApks(context: Context) {
        runCatching {
            val dir = File(context.cacheDir, UPDATE_DIR_NAME)
            if (dir.exists()) dir.listFiles()?.forEach { it.delete() }
        }
    }

    private fun openTrustedConnection(initialUrl: String, acceptHeader: String, maxRedirects: Int = 5): HttpURLConnection {
        var current = URL(initialUrl)
        require(isTrustedUpdateUrl(current)) { "Untrusted update host: ${current.host}" }
        repeat(maxRedirects + 1) {
            val conn = (current.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                requestMethod = "GET"
                instanceFollowRedirects = false
                setRequestProperty("Accept", acceptHeader)
                setRequestProperty("User-Agent", "MLBB-Draft-Coach/${BuildConfig.VERSION_NAME}")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                require(!loc.isNullOrBlank()) { "Redirect missing Location header" }
                current = URL(current, loc)
                require(isTrustedUpdateUrl(current)) { "Untrusted redirect host: ${current.host}" }
            } else {
                require(code in 200..299) {
                    conn.disconnect()
                    "HTTP $code from ${current.host}"
                }
                return conn
            }
        }
        error("Too many redirects while checking update")
    }

    fun checkForUpdate(currentVersion: String = BuildConfig.VERSION_NAME): Result<AppReleaseInfo?> = runCatching {
        val conn = openTrustedConnection(RELEASES_API_URL, "application/vnd.github+json")
        val body = try {
            conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    require(total <= MAX_JSON_BYTES) { "Releases response exceeded size limit" }
                    out.write(buf, 0, n)
                }
                out.toString("UTF-8")
            }
        } finally {
            conn.disconnect()
        }
        findLatestApkRelease(body, currentVersion)
    }

    fun downloadAndVerifyApk(
        context: Context,
        info: AppReleaseInfo,
        onProgress: (Int) -> Unit = {},
    ): Result<File> = runCatching {
        require(info.sizeBytes <= MAX_APK_BYTES) { "APK size exceeds 30 MB limit" }
        val dir = updateDir(context)
        val part = File(dir, "$APK_FILE_NAME.part")
        val target = File(dir, APK_FILE_NAME)
        part.delete()
        target.delete()

        val conn = openTrustedConnection(info.downloadUrl, "application/octet-stream")
        try {
            val expectedTotal = if (info.sizeBytes > 0L) info.sizeBytes else conn.contentLengthLong
            var downloaded = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        downloaded += n
                        require(downloaded <= MAX_APK_BYTES) { "Downloaded APK exceeded 30 MB limit" }
                        out.write(buf, 0, n)
                        if (expectedTotal > 0L) {
                            val pct = ((downloaded * 100L) / expectedTotal).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            part.delete()
            throw e
        } finally {
            conn.disconnect()
        }

        if (!verifyFileSha256(part, info.expectedSha256)) {
            part.delete()
            error("APK SHA-256 verification failed! Update rejected for safety.")
        }
        check(part.renameTo(target)) { "Could not finalize downloaded APK" }
        onProgress(100)
        target
    }

    fun canInstallPackages(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun buildUnknownSourcesIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun launchApkInstaller(context: Context, apkFile: File): Result<Unit> = runCatching {
        require(apkFile.exists()) { "Downloaded APK not found" }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
