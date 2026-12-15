package app.duongondro.data

import android.content.Context
import app.duongondro.core.Catalogue
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/**
 * Imports a user-supplied `.zip` cover bundle into local-only [Covers] storage.
 * Matches image files (`.jpg`, `.jpeg`, `.png`, `.webp`, `.heic`) by practice id,
 * accepting optional `cover-` / `cover_` prefixes and `_` or `-` separators
 * (e.g. `dorje-sempa.jpg`, `cover_dorje_sempa.png`).
 */
object CoverBundle {
    private val imageExtensions = setOf("jpg", "jpeg", "png", "webp", "heic")

    data class Result(val imported: Int, val matchedIds: List<String>)

    /** Maps a ZIP entry path to a known practice id, or null if not a matching image. */
    internal fun matchPracticeId(entryName: String, validIds: Set<String>): String? {
        if (entryName.endsWith("/")) return null
        val segments = entryName.split('/')
        if (segments.any { it == "__MACOSX" || it.startsWith(".") }) return null
        val fileName = segments.lastOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return null
        val ext = fileName.substring(dot + 1).lowercase()
        if (ext !in imageExtensions) return null
        val stem = fileName.substring(0, dot).lowercase()
        if (stem in validIds) return stem
        val stripped = stem.removePrefix("cover-").removePrefix("cover_")
        if (stripped in validIds) return stripped
        val dashed = stripped.replace('_', '-')
        if (dashed in validIds) return dashed
        return null
    }

    /** Extracts matching cover images from [zipBytes] and saves them locally via [save]. */
    internal fun importBytes(
        zipBytes: ByteArray,
        trackedIds: Set<String> = emptySet(),
        save: (practiceId: String, imageBytes: ByteArray) -> Boolean,
    ): Result {
        val validIds = Catalogue.builtIn.mapTo(HashSet()) { it.id }.apply { addAll(trackedIds) }
        val matched = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val practiceId = matchPracticeId(entry.name, validIds)
                    if (practiceId != null) {
                        val bytes = zis.readBytes()
                        if (bytes.isNotEmpty() && save(practiceId, bytes)) {
                            matched += practiceId
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return Result(matched.size, matched)
    }

    fun importZip(context: Context, zipBytes: ByteArray, trackedIds: Set<String> = emptySet()): Result =
        importBytes(zipBytes, trackedIds) { practiceId, imageBytes ->
            Covers.saveBytes(context, imageBytes, practiceId)
        }
}
