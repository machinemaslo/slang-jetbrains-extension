package slanglsp.analysis

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/** A fresh filesystem observation, including Unix change time when the provider exposes it. */
internal data class DiskRevision(
    val kind: Kind,
    val key: Any?,
    val size: Long,
    val modified: FileTime,
    val created: FileTime,
    val changed: FileTime?,
) {
    enum class Kind { FILE, DIRECTORY, OTHER }

    val directory: Boolean get() = kind == Kind.DIRECTORY
    val regularFile: Boolean get() = kind == Kind.FILE
    val canReuseBytes: Boolean get() = key != null && changed != null

    /** A post-operation observation must have been in effect at the start of the operation. */
    fun predates(started: FileTime): Boolean =
        modified < started && created < started && (changed == null || changed < started)

    fun readBytes(path: Path, followLinks: Boolean): ByteArray {
        check(regularFile && size < Int.MAX_VALUE)
        val bytes = Files.newInputStream(path).use { it.readNBytes(size.toInt() + 1) }
        if (bytes.size.toLong() != size) {
            throw IOException("File changed while reading: $path")
        }
        checkCurrent(path, followLinks)
        return bytes
    }

    fun checkCurrent(path: Path, followLinks: Boolean) {
        if (read(path, followLinks) != this) {
            throw IOException("File changed while reading: $path")
        }
    }

    companion object {
        /** Speculative lookups can check for absence before asking the Unix view for ctime. */
        fun read(path: Path, followLinks: Boolean, likelyMissing: Boolean = false): DiskRevision? {
            val links = if (followLinks) emptyArray() else arrayOf(NOFOLLOW_LINKS)
            val fileSystem = path.fileSystem
            return try {
                val unix = "unix" in fileSystem.supportedFileAttributeViews()
                val basic = if (!unix || likelyMissing) {
                    fileSystem.provider().readAttributesIfExists(path, BasicFileAttributes::class.java, *links) ?: return null
                } else {
                    null
                }

                if (basic != null && !unix) {
                    DiskRevision(
                        kind(basic.isDirectory, basic.isRegularFile), basic.fileKey(), basic.size(),
                        basic.lastModifiedTime(), basic.creationTime(), null,
                    )
                } else {
                    // The Unix view supplies all the revision fields in one observation.
                    val attributes = Files.readAttributes(
                        path, "unix:isDirectory,isRegularFile,fileKey,size,lastModifiedTime,creationTime,ctime", *links,
                    )
                    DiskRevision(
                        kind(attributes["isDirectory"] == true, attributes["isRegularFile"] == true),
                        attributes["fileKey"], attributes.getValue("size") as Long,
                        attributes.getValue("lastModifiedTime") as FileTime, attributes.getValue("creationTime") as FileTime,
                        attributes.getValue("ctime") as FileTime,
                    )
                }
            } catch (_: NoSuchFileException) {
                null
            }
        }

        private fun kind(directory: Boolean, regularFile: Boolean): Kind = when {
            directory -> Kind.DIRECTORY
            regularFile -> Kind.FILE
            else -> Kind.OTHER
        }
    }
}
