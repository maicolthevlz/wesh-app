package com.wesh.app.nexus

import java.text.Normalizer

/**
 * WESH Pocket (WESH NEXT Block E, spec §16): an offline library on the phone. This file holds the
 * rules that do not need Android: categories, licences, validation and search.
 *
 * Licences decide what WESH lets the person pass on. Pocket never guesses a licence: the person
 * states it when they add an item, and items whose licence does not allow sharing stay on this phone.
 */
object PocketLimits {
    const val MAX_TITLE = 120
    const val MAX_AUTHOR = 120
    const val MAX_DESCRIPTION = 1000
    const val MAX_SIZE = 1024L * 1024 * 1024
    /** Space Pocket always leaves free on the phone. */
    const val RESERVE = 200L * 1024 * 1024
    const val MAX_ITEMS = 5000
}

enum class PocketCategory(val key: String, val label: String) {
    BOOK("book", "Libros"), DOCUMENT("document", "Documentos"), MAP("map", "Mapas"),
    COURSE("course", "Cursos"), PACKAGE("package", "Paquetes"), OTHER("other", "Otros");
    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } }
}

enum class PocketLicense(val key: String, val label: String, val shareable: Boolean, val commercial: Boolean = true) {
    PUBLIC_DOMAIN("public-domain", "Dominio público", true),
    CC0("cc0", "CC0", true),
    CC_BY("cc-by", "CC BY", true),
    CC_BY_SA("cc-by-sa", "CC BY-SA", true),
    CC_BY_NC("cc-by-nc", "CC BY-NC", true, commercial = false),
    CC_BY_NC_SA("cc-by-nc-sa", "CC BY-NC-SA", true, commercial = false),
    ODBL("odbl", "ODbL (datos de OpenStreetMap)", true),
    OPEN_SOURCE("open-source", "Licencia de software libre", true),
    OWN("own", "Creado por mí", true),
    PERMISSION("permission", "Con permiso del autor", true),
    PERSONAL("personal", "Solo para uso personal", false),
    UNKNOWN("unknown", "No sé la licencia", false);
    companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } }

    /** What the person sees next to the item, so they know why sharing is or is not offered. */
    val note: String get() = when {
        !shareable && this == UNKNOWN -> "Sin licencia conocida: queda solo en este teléfono."
        !shareable -> "Uso personal: queda solo en este teléfono."
        this == CC_BY || this == CC_BY_SA || this == ODBL -> "Al compartir hay que mantener la atribución al autor."
        !commercial -> "Se puede compartir sin fines comerciales y con atribución."
        else -> "Se puede compartir."
    }
}

data class PocketEntry(
    val id: String,
    val title: String,
    val category: PocketCategory,
    val license: PocketLicense,
    val author: String,
    val description: String,
    val fileName: String,
    val size: Long
)

object PocketCatalog {
    private val marks = Regex("\\p{Mn}+")

    fun normalize(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD).replace(marks, "").lowercase().replace(Regex("\\s+"), " ").trim()

    fun clean(text: String?, max: Int) = text.orEmpty().replace("\r\n", "\n")
        .filter { it == '\n' || it >= ' ' && it != '\u007f' }.trim().take(max)

    /** Checks what the person typed. Returns the cleaned title, author and description. */
    fun validate(title: String?, fileName: String, author: String?, description: String?): Triple<String, String, String> {
        val name = clean(title, PocketLimits.MAX_TITLE).replace('\n', ' ').ifEmpty { clean(fileName, PocketLimits.MAX_TITLE).replace('\n', ' ') }
        require(name.isNotEmpty()) { "Escribe un título." }
        return Triple(name, clean(author, PocketLimits.MAX_AUTHOR).replace('\n', ' '), clean(description, PocketLimits.MAX_DESCRIPTION))
    }

    /** Whether a file of [size] fits with [free] bytes left on the phone, keeping the reserve free. */
    fun fits(size: Long, free: Long) = size in 1..PocketLimits.MAX_SIZE && free - size >= PocketLimits.RESERVE

    /** Every word of the query must appear in the title, author, description, file name or category, accents ignored. */
    fun matches(entry: PocketEntry, query: String): Boolean {
        val words = normalize(query).split(' ').filter(String::isNotEmpty)
        if (words.isEmpty()) return true
        val haystack = normalize(listOf(entry.title, entry.author, entry.description, entry.fileName, entry.category.label).joinToString(" "))
        return words.all(haystack::contains)
    }

    /** Title matches first, then newest; the caller passes entries newest first. */
    fun search(entries: List<PocketEntry>, query: String, category: PocketCategory?): List<PocketEntry> {
        val words = normalize(query).split(' ').filter(String::isNotEmpty)
        return entries.filter { (category == null || it.category == category) && matches(it, query) }
            .sortedByDescending { entry -> words.count { normalize(entry.title).contains(it) } }
    }

    /** Pocket passes an item to others only when its licence allows it and it fits a Swarm group file. */
    fun canShare(entry: PocketEntry): String? = when {
        !entry.license.shareable -> entry.license.note
        entry.size > SwarmLimits.MAX_SIZE -> "Por ahora solo se comparten archivos de hasta 25 MB."
        else -> null
    }
}
