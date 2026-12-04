package slanglsp.language

import com.intellij.icons.AllIcons
import com.intellij.ide.IconProvider
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAware
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.ui.icons.IconReplacer
import com.intellij.ui.icons.IconWithOverlay
import com.intellij.ui.scale.DerivedScaleType
import com.intellij.util.IconUtil
import java.awt.Shape
import java.awt.geom.AffineTransform
import java.awt.geom.Path2D
import javax.swing.Icon

internal class SourceFileIconProvider : IconProvider(), DumbAware {
    override fun getIcon(element: PsiElement, flags: Int): Icon? {
        val file = element as? PsiFile ?: return null
        if (!ApplicationManager.getApplication().isReadAccessAllowed ||
            !file.isValid || file.fileType !== SlangFileType || SlangFileType.isHeader(file.virtualFile)
        ) {
            return null
        }

        return filePresentation(file).declarationKind?.let { declarationIcons.getValue(it) }
    }
}

private val declarationIcons by lazy {
    mapOf(
        DeclarationKind.ENTRY_POINT to NodeIcons.entryPoint,
        DeclarationKind.STRUCT to NodeIcons.struct,
        DeclarationKind.INTERFACE to AllIcons.Nodes.Interface,
        DeclarationKind.ENUM to AllIcons.Nodes.Enum,
        DeclarationKind.CLASS to AllIcons.Nodes.Class,
    ).mapValues { (_, icon) -> BadgedSourceIcon(icon) }
}

// Coordinates in the 16px slangBadge.svg artboard. The sloped edge clears the mark
// while leaving the bottom strokes of the base glyphs intact.
private val badgeCutout = Path2D.Double().apply {
    moveTo(13.35, 9.55)
    curveTo(11.9, 9.55, 11.35, 10.85, 10.65, 11.85)
    curveTo(10.15, 12.3, 9.05, 12.3, 9.05, 13.35)
    lineTo(9.05, 16.0)
    lineTo(16.0, 16.0)
    lineTo(16.0, 9.55)
    closePath()
}

private class BadgedSourceIcon(base: Icon, badge: Icon = NodeIcons.sourceBadge) : IconWithOverlay(base, badge) {
    override fun getOverlayShape(x: Int, y: Int): Shape {
        val scale = getScale(DerivedScaleType.EFF_USR_SCALE)
        val transform = AffineTransform.getTranslateInstance(x.toDouble(), y.toDouble())
        transform.scale(scale, scale)
        return transform.createTransformedShape(badgeCutout)
    }

    override fun copy(): BadgedSourceIcon =
        BadgedSourceIcon(checkNotNull(getIcon(0)), checkNotNull(getIcon(1))).also { it.updateContextFrom(this) }

    override fun deepCopy(): BadgedSourceIcon = BadgedSourceIcon(
        IconUtil.copy(checkNotNull(getIcon(0)), null),
        IconUtil.copy(checkNotNull(getIcon(1)), null),
    ).also { it.updateContextFrom(this) }

    override fun replaceBy(replacer: IconReplacer): BadgedSourceIcon = BadgedSourceIcon(
        replacer.replaceIcon(checkNotNull(getIcon(0))),
        replacer.replaceIcon(checkNotNull(getIcon(1))),
    ).also { it.updateContextFrom(this) }
}
