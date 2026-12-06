package slanglsp.discovery.managed

import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.SystemInfo
import com.intellij.util.io.HttpRequests
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

private const val REPOSITORY = "shader-slang/slang"

@JvmInline
internal value class SlangVersion private constructor(val text: String) : Comparable<SlangVersion> {
    val releaseNotesUrl: String
        get() = "https://github.com/$REPOSITORY/releases/tag/v$text"

    override fun compareTo(other: SlangVersion): Int = number().compareTo(other.number())

    private fun number(): Long =
        text.split('.').foldIndexed(0L) { index, value, part ->
            value + part.toLong() * weights[index]
        }

    companion object {
        private val pattern = Regex("""\d{4}\.\d{1,4}(?:\.\d{1,4})?""")
        private val weights = listOf(100_000_000, 10_000, 1)

        fun parse(text: String?): SlangVersion? =
            text?.takeIf(pattern::matches)?.let(::SlangVersion)
    }
}

internal enum class SlangPlatform(val directory: String, private vararg val archiveSuffixes: String) {
    LINUX_X64("linux-x86_64", "linux-x86_64-glibc-2.27.tar.gz", "linux-x86_64-glibc-2.28.tar.gz", "linux-x86_64.tar.gz"),
    LINUX_ARM64("linux-aarch64", "linux-aarch64-glibc-2.28.tar.gz", "linux-aarch64.tar.gz"),
    MAC_X64("macos-x86_64", "macos-x86_64.tar.gz"),
    MAC_ARM64("macos-aarch64", "macos-aarch64.tar.gz"),
    WINDOWS_X64("windows-x86_64", "windows-x86_64.zip"),
    WINDOWS_ARM64("windows-aarch64", "windows-aarch64.zip");

    fun archives(version: SlangVersion): List<String> =
        archiveSuffixes.map { "slang-${version.text}-$it" }

    companion object {
        fun current(): SlangPlatform? {
            val arm = when (SystemInfo.OS_ARCH.lowercase()) {
                "amd64", "x86_64" -> false
                "aarch64", "arm64" -> true
                else -> return null
            }
            return when {
                SystemInfo.isLinux -> if (arm) LINUX_ARM64 else LINUX_X64
                SystemInfo.isMac -> if (arm) MAC_ARM64 else MAC_X64
                SystemInfo.isWindows -> if (arm) WINDOWS_ARM64 else WINDOWS_X64
                else -> null
            }
        }
    }
}

internal data class SlangAsset(val name: String, val size: Long, val sha256: String)

// A null version denotes HTTP 304. A release without a compatible, checksummed asset cannot be installed.
internal data class LatestSlangRelease(val version: SlangVersion?, val asset: SlangAsset?, val etag: String?)

internal class SlangReleases(private val platform: SlangPlatform) {
    fun latest(etag: String?): LatestSlangRelease = fetch("latest", etag)

    fun tagged(version: SlangVersion): LatestSlangRelease = fetch("tags/v${version.text}", null)

    private fun fetch(endpoint: String, etag: String?): LatestSlangRelease =
        HttpRequests.request("https://api.github.com/repos/$REPOSITORY/releases/$endpoint")
            .userAgent(USER_AGENT)
            .connectTimeout(10_000)
            .readTimeout(15_000)
            .tuner { connection ->
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                if (etag != null) {
                    connection.setRequestProperty("If-None-Match", etag)
                }
            }
            .connect { request ->
                val connection = request.connection as HttpURLConnection
                val responseTag = connection.getHeaderField("ETag")
                if (connection.responseCode == HttpURLConnection.HTTP_NOT_MODIFIED) {
                    LatestSlangRelease(null, null, responseTag)
                } else {
                    val json = request.inputStream.readNBytes(METADATA_LIMIT + 1)
                    if (json.size > METADATA_LIMIT) {
                        throw IOException("Slang release metadata is too large")
                    }
                    parseLatest(json.decodeToString(), responseTag)
                }
            }

    internal fun parseLatest(json: String, etag: String?): LatestSlangRelease {
        try {
            val release = JsonParser.parseString(json).asJsonObject
            val tag = release.get("tag_name")?.asString.orEmpty()
            val version = SlangVersion.parse(tag.takeIf { it.startsWith('v') }?.drop(1))
                ?: throw IOException("Invalid Slang release tag")
            if (release.get("draft")?.asBoolean == true || release.get("prerelease")?.asBoolean == true) {
                throw IOException("Expected a stable Slang release")
            }
            val assets = release.getAsJsonArray("assets")?.asList().orEmpty().filterIsInstance<JsonObject>()
                .associateBy { it.get("name")?.asString }
            val asset = platform.archives(version).firstNotNullOfOrNull { name ->
                val details = assets[name] ?: return@firstNotNullOfOrNull null
                val size = details.get("size")?.asLong ?: return@firstNotNullOfOrNull null
                val checksum = details.get("digest")?.asString?.takeIf { it.startsWith("sha256:") }?.substring(7)
                if (size in 1..ARCHIVE_LIMIT && checksum != null && digestPattern.matches(checksum)) {
                    SlangAsset(name, size, checksum)
                } else {
                    null
                }
            }
            return LatestSlangRelease(version, asset, etag)
        } catch (failure: JsonParseException) {
            throw IOException("Invalid Slang release metadata", failure)
        } catch (failure: IllegalStateException) {
            throw IOException("Invalid Slang release metadata", failure)
        } catch (failure: NumberFormatException) {
            throw IOException("Invalid Slang release metadata", failure)
        } catch (failure: UnsupportedOperationException) {
            throw IOException("Invalid Slang release metadata", failure)
        }
    }

    fun download(version: SlangVersion, asset: SlangAsset, destination: Path) {
        HttpRequests.request("https://github.com/$REPOSITORY/releases/download/v${version.text}/${asset.name}")
            .userAgent(USER_AGENT)
            .connectTimeout(10_000)
            .readTimeout(30_000)
            .connect { request ->
                saveVerifiedArchive(request.inputStream, asset, destination)
            }
    }

    private companion object {
        const val USER_AGENT = "Slang-JetBrains"
        const val METADATA_LIMIT = 1024 * 1024
        const val ARCHIVE_LIMIT = 256L * 1024 * 1024
        val digestPattern = Regex("[a-fA-F0-9]{64}")
    }
}

internal fun saveVerifiedArchive(input: InputStream, asset: SlangAsset, destination: Path) {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newOutputStream(destination).use { output ->
        val buffer = ByteArray(64 * 1024)
        var remaining = asset.size
        while (remaining > 0) {
            ProgressManager.checkCanceled()
            val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (count < 0) {
                throw IOException("Incomplete Slang archive")
            }
            output.write(buffer, 0, count)
            digest.update(buffer, 0, count)
            remaining -= count
        }
        if (input.read() != -1 || !HexFormat.of().formatHex(digest.digest()).equals(asset.sha256, ignoreCase = true)) {
            throw IOException("Slang archive checksum or size mismatch")
        }
    }
}
