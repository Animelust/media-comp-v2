package com.example.mediacompressor.codec

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler

/**
 * Merges the StandardXMP RDF tree and ExtendedXMP RDF tree according to Adobe's JPEG storage
 * model. Failure is fail-closed: callers should retain StandardXMP (including HasExtendedXMP)
 * so the encoder can refuse to emit a packet with silently missing metadata.
 */
internal object XmpPacketMerger {
    private const val RDF_NAMESPACE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
    private const val XMP_NOTE_NAMESPACE = "http://ns.adobe.com/xmp/note/"
    private const val MAX_MERGED_PACKET_BYTES = 32 * 1024 * 1024

    fun merge(standardPacket: ByteArray?, extendedPacket: ByteArray): ByteArray? {
        if (standardPacket == null || standardPacket.isEmpty() || extendedPacket.isEmpty()) return null
        if (standardPacket.size.toLong() + extendedPacket.size > MAX_MERGED_PACKET_BYTES) return null

        return runCatching {
            val standard = parseSecurely(standardPacket)
            val extended = parseSecurely(extendedPacket)
            val standardRdf = findSingleRdf(standard) ?: return null
            val extendedRdf = findSingleRdf(extended) ?: return null

            val children = extendedRdf.childNodes
            for (index in 0 until children.length) {
                val child = children.item(index)
                if (child.nodeType == org.w3c.dom.Node.ELEMENT_NODE) {
                    standardRdf.appendChild(standard.importNode(child, true))
                }
            }
            // Extended RDF may declare prefixes on its RDF root. The children are moved
            // below the standard RDF root, so carry those namespace declarations across.
            copyNamespaceDeclarations(extendedRdf, standardRdf)
            removeExtendedXmpGuid(standardRdf)
            serializeSecurely(standard)
        }.getOrNull()?.takeIf { it.isNotEmpty() && it.size <= MAX_MERGED_PACKET_BYTES }
    }

    private fun parseSecurely(packet: ByteArray): Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isXIncludeAware = false
            isExpandEntityReferences = false
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "")
            setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "")
        }
        val builder = factory.newDocumentBuilder().apply {
            setErrorHandler(object : DefaultHandler() {
                override fun fatalError(exception: SAXParseException) {
                    throw exception
                }
            })
            setEntityResolver { _, _ -> InputSource(StringReader("")) }
        }
        return builder.parse(ByteArrayInputStream(packet))
    }

    private fun findSingleRdf(document: Document): Element? {
        val nodes = document.getElementsByTagNameNS(RDF_NAMESPACE, "RDF")
        if (nodes.length != 1) return null
        return nodes.item(0) as? Element
    }

    private fun copyNamespaceDeclarations(source: Element, destination: Element) {
        val attributes = source.attributes
        for (index in 0 until attributes.length) {
            val attribute = attributes.item(index)
            if (attribute.nodeName == "xmlns" || attribute.nodeName.startsWith("xmlns:")) {
                if (!destination.hasAttribute(attribute.nodeName)) {
                    destination.setAttribute(attribute.nodeName, attribute.nodeValue)
                }
            }
        }
    }

    private fun removeExtendedXmpGuid(rdf: Element) {
        val descriptions = rdf.getElementsByTagNameNS(RDF_NAMESPACE, "Description")
        for (descriptionIndex in 0 until descriptions.length) {
            val description = descriptions.item(descriptionIndex) as? Element ?: continue
            if (description.hasAttributeNS(XMP_NOTE_NAMESPACE, "HasExtendedXMP")) {
                description.removeAttributeNS(XMP_NOTE_NAMESPACE, "HasExtendedXMP")
            }
            val children = description.childNodes
            for (childIndex in children.length - 1 downTo 0) {
                val child = children.item(childIndex)
                if (child is Element &&
                    child.namespaceURI == XMP_NOTE_NAMESPACE &&
                    child.localName == "HasExtendedXMP"
                ) {
                    description.removeChild(child)
                }
            }
        }
    }

    private fun serializeSecurely(document: Document): ByteArray {
        val factory = TransformerFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "")
            setAttribute("http://javax.xml.XMLConstants/property/accessExternalStylesheet", "")
        }
        val transformer = factory.newTransformer().apply {
            setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no")
        }
        return ByteArrayOutputStream().use { output ->
            transformer.transform(DOMSource(document), StreamResult(output))
            output.toByteArray()
        }
    }
}
