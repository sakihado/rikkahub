package me.rerere.document

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.InputStream
import java.net.URLDecoder
import java.util.zip.ZipFile

private data class ManifestItem(
    val id: String,
    val href: String,
    val mediaType: String,
    val properties: String = "",
)

private data class OpfData(
    val manifest: Map<String, ManifestItem>,
    val spine: List<String>,
)

data class EpubSection(
    val title: String?,
    val text: String,
)

object EpubParser {
    fun parse(file: File): String {
        return try {
            val sections = parseSectionsOrThrow(file)
            sections.joinToString("\n\n") { it.text }
                .trim()
                .ifEmpty { "No readable content found in EPUB file" }
        } catch (e: Exception) {
            "Error parsing EPUB file: ${e.message}"
        }
    }

    /**
     * 按 EPUB spine 顺序提取各章节结构化正文与章节标题（优先取 NCX / EPUB3 Nav 目录，其次取章节内 h1~h3 或 title）。
     * 解析失败时抛出异常，供上层明确感知错误而不是把报错文案当成小说正文排版。
     */
    fun parseSections(file: File): List<EpubSection> = parseSectionsOrThrow(file)

    private fun parseSectionsOrThrow(file: File): List<EpubSection> {
        ZipFile(file).use { zip ->
            val opfPath = findOpfPath(zip)
                ?: error("Unable to find OPF file in EPUB")
            val opfDir = opfPath.substringBeforeLast('/', "")

            val opfEntry = zip.getEntry(opfPath)
                ?: error("Unable to read OPF file in EPUB")
            val (manifest, spine) = zip.getInputStream(opfEntry).use { parseOpf(it) }
            val tocTitles = extractTocTitles(zip, opfDir, manifest.values)

            val sections = mutableListOf<EpubSection>()
            for (itemId in spine) {
                val item = manifest[itemId] ?: continue
                if (!item.mediaType.contains("html", ignoreCase = true)) continue

                val itemPath = resolveZipPath(opfDir, item.href)
                val entry = zip.getEntry(itemPath) ?: findEntryDecoded(zip, itemPath) ?: continue
                val (detectedHeading, headTitle, content) = zip.getInputStream(entry).use {
                    parseXhtmlWithMeta(it, plainText = false)
                }
                if (content.isNotBlank()) {
                    val title = tocTitles[itemPath]
                        ?.takeIf { it.isNotBlank() }
                        ?: detectedHeading?.takeIf { it.isNotBlank() && it.length <= 60 }
                        ?: headTitle?.takeIf { isMeaningfulTitle(it) }
                    sections += EpubSection(title = title, text = content)
                }
            }
            return sections
        }
    }

    /** 面向视觉书页排版的纯文本章节提取（不含 Markdown `**` / `##` 标记干扰）。 */
    fun parsePlainSections(file: File): List<EpubSection> {
        ZipFile(file).use { zip ->
            val opfPath = findOpfPath(zip)
                ?: error("Unable to find OPF file in EPUB")
            val opfDir = opfPath.substringBeforeLast('/', "")
            val opfEntry = zip.getEntry(opfPath)
                ?: error("Unable to read OPF file in EPUB")
            val (manifest, spine) = zip.getInputStream(opfEntry).use { parseOpf(it) }
            val tocTitles = extractTocTitles(zip, opfDir, manifest.values)

            val sections = mutableListOf<EpubSection>()
            for (itemId in spine) {
                val item = manifest[itemId] ?: continue
                if (!item.mediaType.contains("html", ignoreCase = true)) continue
                if (item.properties.split(' ').contains("nav")) continue

                val itemPath = resolveZipPath(opfDir, item.href)
                val entry = zip.getEntry(itemPath) ?: findEntryDecoded(zip, itemPath) ?: continue
                val (detectedHeading, headTitle, content) = zip.getInputStream(entry).use {
                    parseXhtmlWithMeta(it, plainText = true)
                }
                if (content.isNotBlank()) {
                    val title = tocTitles[itemPath]
                        ?.takeIf { it.isNotBlank() }
                        ?: detectedHeading?.takeIf { it.isNotBlank() && it.length <= 60 }
                        ?: headTitle?.takeIf { isMeaningfulTitle(it) }
                    sections += EpubSection(title = title?.trim(), text = content)
                }
            }
            return sections
        }
    }

