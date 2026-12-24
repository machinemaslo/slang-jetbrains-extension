package slanglsp.editor.rendergraph

import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import java.awt.Color

private val focusColor = JBColor.namedColor("Component.focusColor", 0x3871E1)
internal val linkColor = JBColor.namedColor("Link.activeForeground", JBColor(0x2F5EB9, 0x71A1FE))
internal val chartColor = JBColor.namedColor("Slang.RenderGraph.chart", JBColor(0x3867BB, 0x80ADFF))
internal val markerColor = JBColor.namedColor("Slang.RenderGraph.imageMarker", JBColor(0x3574F0, 0x82AEFF))
internal val selectionSurface = JBColor.namedColor("Slang.RenderGraph.selectionBackground",
    JBColor.namedColor("EditorTabs.underlinedTabBackground", JBColor(0xE3EBFE, 0x233558)))
private val preservedColor = JBColor.namedColor("Slang.RenderGraph.preserved", JBColor(0x756047, 0xC2AA8A))
private val muted = JBColor.namedColor("Slang.RenderGraph.mutedForeground", JBColor(0x5F6269, 0xABB0BA))
private val border = JBColor.namedColor("Component.borderColor", JBColor.border())
private val separator = JBColor.namedColor("Separator.separatorColor", border)
private val card = JBColor.namedColor("Slang.RenderGraph.cardBackground", JBColor(0xFFFFFF, 0x26282C))
private val outline = JBColor.namedColor("Slang.RenderGraph.selectedOutline", JBColor(0x4975C8, 0x638BDD))
private val path = JBColor.namedColor("Slang.RenderGraph.activePath", linkColor)
private val black = JBColor(0x000000, 0x000000)
private val white = JBColor(0xFFFFFF, 0xFFFFFF)

// Use the Islands project header palette independently of the lighter icon foregrounds.
private fun projectHeader(name: String, index: Int, light: Int, dark: Int) = JBColor.namedColor(
    "Slang.RenderGraph.${name}Header",
    JBColor.namedColor("RecentProject.Color$index.MainToolbarGradientStart", JBColor(light, dark)),
)

private val drawHeader = projectHeader("draw", 5, 0xD4D2FC, 0x394773)
private val computeHeader = projectHeader("compute", 7, 0xE4D3F5, 0x503D70)
private val raysHeader = projectHeader("rays", 6, 0xECD3F5, 0x613861)

/** Adjust UI ink only. Preview pixels and sampled colors bypass this function. */
internal fun Color.readableOn(surface: Color, foreground: Color, minimum: Double = 4.5): Color {
    val base = if (alpha == 255) this else ColorUtil.mix(surface, ColorUtil.toAlpha(this, 255), alpha / 255.0)
    if (ColorUtil.calculateContrastRatio(base, surface) >= minimum) return base
    val target = when {
        ColorUtil.calculateContrastRatio(foreground, surface) >= minimum -> foreground
        ColorUtil.calculateContrastRatio(white, surface) > ColorUtil.calculateContrastRatio(black, surface) -> white
        else -> black
    }
    for (step in 1..7) {
        val candidate = ColorUtil.mix(base, target, step / 8.0)
        if (ColorUtil.calculateContrastRatio(candidate, surface) >= minimum) return candidate
    }
    return target
}

internal val neutral = JBColor.lazy { muted.readableOn(JBColor.PanelBackground, JBColor.foreground()) }

/** Resolve once per paint so a live theme change also updates already open diagrams. */
internal class GraphPalette(private val canvas: Color, text: Color) {
    val foreground = text.readableOn(canvas, text)
    // Keep a theme's strong boundaries and opaque backgrounds in high contrast.
    private val strongBorders = ColorUtil.calculateContrastRatio(border, canvas) >= 7.0
    private val surface = if (strongBorders) canvas else card
    val connection = ColorUtil.mix(canvas, foreground, if (strongBorders) 0.90 else 0.51)
        .readableOn(canvas, foreground, 3.0)
    val activePath = path.readableOn(canvas, foreground, 3.0)
    val dependency = ColorUtil.mix(connection, activePath, 0.55).readableOn(canvas, foreground, 3.0)
    val preserved = preservedColor.readableOn(canvas, foreground, 3.0)
    val quietPath = quiet(connection)
    val quietPreserved = quiet(preserved)
    val focus = focusColor.readableOn(canvas, foreground, 3.0)
    val selectedOutline = outline.readableOn(selectionSurface, foreground, 3.0)
    val normal = CardColors(surface, foreground, border, strongBorders, accent = !strongBorders)
    val selected = CardColors(selectionSurface, foreground, selectedOutline, strongBorders)
    val hovered = CardColors(ColorUtil.mix(surface, foreground, 0.055), foreground, border, strongBorders, accent = !strongBorders)
    val unrelated = if (strongBorders) normal else CardColors(
        ColorUtil.mix(canvas, surface, 0.60), ColorUtil.mix(surface, foreground, 0.68),
        ColorUtil.mix(canvas, border, 0.60), false,
    )

    private fun quiet(color: Color) = if (strongBorders) color else
        ColorUtil.mix(canvas, color, 0.30).readableOn(canvas, color, 3.0)
}

internal class CardColors(val surface: Color, text: Color, val border: Color, strongBorders: Boolean, private val accent: Boolean = false) {
    val foreground = text.readableOn(surface, text)
    val secondary = (if (strongBorders) JBColor.namedColor("ToolTip.infoForeground", muted) else muted)
        .readableOn(surface, foreground)
    val link = linkColor.readableOn(surface, foreground)
    val swatchBorder = if (strongBorders) border else ColorUtil.mix(surface, foreground, 0.35)
    val outline = if (strongBorders) border else ColorUtil.mix(surface, border, 0.48)
    val divider = if (strongBorders) separator else ColorUtil.mix(surface, foreground, 0.10)
    val highlight = ColorUtil.mix(surface, path, if (strongBorders) 0.24 else 0.11)
    val group = ColorUtil.mix(surface, foreground, 0.05)

    fun headerTint(symbol: CardSymbol, detail: Detail): Color? {
        if (!accent) return null
        val peak = when (symbol) {
            CardSymbol.DRAW -> drawHeader
            CardSymbol.COMPUTE -> computeHeader
            CardSymbol.RAYS -> raysHeader
            else -> return null
        }
        return when (detail) {
            Detail.OVERVIEW -> ColorUtil.mix(surface, peak, 0.65)
            Detail.SUMMARY -> ColorUtil.mix(surface, peak, 0.85)
            else -> peak
        }
    }
}
