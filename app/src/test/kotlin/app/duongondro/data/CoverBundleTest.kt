package app.duongondro.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CoverBundleTest {
    private val builtInIds = setOf("refuge", "dorje-sempa", "mandala", "guru-yoga", "8th-karmapa", "custom-1")

    @Test fun matchesPracticeIdsWithPrefixesAndFolders() {
        assertEquals("dorje-sempa", CoverBundle.matchPracticeId("dorje-sempa.jpg", builtInIds))
        assertEquals("dorje-sempa", CoverBundle.matchPracticeId("covers/cover_dorje_sempa.png", builtInIds))
        assertEquals("8th-karmapa", CoverBundle.matchPracticeId("cover-8th-karmapa.WEBP", builtInIds))
        assertEquals("custom-1", CoverBundle.matchPracticeId("custom-1.jpeg", builtInIds))
        assertNull(CoverBundle.matchPracticeId("__MACOSX/._refuge.jpg", builtInIds))
        assertNull(CoverBundle.matchPracticeId(".DS_Store", builtInIds))
        assertNull(CoverBundle.matchPracticeId("README.txt", builtInIds))
        assertNull(CoverBundle.matchPracticeId("unknown.jpg", builtInIds))
    }

    @Test fun importsMatchingImagesFromZip() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            z.putNextEntry(ZipEntry("covers/refuge.jpg"))
            z.write(byteArrayOf(1, 2, 3))
            z.closeEntry()
            z.putNextEntry(ZipEntry("covers/cover_dorje_sempa.png"))
            z.write(byteArrayOf(4, 5, 6))
            z.closeEntry()
            z.putNextEntry(ZipEntry("README.txt"))
            z.write("notes".toByteArray())
            z.closeEntry()
            z.putNextEntry(ZipEntry("__MACOSX/._refuge.jpg"))
            z.write(byteArrayOf(9, 9))
            z.closeEntry()
        }
        val saved = linkedMapOf<String, Int>()
        val result = CoverBundle.importBytes(out.toByteArray()) { id, bytes ->
            saved[id] = bytes.size
            true
        }
        assertEquals(2, result.imported)
        assertEquals(listOf("refuge", "dorje-sempa"), result.matchedIds)
        assertEquals(mapOf("refuge" to 3, "dorje-sempa" to 3), saved)
    }
}
