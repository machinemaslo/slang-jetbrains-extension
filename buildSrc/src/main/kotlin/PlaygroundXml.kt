import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Document
import org.w3c.dom.Element

internal fun readXml(path: Path): Document {
    val builder = DocumentBuilderFactory.newDefaultInstance().apply {
        setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
        setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
    }.newDocumentBuilder()
    return if (Files.exists(path)) readAppearanceXml(path, builder) else builder.newDocument()
}

internal fun updateXml(path: Path, rootName: String, edit: (Element) -> Boolean) {
    val document = readXml(path)
    val root = document.documentElement ?: document.createElement(rootName).also { document.appendChild(it) }
    check(root.tagName == rootName) { "Expected <$rootName> in $path" }
    if (!edit(root)) {
        return
    }
    Files.createDirectories(path.parent)
    val temporary = Files.createTempFile(path.parent, ".slang-playground-", ".xml")
    try {
        TransformerFactory.newDefaultInstance().newTransformer().transform(DOMSource(document), StreamResult(temporary.toFile()))
        try {
            Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary, path, REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(temporary)
    }
}

internal fun Element.elements(tag: String): Sequence<Element> =
    (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }.asSequence().filter { it.tagName == tag }

internal fun Element.child(tag: String, key: String = "", value: String = ""): Element? =
    elements(tag).firstOrNull { key.isEmpty() || it.getAttribute(key) == value }

internal fun Element.ensure(tag: String, key: String = "", value: String = ""): Element =
    child(tag, key, value) ?: ownerDocument.createElement(tag).also {
        if (key.isNotEmpty()) {
            it.setAttribute(key, value)
        }
        appendChild(it)
    }
