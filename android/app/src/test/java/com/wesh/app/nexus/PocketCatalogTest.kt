package com.wesh.app.nexus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PocketCatalogTest {
    private fun entry(title: String, category: PocketCategory = PocketCategory.BOOK, license: PocketLicense = PocketLicense.CC_BY,
                      size: Long = 1000, author: String = "", description: String = "") =
        PocketEntry(title.hashCode().toString(), title, category, license, author, description, "$title.pdf", size)

    @Test fun searchIgnoresAccentsCaseAndOrderAndFiltersByCategory() {
        val items = listOf(
            entry("Álgebra básica", author = "Baldor"),
            entry("Mapa de Bogotá", PocketCategory.MAP, PocketLicense.ODBL),
            entry("Curso de primeros auxilios", PocketCategory.COURSE, description = "Cruz Roja, módulo 1"),
            entry("Historia de Colombia", description = "Incluye mapa del siglo XIX")
        )
        assertEquals(listOf("Álgebra básica"), PocketCatalog.search(items, "ALGEBRA baldor", null).map { it.title })
        assertEquals(listOf("Curso de primeros auxilios"), PocketCatalog.search(items, "modulo cruz", null).map { it.title })
        assertEquals(listOf("Mapa de Bogotá", "Historia de Colombia"), PocketCatalog.search(items, "mapa", null).map { it.title })
        assertEquals(listOf("Mapa de Bogotá"), PocketCatalog.search(items, "mapa", PocketCategory.MAP).map { it.title })
        assertEquals(4, PocketCatalog.search(items, "  ", null).size)
        assertEquals(listOf("Mapa de Bogotá"), PocketCatalog.search(items, "mapas", null).map { it.title })
    }

    @Test fun licencesDecideWhatCanBePassedOn() {
        assertNull(PocketCatalog.canShare(entry("A", license = PocketLicense.PUBLIC_DOMAIN)))
        assertNotNull(PocketCatalog.canShare(entry("B", license = PocketLicense.UNKNOWN)))
        assertNotNull(PocketCatalog.canShare(entry("C", license = PocketLicense.PERSONAL)))
        assertEquals("Por ahora solo se comparten archivos de hasta 25 MB.",
            PocketCatalog.canShare(entry("D", license = PocketLicense.CC0, size = SwarmLimits.MAX_SIZE + 1)))
        assertTrue(PocketLicense.ODBL.note.contains("atribución"))
        assertFalse(PocketLicense.CC_BY_NC.commercial)
        assertEquals(PocketLicense.CC_BY_SA, PocketLicense.of("cc-by-sa"))
        assertNull(PocketLicense.of("gpl-9"))
        assertNull(PocketCategory.of("music"))
    }

    @Test fun inputIsCleanedAndSpaceIsKept() {
        assertEquals(Triple("guia.pdf", "Ana", "línea 1\nlínea 2"), PocketCatalog.validate("  ", "guia.pdf", " Ana\u0007 ", "línea 1\r\nlínea 2"))
        assertEquals(PocketLimits.MAX_TITLE, PocketCatalog.validate("x".repeat(500), "f", null, null).first.length)
        try { PocketCatalog.validate("", "", null, null); fail() } catch (_: IllegalArgumentException) {}
        assertTrue(PocketCatalog.fits(10, PocketLimits.RESERVE + 10))
        assertFalse(PocketCatalog.fits(10, PocketLimits.RESERVE + 9))
        assertFalse(PocketCatalog.fits(0, Long.MAX_VALUE))
        assertFalse(PocketCatalog.fits(PocketLimits.MAX_SIZE + 1, Long.MAX_VALUE))
    }
}
