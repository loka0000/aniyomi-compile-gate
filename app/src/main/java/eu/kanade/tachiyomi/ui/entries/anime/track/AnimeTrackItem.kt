package eu.kanade.tachiyomi.ui.entries.anime.track

import eu.kanade.tachiyomi.data.track.ExtraTrackLink
import eu.kanade.tachiyomi.data.track.Tracker
import tachiyomi.domain.track.anime.model.AnimeTrack

/**
 * One row of the tracking sheet: a service, and the track it holds for this series. An entry the
 * tracking table does not hold (a second season linked on the same service) carries itself in
 * [extra], and its track is built from that entry rather than read from the table.
 */
data class AnimeTrackItem(
    val track: AnimeTrack?,
    val tracker: Tracker,
    val extra: ExtraTrackLink.Entry? = null,
)