    internal fun isMeaningfulTitle(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty() || t.length > 60) return false
        val lower = t.lowercase()
        return lower != "unknown" && lower != "untitled" && !lower.endsWith(".xhtml") && !lower.endsWith(".html")
    }

    private fun findEntryDecoded(zip: ZipFile, path: String) =
        runCatching { URLDecoder.decode(path, "UTF-8") }.getOrNull()?.let(zip::getEntry)

    internal fun resolveZipPath(baseDir: String, rawHref: String): String {
        val cleanHref = rawHref.substringBefore('#').substringBefore('?').trim()
        val decoded = runCatching { URLDecoder.decode(cleanHref, "UTF-8") }.getOrDefault(cleanHref)
        val combined = if (baseDir.isEmpty() || decoded.startsWith("/")) {
            decoded.trimStart('/')
        } else {
            "$baseDir/$decoded"
        }
        val stack = ArrayDeque<String>()
        for (seg in combined.split('/')) {
            when {
                seg.isEmpty() || seg == "." -> Unit
                seg == ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(seg)
            }
        }
        return stack.joinToString("/")
    }

    private fun extractTocTitles(
        zip: ZipFile,
        opfDir: String,
        items: Collection<ManifestItem>,
    ): Map<String, String> {
        val map = LinkedHashMap<String, String>()

        // 1. EPUB3 Navigation Document (properties="nav")
        val navItem = items.firstOrNull { it.properties.split(' ').contains("nav") }
        if (navItem != null) {
            val navPath = resolveZipPath(opfDir, navItem.href)
            val navDir = navPath.substringBeforeLast('/', "")
            val entry = zip.getEntry(navPath) ?: findEntryDecoded(zip, navPath)
            if (entry != null) {
                runCatching {
                    zip.getInputStream(entry).use { parseNavXhtmlToc(it, navDir, map) }
                }
            }
        }

        // 2. EPUB2 NCX (application/x-dtbncx+xml)
        val ncxItem = items.firstOrNull {
            it.mediaType.equals("application/x-dtbncx+xml", ignoreCase = true) ||
                it.href.endsWith(".ncx", ignoreCase = true)
        }
        if (ncxItem != null) {
            val ncxPath = resolveZipPath(opfDir, ncxItem.href)
            val ncxDir = ncxPath.substringBeforeLast('/', "")
            val entry = zip.getEntry(ncxPath) ?: findEntryDecoded(zip, ncxPath)
            if (entry != null) {
                runCatching {
                    zip.getInputStream(entry).use { parseNcxToc(it, ncxDir, map) }
                }
            }
        }
        return map
    }

    private fun parseNcxToc(inputStream: InputStream, ncxDir: String, out: MutableMap<String, String>) {
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
        val parser = factory.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(inputStream, "UTF-8")

        var inNavLabelText = false
        val labelBuf = StringBuilder()
        var currentLabel: String? = null

        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name.lowercase().substringAfterLast(':')) {
                        "navpoint" -> currentLabel = null
                        "text" -> {
                            inNavLabelText = true
                            labelBuf.clear()
                        }
                        "content" -> {
                            val src = parser.getAttributeValue(null, "src")
                            val label = currentLabel?.trim()
                            if (!src.isNullOrBlank() && !label.isNullOrBlank()) {
                                val target = resolveZipPath(ncxDir, src)
                                out.putIfAbsent(target, label)
                            }
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inNavLabelText) labelBuf.append(parser.text.orEmpty())
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name.lowercase().substringAfterLast(':') == "text" && inNavLabelText) {
                        inNavLabelText = false
                        currentLabel = labelBuf.toString().replace(Regex("\\s+"), " ").trim()
                    }
                }
            }
            try {
                parser.next()
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun parseNavXhtmlToc(inputStream: InputStream, navDir: String, out: MutableMap<String, String>) {
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
        val parser = factory.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(inputStream, "UTF-8")

        var navDepth = 0
        var currentHref: String? = null
        val linkText = StringBuilder()

        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.name.lowercase().substringAfterLast(':')
                    if (tag == "nav") {
                        navDepth++
                    } else if (navDepth > 0 && tag == "a") {
                        currentHref = parser.getAttributeValue(null, "href")
                        linkText.clear()
                    }
                }
                XmlPullParser.TEXT -> {
                    if (currentHref != null) linkText.append(parser.text.orEmpty())
                }
                XmlPullParser.END_TAG -> {
                    val tag = parser.name.lowercase().substringAfterLast(':')
                    if (tag == "nav" && navDepth > 0) {
                        navDepth--
                    } else if (tag == "a" && currentHref != null) {
                        val label = linkText.toString().replace(Regex("\\s+"), " ").trim()
                        val href = currentHref
                        if (!href.isNullOrBlank() && label.isNotBlank()) {
                            out.putIfAbsent(resolveZipPath(navDir, href), label)
                        }
                        currentHref = null
                    }
                }
            }
            try {
                parser.next()
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun findOpfPath(zip: ZipFile): String? {
        val containerEntry = zip.getEntry("META-INF/container.xml") ?: return null
        return zip.getInputStream(containerEntry).use { stream ->
            val factory = XmlPullParserFactory.newInstance()
            factory.isNamespaceAware = true
            val parser = factory.newPullParser()
            parser.setInput(stream, "UTF-8")

            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "rootfile") {
                    return@use parser.getAttributeValue(null, "full-path")
                }
                parser.next()
            }
            null
        }
    }

    private fun parseOpf(inputStream: InputStream): OpfData {
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = true
        val parser = factory.newPullParser()
        parser.setInput(inputStream, "UTF-8")

        val manifest = mutableMapOf<String, ManifestItem>()
        val spine = mutableListOf<String>()

        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "item" -> {
                        val id = parser.getAttributeValue(null, "id") ?: ""
                        val href = parser.getAttributeValue(null, "href") ?: ""
                        val mediaType = parser.getAttributeValue(null, "media-type") ?: ""
                        val properties = parser.getAttributeValue(null, "properties") ?: ""
                        if (id.isNotEmpty()) {
                            manifest[id] = ManifestItem(id, href, mediaType, properties)
                        }
                    }

                    "itemref" -> {
                        val idref = parser.getAttributeValue(null, "idref") ?: ""
                        if (idref.isNotEmpty()) {
                            spine.add(idref)
                        }
                    }
                }
            }
            parser.next()
        }

        return OpfData(manifest, spine)
    }

    private fun parseXhtmlWithMeta(
        inputStream: InputStream,
        plainText: Boolean,
    ): Triple<String?, String?, String> {
        return try {
            val factory = XmlPullParserFactory.newInstance()
            factory.isNamespaceAware = false
            val parser = factory.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            parser.setInput(inputStream, "UTF-8")

            val result = StringBuilder()
            val tagStack = ArrayDeque<String>()
            var inBody = false
            var inHeadTitle = false
            val headTitleBuf = StringBuilder()
            var activeHeadingTag: String? = null
            val firstHeadingBuf = StringBuilder()
            var firstHeading: String? = null
            var listCounter = 0

            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> {
                        val tag = parser.name.lowercase().substringAfterLast(':')
                        tagStack.addLast(tag)

                        when (tag) {
                            "title" -> if (!inBody) inHeadTitle = true
                            "body" -> inBody = true
                            "ol" -> listCounter = 0
                            "li" -> if (inBody) {
                                val parentTag = tagStack.dropLast(1).lastOrNull()
                                if (parentTag == "ol") {
                                    listCounter++
                                    result.append("$listCounter. ")
                                } else {
                                    result.append("- ")
                                }
                            }

                            "br" -> if (inBody) result.append("\n")
                            "img" -> if (inBody && !plainText) {
                                val alt = parser.getAttributeValue(null, "alt")
                                if (!alt.isNullOrBlank()) {
                                    result.append("[image: $alt]")
                                }
                            }

                            "h1", "h2", "h3", "h4", "h5", "h6" -> if (inBody) {
                                if (firstHeading == null && tag in setOf("h1", "h2", "h3")) {
                                    activeHeadingTag = tag
                                    firstHeadingBuf.clear()
                                }
                                if (!plainText) {
                                    val level = tag[1].digitToInt()
                                    result.append("${"#".repeat(level)} ")
                                }
                            }

                            "strong", "b" -> if (inBody && !plainText) result.append("**")
                            "em", "i" -> if (inBody && !plainText) result.append("*")
                            "hr" -> if (inBody) result.append(if (plainText) "\n\n" else "\n---\n")
                            "blockquote" -> if (inBody && !plainText) result.append("> ")
                        }
                    }

                    XmlPullParser.TEXT -> {
                        val raw = parser.text
                        if (inHeadTitle && raw != null) {
                            headTitleBuf.append(raw)
                        } else if (inBody && raw != null) {
                            val text = raw
                                .replace('\n', ' ')
                                .replace('\r', ' ')
                                .replace("\\s+".toRegex(), " ")
                            if (text.isNotBlank()) {
                                result.append(text)
                                if (activeHeadingTag != null) {
                                    firstHeadingBuf.append(text)
                                }
                            }
                        }
                    }

                    XmlPullParser.END_TAG -> {
                        val tag = parser.name.lowercase().substringAfterLast(':')
                        if (tagStack.isNotEmpty()) tagStack.removeLast()

                        when (tag) {
                            "title" -> inHeadTitle = false
                            "body" -> inBody = false
                            "p", "div" -> if (inBody) result.append("\n\n")
                            "h1", "h2", "h3", "h4", "h5", "h6" -> if (inBody) {
                                if (tag == activeHeadingTag) {
                                    firstHeading = firstHeadingBuf.toString().replace(Regex("\\s+"), " ").trim()
                                        .takeIf { it.isNotEmpty() }
                                    activeHeadingTag = null
                                }
                                result.append("\n\n")
                            }
                            "li", "ul", "ol" -> if (inBody) result.append("\n")
                            "strong", "b" -> if (inBody && !plainText) result.append("**")
                            "em", "i" -> if (inBody && !plainText) result.append("*")
                            "blockquote" -> if (inBody) result.append("\n")
                        }
                    }
                }
                try {
                    parser.next()
                } catch (_: Exception) {
                    break
                }
            }

            val bodyText = result.toString()
                .replace(Regex("\n{3,}"), "\n\n")
                .trim()
            val headTitle = headTitleBuf.toString().replace(Regex("\\s+"), " ").trim().takeIf { it.isNotEmpty() }
            Triple(firstHeading, headTitle, bodyText)
        } catch (_: Exception) {
            Triple(null, null, "")
        }
    }
}
