package slanglsp.renderdoc

import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal const val IMAGE_VERSION = 1L
internal const val IMAGE_BATCH = 12

internal data class ImageRequest(
    val resource: String,
    val event: Long,
    val before: Boolean,
    val mip: Long,
    val layer: Long,
    val view: String = "",
    val component: String = "",
    val sample: Int = 0,
    val stencil: Boolean = false,
    val large: Boolean = false,
)

internal data class Preview(
    val image: BufferedImage? = null,
    val samples: Int = 1,
    val failure: Failure? = null,
)

/** Fixed header and packed RGB. Never let a worker choose a path or an unbounded allocation. */
internal fun readPreview(path: Path, large: Boolean): Preview {
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw RenderDocException(Failure.PROTOCOL)
    DataInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).buffered()).use { input ->
        val width = input.readInt()
        val height = input.readInt()
        val samples = input.readInt()
        if (width !in 1..(if (large) 1280 else 380) || height !in 1..(if (large) 800 else 212) ||
            samples !in 1..128 || Files.size(path) != 12L + width * height * 3
        ) throw RenderDocException(Failure.PROTOCOL, "image dimensions")
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val pixels = (image.raster.dataBuffer as DataBufferInt).data
        val bytes = ByteArray(pixels.size * 3)
        input.readFully(bytes)
        var index = 0
        fun channel() = bytes[index++].toInt() and 255
        for (i in pixels.indices) pixels[i] = (channel() shl 16) or (channel() shl 8) or channel()
        return Preview(image, samples)
    }
}

internal fun Preview.writeThumbnail(path: Path) {
    val source = checkNotNull(image)
    DataOutputStream(Files.newOutputStream(path).buffered()).use { output ->
        output.writeInt(source.width)
        output.writeInt(source.height)
        output.writeInt(samples)
        val pixels = (source.raster.dataBuffer as DataBufferInt).data
        val bytes = ByteArray(pixels.size * 3)
        var index = 0
        for (pixel in pixels) {
            bytes[index++] = (pixel shr 16).toByte()
            bytes[index++] = (pixel shr 8).toByte()
            bytes[index++] = pixel.toByte()
        }
        output.write(bytes)
    }
}
