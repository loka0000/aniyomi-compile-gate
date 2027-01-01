package eu.kanade.tachiyomi.ui.player.loader

import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.data.download.anime.VideoRowLabel
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.HosterState
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.getChangedAt
import eu.kanade.tachiyomi.ui.player.controls.components.sheets.inSavedOrder
import eu.kanade.tachiyomi.ui.player.settings.Visibility
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

class HosterLoader {
    companion object {
        /**
         * Check for the best video from the current hosterState.
         *
         * The first video with the `preferred` attribute is selected, however
         * if no such video is selected the first video with a non-empty url is selected.
         * If there are no viable videos at all, an error is thrown.
         *
         * @return the indices of the hoster & video
         */
        fun selectBestVideo(hosterState: List<HosterState>, preferredFirst: Boolean = true): Pair<Int, Int> {
            val availableHosters = hosterState.withIndex()
                .filter { (_, state) -> state is HosterState.Ready }

            // Check for first preferred
            val isPreferred: (Pair<Video, Video.State>) -> Boolean = { (v, s) ->
                v.preferred && (s == Video.State.READY || s == Video.State.QUEUE)
            }
            val prefHosterIdx = availableHosters.indexOfFirst {
                (it.value as HosterState.Ready).let { hoster ->
                    hoster.videoList zip hoster.videoState
                }.any(isPreferred)
            }
            if (preferredFirst && prefHosterIdx != -1) {
                val videoList = (availableHosters[prefHosterIdx].value as HosterState.Ready).let { hoster ->
                    hoster.videoList zip hoster.videoState
                }
                val prefVideoIdx = videoList.indexOfFirst(isPreferred)
                return availableHosters[prefHosterIdx].index to prefVideoIdx
            }

            // Check for first video with non-empty url
            val firstValid: (Pair<Video, Video.State>) -> Boolean = { (v, s) ->
                v.videoUrl.isNotEmpty() && (s == Video.State.READY || s == Video.State.QUEUE)
            }
            val firstAvailableHosterIdx = availableHosters.indexOfFirst {
                (it.value as HosterState.Ready).let { hoster ->
                    hoster.videoList zip hoster.videoState
                }.any(firstValid)
            }
            if (firstAvailableHosterIdx != -1) {
                val videoList = (availableHosters[firstAvailableHosterIdx].value as HosterState.Ready).let { hoster ->
                    hoster.videoList zip hoster.videoState
                }
                val firstVideoIdx = videoList.indexOfFirst(firstValid)
                return availableHosters[firstAvailableHosterIdx].index to firstVideoIdx
            }

            // No success
            return Pair(-1, -1)
        }

        class EarlyReturnException(val video: Video) : Exception()

        /**
         * The first video that resolves, walking the lists in the order they arrive.
         *
         * [preferredFirst] lets an extension's own "preferred" flag win; the download takes the
         * first entry of the list instead, because the list it is given is the order he arranged
         * himself. [qualityOrder] is that arrangement for the qualities inside each server.
         */
        suspend fun getBestVideo(
            source: AnimeSource,
            hosterList: List<Hoster>,
            preferredFirst: Boolean = true,
            qualityOrder: String = "",
            serverOrder: String = "",
            hiddenServers: Set<String> = emptySet(),
            hiddenQualities: Set<String> = emptySet(),
        ): Video? {
            val hosterStates = MutableList<HosterState>(hosterList.size) { HosterState.Idle("") }

            return try {
                withContext(Dispatchers.IO) {
                    hosterList.mapIndexed { hosterIdx, hoster ->
                        async {
                            val loaded = EpisodeLoader.loadHosterVideos(source, hoster)
                            val hosterState = (loaded as? HosterState.Ready)?.inSavedOrder(qualityOrder) ?: loaded
                            hosterStates[hosterIdx] = hosterState

                            if (preferredFirst && hosterState is HosterState.Ready) {
                                val prefIndex = hosterState.videoList.indexOfFirst { it.preferred && !it.initialized }
                                if (prefIndex != -1) {
                                    val video = hosterState.videoList[prefIndex]
                                    hosterStates[hosterIdx] =
                                        (hosterStates[hosterIdx] as HosterState.Ready).getChangedAt(
                                            prefIndex,
                                            video,
                                            Video.State.LOAD_VIDEO,
                                        )

                                    val resolvedVideo = getResolvedVideo(source, video)
                                    if (resolvedVideo?.videoUrl?.isNotEmpty() == true) {
                                        coroutineContext.cancelChildren()
                                        throw EarlyReturnException(resolvedVideo)
                                    }

                                    hosterStates[hosterIdx] =
                                        (hosterStates[hosterIdx] as HosterState.Ready).getChangedAt(
                                            prefIndex,
                                            video,
                                            Video.State.ERROR,
                                        )
                                }
                            }
                        }
                    }.awaitAll()

                    val skipped = mutableSetOf<Pair<Int, Int>>()
                    var (hosterIdx, videoIdx) = nextCandidate(
                        hosterList,
                        hosterStates,
                        preferredFirst,
                        serverOrder,
                        qualityOrder,
                        hiddenServers,
                        hiddenQualities,
                        skipped,
                    )
                    while (hosterIdx != -1) {
                        val hosterState = hosterStates[hosterIdx] as HosterState.Ready
                        val video = hosterState.videoList[videoIdx]
                        hosterStates[hosterIdx] =
                            (hosterStates[hosterIdx] as HosterState.Ready).getChangedAt(
                                videoIdx,
                                video,
                                Video.State.LOAD_VIDEO,
                            )

                        val resolvedVideo = getResolvedVideo(source, video)
                        if (resolvedVideo?.videoUrl?.isNotEmpty() == true) {
                            coroutineContext.cancelChildren()
                            return@withContext resolvedVideo
                        }

                        hosterStates[hosterIdx] =
                            (hosterStates[hosterIdx] as HosterState.Ready).getChangedAt(
                                videoIdx,
                                video,
                                Video.State.ERROR,
                            )
                        skipped.add(hosterIdx to videoIdx)
                        val newResult = nextCandidate(
                            hosterList,
                            hosterStates,
                            preferredFirst,
                            serverOrder,
                            qualityOrder,
                            hiddenServers,
                            hiddenQualities,
                            skipped,
                        )
                        hosterIdx = newResult.first
                        videoIdx = newResult.second
                    }

                    coroutineContext.cancelChildren()
                    return@withContext null
                }
            } catch (e: EarlyReturnException) {
                e.video
            }
        }

        /**
         * The next video to try. A caller that hands over his order gets that order, with every
         * server and quality he hid skipped and the ones that already failed left out; a caller that
         * does not gets the old heuristic, which is what the download uses because it orders the
         * list itself before calling.
         */
        private fun nextCandidate(
            hosterList: List<Hoster>,
            hosterStates: List<HosterState>,
            preferredFirst: Boolean,
            serverOrder: String,
            qualityOrder: String,
            hiddenServers: Set<String>,
            hiddenQualities: Set<String>,
            skipped: Set<Pair<Int, Int>>,
        ): Pair<Int, Int> {
            val ordered = serverOrder.isNotBlank() || hiddenServers.isNotEmpty() || hiddenQualities.isNotEmpty()
            if (!ordered) return selectBestVideo(hosterStates, preferredFirst)
            return Visibility.pick(
                hosterNames = hosterList.map { it.hosterName },
                videosOf = hosterStates.map { state ->
                    (state as? HosterState.Ready)?.videoList?.map { VideoRowLabel.key(it) }
                },
                readyFlags = hosterStates.map { it is HosterState.Ready },
                skip = skipped,
                serverOrder = serverOrder,
                qualityOrder = qualityOrder,
                hiddenServers = hiddenServers,
                hiddenQualities = hiddenQualities,
            ) ?: Pair(-1, -1)
        }

        /** The same server with its qualities in the order he put them in. */
        private fun HosterState.Ready.inSavedOrder(saved: String): HosterState.Ready {
            if (saved.isBlank()) return this
            val pairs = videoList.zip(videoState)
            val ordered = pairs.inSavedOrder(saved) { VideoRowLabel.key(it.first) }
            if (ordered == pairs) return this
            return copy(videoList = ordered.map { it.first }, videoState = ordered.map { it.second })
        }

        suspend fun getResolvedVideo(source: AnimeSource?, video: Video): Video? {
            val resolvedVideo = if (source is AnimeHttpSource && !video.initialized) {
                try {
                    source.resolveVideo(video)
                } catch (e: Exception) {
                    if (e is CancellationException) {
                        throw e
                    }

                    null
                }
            } else {
                video
            }

            return resolvedVideo?.copy(initialized = true)
        }
    }
}
