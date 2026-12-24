package slanglsp.analysis

import com.intellij.openapi.progress.ProgressManager
import com.intellij.util.text.CharArrayUtil
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.HexFormat

internal fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

/** Trace hashes are over the supplied UTF-8 text. Only capture matching normalizes debug sources. */
internal fun sourceDigest(text: CharSequence): String =
    HexFormat.of().formatHex(utf8Sha256(text, rejectMalformed = false))

internal fun captureText(text: String): String = text.removePrefix("\uFEFF").replace("\r\n", "\n")

/** Hash editor text without making a file-sized String or UTF-8 array. */
internal fun utf8Sha256(
    text: CharSequence,
    rejectMalformed: Boolean = true,
    checkCanceled: () -> Unit = ProgressManager::checkCanceled,
): ByteArray {
    checkCanceled()
    if (text.length <= HASH_CHUNK_CHARS) {
        return sha256(text.toString().encodeToByteArray(throwOnInvalidSequence = rejectMalformed))
    }

    val digest = MessageDigest.getInstance("SHA-256")
    val encoder = Charsets.UTF_8.newEncoder()
    if (!rejectMalformed) {
        encoder.onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
    }

    val input = CharBuffer.allocate(HASH_CHUNK_CHARS)
    val output = ByteBuffer.allocate(HASH_CHUNK_CHARS * encoder.maxBytesPerChar().toInt())
    var offset = 0
    while (offset < text.length) {
        checkCanceled()
        val count = minOf(input.remaining(), text.length - offset)
        CharArrayUtil.getChars(text, input.array(), offset, input.position(), count)
        offset += count
        input.position(input.position() + count)
        val result = encoder.encode(input.flip(), output, offset == text.length)
        if (result.isError) result.throwException()
        digest.update(output.flip())
        output.clear()
        // Keep an unpaired high surrogate for the next chunk.
        input.compact()
    }
    return digest.digest()
}

private const val HASH_CHUNK_CHARS = 8 * 1024
