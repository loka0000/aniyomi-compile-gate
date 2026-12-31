package eu.kanade.presentation.browse.anime.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The quality written in the entry's own name, or null when the name states none.
 *
 * Only the name the site sent is read. Nothing is inferred from the poster, the source or the
 * episode list, and no label is ever picked as a default: an entry whose name says nothing about
 * quality gets no badge at all.
 *
 * The name is split into words on anything that is not a letter or a digit, so "WEB-DL", "WEB.DL"
 * and "WEB DL" all become the same two words and every comparison is whole-word. That is what keeps
 * "FHD" from reading as "HD" and "Web of Lies" from reading as a web release.
 */
internal fun posterQualityLabel(title: String?): String? {
    val words = title?.let(::qualityWords) ?: return null
    if (words.isEmpty()) return null

    for (rule in QUALITY_RULES) {
        when (rule) {
            is QualityRule.Words -> {
                for (pattern in rule.patterns) {
                    for (start in 0..words.size - pattern.size) {
                        if (pattern.indices.all { words[start + it] == pattern[it] }) {
                            return rule.label
                        }
                    }
                }
            }
            is QualityRule.BareWeb -> {
                // A lone "web" is only a quality when the same name also carries a resolution
                // ("WEB 1080p"). On its own it is far more likely to be part of a title.
                if (words.any { it == "web" } && words.any { it in RESOLUTION_WORDS }) {
                    return rule.label
                }
            }
        }
    }

    return null
}

private fun qualityWords(title: String): List<String> {
    val words = mutableListOf<String>()
    val current = StringBuilder()
    for (char in title) {
        when {
            // The Arabic diacritics and the tatweel are part of the word, not a break in it: they
            // are not letters, so they split a vocalised or stretched title into one word per
            // letter, no rule matched, and the poster got no quality badge at all.
            char == '\u0640' || isMark(char) -> Unit
            char.isLetterOrDigit() -> current.append(char.lowercaseChar())
            current.isNotEmpty() -> {
                words.add(current.toString())
                current.clear()
            }
        }
    }
    if (current.isNotEmpty()) {
        words.add(current.toString())
    }
    return words
}

/** A combining mark: an Arabic diacritic, or any other mark that belongs to the letter before it. */
private fun isMark(char: Char): Boolean {
    val type = Character.getType(char)
    return type == Character.NON_SPACING_MARK.toInt() ||
        type == Character.COMBINING_SPACING_MARK.toInt() ||
        type == Character.ENCLOSING_MARK.toInt()
}

private sealed interface QualityRule {
    data class Words(val label: String, val patterns: List<List<String>>) : QualityRule

    data class BareWeb(val label: String) : QualityRule
}

/**
 * Rules in the order they win when a name states more than one, most useful first: a cinema
 * recording is the one thing worth knowing before tapping, then the picture quality.
 */
private val QUALITY_RULES: List<QualityRule> = listOf(
    QualityRule.Words(
        "CAM",
        listOf(
            listOf("تصوير", "سينما"),
            listOf("كام"),
            listOf("cam"),
            listOf("hdcam"),
            listOf("camrip"),
            listOf("cam", "rip"),
        ),
    ),
    QualityRule.Words(
        "TS",
        listOf(
            listOf("ts"),
            listOf("telesync"),
            listOf("tele", "sync"),
            listOf("تلي", "سين"),
            listOf("تليسين"),
        ),
    ),
    QualityRule.Words(
        "SCR",
        listOf(
            listOf("scr"),
            listOf("scrip"),
            listOf("screener"),
            listOf("dvdscr"),
            listOf("سكرينر"),
        ),
    ),
    QualityRule.Words(
        "4K",
        listOf(
            listOf("4k"),
            listOf("uhd"),
            listOf("2160p"),
        ),
    ),
    QualityRule.Words(
        "BluRay",
        listOf(
            listOf("bluray"),
            listOf("blu", "ray"),
            listOf("bdrip"),
            listOf("brrip"),
        ),
    ),
    QualityRule.Words(
        "WEB-DL",
        listOf(
            listOf("webdl"),
            listOf("web", "dl"),
        ),
    ),
    QualityRule.Words(
        "WEBRip",
        listOf(
            listOf("webrip"),
            listOf("web", "rip"),
        ),
    ),
    QualityRule.BareWeb("WEB-DL"),
    QualityRule.Words(
        "HDRip",
        listOf(
            listOf("hdrip"),
            listOf("hd", "rip"),
        ),
    ),
    QualityRule.Words(
        "DVD",
        listOf(
            listOf("dvd"),
            listOf("dvdrip"),
            listOf("dvd", "rip"),
        ),
    ),
    QualityRule.Words(
        "FHD",
        listOf(
            listOf("fhd"),
            listOf("fullhd"),
            listOf("full", "hd"),
        ),
    ),
    QualityRule.Words(
        "1080p",
        listOf(
            listOf("1080p"),
        ),
    ),
    QualityRule.Words(
        "720p",
        listOf(
            listOf("720p"),
        ),
    ),
    QualityRule.Words(
        "480p",
        listOf(
            listOf("480p"),
        ),
    ),
    QualityRule.Words(
        "360p",
        listOf(
            listOf("360p"),
        ),
    ),
    QualityRule.Words(
        "HD",
        listOf(
            listOf("hd"),
        ),
    ),
)

private val RESOLUTION_WORDS = setOf("2160p", "1080p", "720p", "480p", "360p", "4k", "uhd")

/**
 * The badge itself: one tiny label, white on a dark pill so it reads over any poster.
 */
@Composable
fun PosterQualityBadge(
    title: String?,
    modifier: Modifier = Modifier,
) {
    val label = remember(title) { posterQualityLabel(title) } ?: return
    Text(
        text = label,
        modifier = modifier
            .clip(RoundedCornerShape(3.dp))
            .background(Color.Black.copy(alpha = 0.62f))
            .padding(horizontal = 3.dp, vertical = 1.dp),
        color = Color.White,
        fontSize = 8.sp,
        lineHeight = 10.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Clip,
    )
}
