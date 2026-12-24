package eu.kanade.tachiyomi.di

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Guards the Injekt bindings in [PreferenceModule].
 *
 * Injekt registers the return type of an addSingletonFactory lambda, so a second expression
 * inside the same lambda silently replaces the first binding. The compiler accepts it, and
 * nothing that does not build the object graph can see it. The v1 build shipped without a
 * DownloadPreferences binding that way, and the app died on its first screen.
 */
class PreferenceModuleBindingsTest {

    @Test
    fun `every preference type has its own singleton factory`() {
        val registered = registeredTypes(moduleSource())

        assertEquals(
            registered.size,
            registered.distinct().size,
            "Duplicate binding in PreferenceModule: " + registered,
        )

        for (type in REQUIRED_TYPES) {
            assertTrue(
                registered.contains(type),
                "PreferenceModule no longer registers " +
                    type +
                    ". A lambda registers only its last expression, so every type needs its own" +
                    " addSingletonFactory block. Registered: " +
                    registered,
            )
        }
    }

    private fun registeredTypes(source: String): List<String> {
        val types = mutableListOf<String>()
        for (block in binderBlocks(source)) {
            val statements = topLevelStatements(block.second)
            assertEquals(
                1,
                statements.size,
                "One addSingletonFactory lambda holds " +
                    statements.size +
                    " expressions. Only the last one is registered; split it: " +
                    statements,
            )
            val declared = block.first?.substringAfterLast('.')?.takeIf { it.isNotEmpty() }
            val inferred = Regex("^([A-Z][A-Za-z0-9_.]*)").find(statements[0])?.groupValues?.get(1)
            if (declared == null && inferred == null) {
                throw AssertionError("Cannot read a type from: " + statements[0])
            }
            types.add(declared ?: inferred!!)
        }
        return types
    }

    private fun moduleSource(): String {
        val relative = "src/main/java/eu/kanade/tachiyomi/di/PreferenceModule.kt"
        var dir = File(System.getProperty("user.dir")).absoluteFile
        while (true) {
            val candidate = File(dir, relative)
            if (candidate.isFile) {
                return candidate.readText()
            }
            dir = dir.parentFile ?: throw AssertionError("PreferenceModule.kt not found")
        }
    }

    private fun binderBlocks(source: String): List<Pair<String?, String>> {
        val marker = Regex("add(?:SingletonFactory|Factory)\\s*(?:<([^>]*)>)?\\s*\\{")
        val blocks = mutableListOf<Pair<String?, String>>()
        for (match in marker.findAll(source)) {
            var depth = 0
            var index = match.range.last
            val start = index + 1
            var end = -1
            while (index < source.length && end < 0) {
                when (source[index]) {
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            end = index
                        }
                    }
                }
                index++
            }
            if (end < 0) {
                throw AssertionError("Unbalanced binding block at " + match.range.first)
            }
            blocks.add(match.groupValues[1] to source.substring(start, end))
        }
        return blocks
    }

    private fun topLevelStatements(body: String): List<String> {
        val statements = mutableListOf<String>()
        val current = StringBuilder()
        var depth = 0
        for (char in body) {
            when (char) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
            }
            if (char == '\n' && depth == 0) {
                val statement = current.toString().trim()
                if (statement.isNotEmpty() && !statement.startsWith("//")) {
                    statements.add(statement)
                }
                current.setLength(0)
            } else {
                current.append(char)
            }
        }
        val last = current.toString().trim()
        if (last.isNotEmpty()) {
            statements.add(last)
        }
        return statements
    }

    private companion object {
        val REQUIRED_TYPES = listOf(
            "PreferenceStore",
            "NetworkPreferences",
            "SourcePreferences",
            "SecurityPreferences",
            "LibraryPreferences",
            "ReaderPreferences",
            "PlayerPreferences",
            "GesturePreferences",
            "DecoderPreferences",
            "SubtitlePreferences",
            "AudioPreferences",
            "TorrentPreferences",
            "AdvancedPlayerPreferences",
            "TrackPreferences",
            "DownloadPreferences",
            "FeaturePreferences",
            "TmdbPreferences",
            "BackupPreferences",
            "StoragePreferences",
            "UiPreferences",
            "BasePreferences",
        )
    }
}
