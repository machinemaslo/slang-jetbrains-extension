package slanglsp.editor.navigation.gpu

import com.intellij.ui.paint.PaintUtil
import com.intellij.ui.scale.ScaleContext
import com.intellij.util.ui.ImageUtil
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import kotlin.math.abs

private fun rgbImage(width: Int, height: Int) = ImageUtil.createImage(
    ScaleContext.createIdentity(), width.toDouble(), height.toDouble(), BufferedImage.TYPE_INT_RGB, PaintUtil.RoundingMode.ROUND,
)

private fun difference(left: Int, right: Int): Int {
    fun channel(shift: Int) = abs(((left shr shift) and 255) - ((right shr shift) and 255)) shl shift
    return channel(16) or channel(8) or channel(0)
}

internal fun difference(a: BufferedImage, b: BufferedImage): BufferedImage {
    require(a.width == b.width && a.height == b.height)
    val image = rgbImage(a.width, a.height)
    val pixels = (image.raster.dataBuffer as DataBufferInt).data
    var index = 0
    for (y in 0 until a.height) for (x in 0 until a.width) {
        pixels[index++] = difference(a.getRGB(x, y), b.getRGB(x, y))
    }
    return image
}
