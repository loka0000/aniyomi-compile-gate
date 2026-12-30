package eu.kanade.tachiyomi.ui.player.settings

import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.inSavedOrder
import tachiyomi.core.common.preference.Preference

/**
 * Which servers and which qualities are hidden, and at which level that was decided.
 *
 * A hide is not one thing: he may want one server gone from this series only, or from every series
 * of the extension it came from, or everywhere. So each decision carries its level and its scope,
 * and the most specific one wins: this series, then this extension, then everything. Hiding at one
 * level and showing at a more specific one therefore reads the way it sounds - the more specific
 * answer is the one that counts.
 *
 * One rule is one line in a single set, "level|scope|kind|name|state": a set of lines survives the
 * app being closed without a migration, and the whole picture is readable at a glance in the log.
 */
object Visibility {

    const val SERVERS = "servers"
    const val QUALITIES = "qualities"

    private const val STATE_HIDDEN = "h"
    private const val STATE_SHOWN = "s"

    enum class Level { ANIME, EXTENSION, GLOBAL }

    /** Everything decided so far, ready to be read by [isHidden] or written by [setRule]. */
    fun rules(preference: Preference<Set<String>>): Set<String> = preference.get()

    /**
     * Whether [name] is hidden for this series, this extension or everything.
     *
     * The first level that has an answer decides it, so a series can show what the extension hid.
     */
    fun isHidden(
        rules: Set<String>,
        kind: String,
        name: String,
        animeId: Long?,
        sourceId: Long?,
    ): Boolean {
        animeId?.let { id ->
            state(rules, Level.ANIME, id, kind, name)?.let { return it }
        }
        sourceId?.let { id ->
            state(rules, Level.EXTENSION, id, kind, name)?.let { return it }
        }
        return state(rules, Level.GLOBAL, null, kind, name) ?: false
    }

    /** Every name of [kind] that is hidden for this series, from the three levels together. */
    fun hiddenNames(
        rules: Set<String>,
        kind: String,
        animeId: Long?,
        sourceId: Long?,
    ): Set<String> {
        val names = mutableSetOf<String>()
        rules.mapNotNullTo(names) { rule ->
            val parts = rule.split(SEPARATOR)
            if (parts.size != 5 || parts[2] != kind) return@mapNotNullTo null
            val level = runCatching { Level.valueOf(parts[0]) }.getOrNull() ?: return@mapNotNullTo null
            val scope = parts[1].toLongOrNull()
            when (level) {
                Level.ANIME -> if (scope == animeId) parts[3] else null
                Level.EXTENSION -> if (scope == sourceId) parts[3] else null
                Level.GLOBAL -> parts[3]
            }
        }
        // The downloaded episode's row is named with this constant, which is the app's own marker
        // and not a server. The eye used to be drawn on that row, so a rule against it can still be
        // in his preferences - and it would hide the downloaded episode of every series, from the
        // automatic choice as well as from the sheet.
        names.remove(Hoster.NO_HOSTER_LIST)
        // A name shown at a more specific level is not hidden any more.
        return names.filterNot { name -> !isHidden(rules, kind, name, animeId, sourceId) }.toSet()
    }

    /** The answer one level gives about [name], or null when that level says nothing about it. */
    fun state(
        rules: Set<String>,
        level: Level,
        scope: Long?,
        kind: String,
        name: String,
    ): Boolean? {
        val prefix = rulePrefix(level, scope, kind, name)
        val rule = rules.firstOrNull { it.startsWith(prefix) } ?: return null
        return rule.substringAfterLast(SEPARATOR) == STATE_HIDDEN
    }

    /** Adds or replaces the rule for [name] at [level], and returns the new set of rules. */
    fun setRule(
        rules: Set<String>,
        level: Level,
        scope: Long?,
        kind: String,
        name: String,
        hidden: Boolean,
    ): Set<String> {
        val prefix = rulePrefix(level, scope, kind, name)
        val state = if (hidden) STATE_HIDDEN else STATE_SHOWN
        return rules.filterNot { it.startsWith(prefix) }.toMutableSet().apply {
            add(prefix + state)
        }
    }

    private fun rulePrefix(level: Level, scope: Long?, kind: String?, name: String?): String {
        val kindPart = kind ?: ""
        val prefix = "${level.name}$SEPARATOR${scope ?: ""}$SEPARATOR$kindPart$SEPARATOR"
        return if (name == null) prefix else "$prefix$name$SEPARATOR"
    }

    private const val SEPARATOR = "|"

    /**
     * The first server and quality to play, in the order he put them in.
     *
     * This is the one place the player picks for him. The same order the sheets draw is the order
     * used here, so what he sees first on screen is what starts; a server or a quality he hid is
     * skipped at every level, and a quality the source marked as preferred does not jump the queue.
     * [skip] carries the qualities that already failed for this episode, so a retry moves on
     * instead of choosing the one that just failed again.
     */
    fun pick(
        hosterNames: List<String>,
        videosOf: List<List<String>?>,
        readyFlags: List<Boolean>,
        serverOrder: String,
        qualityOrder: String,
        hiddenServers: Set<String>,
        hiddenQualities: Set<String>,
        skip: Set<Pair<Int, Int>> = emptySet(),
    ): Pair<Int, Int>? {
        val servers = hosterNames.indices
            .filter { readyFlags.getOrElse(it) { false } && hosterNames[it] !in hiddenServers }
            .map { it to hosterNames[it] }
            .inSavedOrder(serverOrder) { it.second }
        servers.forEach { (index, _) ->
            val titles = videosOf.getOrNull(index) ?: return@forEach
            val qualities = titles.indices
                .filter { titles[it] !in hiddenQualities }
                .map { it to titles[it] }
                .inSavedOrder(qualityOrder) { it.second }
            qualities
                .firstOrNull { (videoIndex, _) -> (index to videoIndex) !in skip }
                ?.let { (videoIndex, _) -> return index to videoIndex }
        }
        return null
    }
}
