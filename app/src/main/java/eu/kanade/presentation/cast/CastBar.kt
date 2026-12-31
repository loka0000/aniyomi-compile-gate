package eu.kanade.presentation.cast

import android.text.format.DateUtils
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.VolumeDown
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import eu.kanade.presentation.util.formatEpisodeNumber
import eu.kanade.tachiyomi.ui.player.cast.CastController
import eu.kanade.tachiyomi.ui.player.controls.CastStatus
import eu.kanade.tachiyomi.ui.player.controls.CastStatusHolder
import kotlinx.coroutines.delay
import tachiyomi.i18n.aniyomi.AYMR
import tachiyomi.presentation.core.i18n.isolateLtr
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.math.abs

/**
 * The cast bar: the episode on the TV with its artwork, the TV's own position and volume, and the
 * controls for both. The player shows it above the video and the series page and the library show
 * it at the bottom of the screen, all from the one [CastController], so it keeps working after the
 * player is closed.
 *
 * Nothing is drawn when nothing is casting, and a connecting card is drawn while a TV is being
 * picked, so the bar never claims a TV that is not there.
 */
@Composable
fun CastBar(
    modifier: Modifier = Modifier,
    pinned: Boolean = false,
) {
    val status by CastStatusHolder.state.collectAsState()
    val connecting by CastStatusHolder.connecting.collectAsState()

    val info = status
    when {
        info != null -> CastBarContent(info, pinned, modifier)
        connecting != null -> CastConnectingBar(connecting.orEmpty(), pinned, modifier)
    }
}

@Composable
private fun CastConnectingBar(deviceName: String, pinned: Boolean, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(if (pinned) Modifier else Modifier.padding(horizontal = 8.dp, vertical = 6.dp)),
        shape = if (pinned) {
            RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp)
        } else {
            RoundedCornerShape(12.dp)
        },
        color = Color.Black.copy(alpha = if (pinned) 0.92f else 0.55f),
        contentColor = Color.White,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = Color.White,
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = if (deviceName.isBlank()) {
                    stringResource(AYMR.strings.cast_bar_connecting_unknown)
                } else {
                    stringResource(AYMR.strings.cast_bar_connecting, deviceName)
                },
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            // A pick that was cancelled leaves this line on screen with nothing behind it, so it
            // can be taken away by hand as well as by itself.
            CastBarIcon(
                icon = Icons.Default.Close,
                label = stringResource(AYMR.strings.cast_bar_dismiss),
                onClick = { CastController.clearConnecting() },
            )
        }
    }
}

@Composable
private fun CastBarContent(
    info: CastStatus,
    pinned: Boolean,
    modifier: Modifier = Modifier,
) {
    // The bar opens where he left it and stays there: opening a series never opens it by itself.
    val expandedPreference = remember {
        Injekt.get<tachiyomi.domain.feature.service.FeaturePreferences>().castBarExpanded()
    }
    var expanded by remember { mutableStateOf(expandedPreference.get()) }
    val toggle: () -> Unit = {
        expanded = !expanded
        expandedPreference.set(expanded)
    }
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    var dragVolume by remember { mutableStateOf<Float?>(null) }
    var pendingVolume by remember { mutableStateOf<Float?>(null) }
    // Keyed on the set, like everything else on this bar: remembered with no key, one television's
    // volume verdict and «unsupported» flag carried over to the next one that was cast to.
    var lastReportedVolume by remember(info.deviceName) { mutableStateOf(info.volume) }
    var volumeUnsupported by remember(info.deviceName) { mutableStateOf(false) }
    // How far the sound is taken down on its way to the set. 100 is the stream as it came; every
    // step below is re-encoded quieter on this phone, which is the only way under a set's own
    // lowest step.
    var gainPercent by remember(info.deviceName) { mutableStateOf(info.gainPercent) }
    val gainActive = gainPercent < 100
    // The level last asked for here, the way the volume buttons count from the volume last asked for:
    // the number on the row is what is really in the sound and it moves a moment later, so two quick
    // presses from 100% both stepped from 100 and both asked for 40 - the second one did nothing.
    var commandedGain by remember(info.deviceName) { mutableStateOf<Int?>(null) }
    LaunchedEffect(info.gainPercent) {
        gainPercent = info.gainPercent
        // The report caught up with the press (or answered something else): from here the row's own
        // number is the truth again.
        commandedGain = null
    }

    // The volume the buttons count from. It moves with every press, so two quick presses are two
    // steps even though the set reports its volume back only once a second; the report resets it to
    // the set's own number as soon as it arrives.
    var commandedVolume by remember(info.deviceName) { mutableStateOf(info.volume) }
    // The mute the buttons count from, for the same reason the volume is counted from the asked
    // value: the set answers a moment later, and two quick taps are two taps.
    var commandedMute by remember(info.deviceName) { mutableStateOf(info.muted) }
    // How far one press moves the set. A set whose own steps are coarser than this one ignores the
    // request, so a press that changed nothing doubles it, up to a ceiling.
    var stepSize by remember(info.deviceName) { mutableStateOf(VOLUME_STEP) }

    // The position the skip buttons count from, for the same reason the volume counts from the level
    // last asked for: the set reports where it is once a second, so two quick «+10 ث» presses both
    // stepped from the same reported position and moved the set ten seconds instead of twenty. A new
    // report takes over again as soon as it brings one.
    var commandedPosition by remember(info.deviceName) { mutableStateOf(info.positionMs) }
    var lastReportedPosition by remember(info.deviceName) { mutableStateOf(info.positionMs) }

    /** Asks the TV for a volume; the bar keeps showing only what the TV reports back. */
    fun requestVolume(volume: Float) {
        val target = volume.coerceIn(0f, 1f)
        // Turning it up on a muted set means he wants to hear it again.
        if (target > 0f && commandedMute) {
            commandedMute = false
            CastController.setMuted(false)
        }
        // A drag sends many values; the TV only gets one request per real step.
        if (abs(target - commandedVolume) < VOLUME_EPSILON) return
        commandedVolume = target
        pendingVolume = target
        CastController.setVolume(target)
    }

    /** One press: the set's own mute, because a set whose volume starts at one never goes quiet. */
    fun toggleMute() {
        val target = !commandedMute
        commandedMute = target
        CastController.setMuted(target)
    }

    /**
     * Asks the phone for a level.
     *
     * Nothing is shown here before it is applied: the number on this row is the level that is really
     * in the sound, and a press that is still being prepared says so in words under the row. A number
     * that ran ahead of the work was the bar reporting a level the set never had.
     */
    fun setGain(percent: Int) {
        val level = percent.coerceIn(GAIN_MIN, 100)
        commandedGain = level
        CastController.setGain(level)
    }

    /** One press, one step, counted from the volume already asked for, not from a stale report. */
    fun stepVolume(direction: Int) {
        requestVolume(commandedVolume + direction * stepSize)
    }

    /** One press on a skip button, counted from the position already asked for. */
    fun seekBy(deltaMs: Long) {
        val limit = if (info.durationMs > 0L) info.durationMs else Long.MAX_VALUE
        val target = (commandedPosition + deltaMs).coerceIn(0L, limit)
        commandedPosition = target
        CastController.seekTo(target)
    }

    /** One press on the row under the volume: how much of the sound is taken off, in tens. */
    fun stepGain(direction: Int) {
        // From 100% the first press down lands on GAIN_START, not on 100 - GAIN_STEP. Ten per cent is
        // about -0.9 dB, which is exactly the "the level it landed on was inaudible" complaint this
        // row exists to answer, and the toggle button already opens there; the arrows stepped from
        // 100 and did not. Every press after that is a ten per cent step.
        val from = commandedGain ?: gainPercent
        val next = if (from >= 100 && direction < 0) {
            GAIN_START
        } else {
            from + direction * GAIN_STEP
        }
        setGain(next)
    }

    LaunchedEffect(info.positionMs) {
        if (info.positionMs != lastReportedPosition) {
            lastReportedPosition = info.positionMs
            commandedPosition = info.positionMs
        }
    }
    LaunchedEffect(info.muted) {
        commandedMute = info.muted
    }
    // The TV confirms a volume change by reporting it back; if it never does, the TV keeps its own.
    LaunchedEffect(info.volume) {
        if (abs(info.volume - lastReportedVolume) > VOLUME_EPSILON) {
            lastReportedVolume = info.volume
            commandedVolume = info.volume
            volumeUnsupported = false
            pendingVolume = null
        }
    }
    // The TV's own volume can change without the media status changing, so the bar reads it back
    // while it is open instead of trusting the last value it sent.
    LaunchedEffect(expanded) {
        if (!expanded) return@LaunchedEffect
        while (true) {
            val reported = CastController.currentVolume()
            val current = CastStatusHolder.state.value
            if (reported != null && current != null && abs(current.volume - reported) > VOLUME_EPSILON) {
                CastStatusHolder.state.value = current.copy(volume = reported)
            }
            delay(VOLUME_REFRESH_MS)
        }
    }
    LaunchedEffect(pendingVolume) {
        val target = pendingVolume ?: return@LaunchedEffect
        delay(VOLUME_CONFIRM_TIMEOUT_MS)
        val reported = CastStatusHolder.state.value?.volume ?: return@LaunchedEffect
        if (abs(reported - target) <= VOLUME_EPSILON) return@LaunchedEffect
        if (abs(reported - lastReportedVolume) > VOLUME_EPSILON) return@LaunchedEffect
        // The set did not move at all, so its own steps are bigger than the one just asked for: the
        // next press asks for more. A press at the ceiling still does nothing, and that set keeps
        // its own volume.
        if (stepSize >= VOLUME_MAX_STEP) {
            volumeUnsupported = true
        } else {
            stepSize = (stepSize * 2f).coerceAtMost(VOLUME_MAX_STEP)
        }
        commandedVolume = reported
        pendingVolume = null
    }

    val lostText = stringResource(AYMR.strings.cast_lost_tv, info.deviceName)
    val secondLine = when {
        expanded -> info.subtitle
        // Collapsed, the second line is the only place that can say the set went quiet.
        info.lost -> listOf(info.subtitle, lostText).filter { it.isNotBlank() }.joinToString(" · ")
        else -> listOf(info.subtitle, info.deviceName).filter { it.isNotBlank() }.joinToString(" · ")
    }
    val toggleLabel = stringResource(
        if (expanded) AYMR.strings.cast_bar_collapse else AYMR.strings.cast_bar_expand,
    )
    // The pair is digits, a colon and a slash: one left-to-right run, isolated so it keeps its own
    // order inside an Arabic line instead of having the two numbers swap around the slash.
    val positionText = isolateLtr(
        "${DateUtils.formatElapsedTime(info.positionMs / 1000)} / " +
            DateUtils.formatElapsedTime(info.durationMs / 1000),
    )
    // The skip labels are not isolated: each carries a unit letter after the number («−10 ث»), and an
    // LRI would pin the whole label left to right and push the letter to the wrong end - the same
    // fault as an isolated date. The sign and the digits are one number run of their own, so they keep
    // their order without help, and the letter reads where it belongs.
    val backMinuteLabel = stringResource(AYMR.strings.cast_bar_seek_back_minute)
    val backTenLabel = stringResource(AYMR.strings.cast_bar_seek_back_10)
    val forwardTenLabel = stringResource(AYMR.strings.cast_bar_seek_forward_10)
    val forwardMinuteLabel = stringResource(AYMR.strings.cast_bar_seek_forward_minute)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(if (pinned) Modifier else Modifier.padding(horizontal = 8.dp, vertical = 6.dp)),
        shape = if (pinned) {
            RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp)
        } else {
            RoundedCornerShape(12.dp)
        },
        color = Color.Black.copy(alpha = if (pinned) 0.92f else 0.55f),
        contentColor = Color.White,
    ) {
        Column(
            modifier = Modifier
                .animateContentSize()
                // Pinned to the bottom edge, the bar keeps its own content clear of the navigation
                // bar while its background runs to the edge of the screen.
                .then(if (pinned) Modifier.navigationBarsPadding() else Modifier)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClickLabel = toggleLabel) { toggle() },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (info.posterUrl != null) {
                    AsyncImage(
                        model = info.posterUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(width = 34.dp, height = 50.dp)
                            .clip(RoundedCornerShape(4.dp)),
                    )
                } else {
                    Icon(imageVector = Icons.Default.Cast, contentDescription = null)
                }
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = info.title.ifBlank { info.deviceName },
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (secondLine.isNotBlank()) {
                        Text(
                            text = secondLine,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.7f),
                        )
                    }
                }
                Spacer(Modifier.width(4.dp))
                Icon(
                    // A bar pinned to the bottom edge opens upward, so its arrow points up while it
                    // is closed; the player's bar opens downward and keeps the other arrow.
                    imageVector = if (expanded == pinned) {
                        Icons.Default.KeyboardArrowDown
                    } else {
                        Icons.Default.KeyboardArrowUp
                    },
                    contentDescription = toggleLabel,
                    modifier = Modifier.size(20.dp),
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = if (info.lost) lostText else info.deviceName,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (info.lost) {
                                MaterialTheme.colorScheme.error
                            } else {
                                Color.White.copy(alpha = 0.55f)
                            },
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = positionText,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.8f),
                        )
                    }
                    // The seek bar and the rows under it are pinned left to right, the way the
                    // player's own controls are: in an Arabic layout the transport row mirrored, so
                    // rewind sat to the right of play and forward to its left, and the sliders
                    // filled from the wrong end. Nothing that carries Arabic text is inside this:
                    // the labels and the time pair above it keep the paragraph's own direction, and
                    // the pair is isolated on its own.
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Slider(
                            value = dragFraction ?: if (info.durationMs <= 0L) {
                                0f
                            } else {
                                (info.positionMs.toFloat() / info.durationMs).coerceIn(0f, 1f)
                            },
                            onValueChange = { dragFraction = it },
                            onValueChangeFinished = {
                                val fraction = dragFraction
                                if (fraction != null && info.durationMs > 0L) {
                                    val target = (fraction * info.durationMs).toLong()
                                    // The buttons count from here too: the bar asked for this
                                    // position, whatever the set last reported.
                                    commandedPosition = target
                                    CastController.seekTo(target)
                                }
                                dragFraction = null
                            },
                            enabled = info.durationMs > 0L,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            // Pinned left to right, not mirrored: back on the left, forward on the
                            // right, the episode before and after at the ends, play in the middle, and
                            // the X to end the cast altogether. This comment used to say the opposite
                            // of what the row did, and the row itself still mirrored while the icons -
                            // the plain Skip ones, which do not follow the layout direction - did not:
                            // in Arabic the right-hand button went back and the left-hand one forward.
                            // Pinned from outside, by the provider that wraps this row and the slider
                            // together at the top of the bar - a provider inside a row's content never
                            // reaches the row itself.
                            CastBarIcon(
                                icon = Icons.Default.SkipPrevious,
                                label = stringResource(AYMR.strings.pref_cast_previous),
                                enabled = info.canSwitch,
                                onClick = { CastController.previousEpisode() },
                            )
                            CastBarButton(text = backMinuteLabel) {
                                seekBy(-60_000L)
                            }
                            CastBarButton(text = backTenLabel) {
                                seekBy(-10_000L)
                            }
                            Spacer(Modifier.weight(1f))
                            CastBarIcon(
                                icon = if (info.playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                                label = if (info.playing) {
                                    stringResource(AYMR.strings.cast_bar_pause)
                                } else {
                                    stringResource(AYMR.strings.cast_bar_play)
                                },
                                onClick = {
                                    if (info.playing) CastController.pause() else CastController.resume()
                                },
                            )
                            Spacer(Modifier.weight(1f))
                            CastBarButton(text = forwardTenLabel) {
                                seekBy(10_000L)
                            }
                            CastBarButton(text = forwardMinuteLabel) {
                                seekBy(60_000L)
                            }
                            CastBarIcon(
                                icon = Icons.Default.SkipNext,
                                label = stringResource(AYMR.strings.pref_cast_next),
                                enabled = info.canSwitch,
                                onClick = { CastController.nextEpisode() },
                            )
                            CastBarIcon(
                                icon = Icons.Default.Close,
                                label = stringResource(AYMR.strings.pref_cast_unlink),
                                onClick = { CastController.stop() },
                            )
                        }
                        // A set with no volume service gets no volume row: the controls were drawn
                        // enabled and every press was dropped, because the bar only shows what the
                        // set reports back. The level row below still works, it goes through this
                        // phone's stream.
                        if (info.volumeSupported) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                // Sound on is a speaker with its waves, not a speaker with none: the
                                // muted glyph on an unmuted set read as muted.
                                VolumeIcon(
                                    icon = if (commandedMute) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                                    enabled = true,
                                    label = if (commandedMute) {
                                        stringResource(AYMR.strings.cast_bar_unmute)
                                    } else {
                                        stringResource(AYMR.strings.cast_bar_mute)
                                    },
                                    onClick = { toggleMute() },
                                )
                                VolumeIcon(
                                    icon = Icons.Default.VolumeDown,
                                    enabled = true,
                                    label = stringResource(AYMR.strings.pref_cast_volume_down),
                                    onClick = { stepVolume(-1) },
                                )
                                Slider(
                                    value = (dragVolume ?: info.volume).coerceIn(0f, 1f),
                                    onValueChange = {
                                        dragVolume = it
                                        requestVolume(it)
                                    },
                                    onValueChangeFinished = { dragVolume = null },
                                    valueRange = 0f..1f,
                                    enabled = true,
                                    modifier = Modifier.weight(1f),
                                )
                                VolumeIcon(
                                    icon = Icons.Default.VolumeUp,
                                    enabled = true,
                                    label = stringResource(AYMR.strings.pref_cast_volume_up),
                                    onClick = { stepVolume(1) },
                                )
                            }
                        }
                        // Closed before the rows that carry Arabic labels: those stay in the
                        // paragraph's own direction.
                    }
                    // Subtitles on a cast: one track, sent with the load and never again, so this
                    // is a switch and not a picker. Outside the pinned block on purpose: the row
                    // carries a sentence, and that block is closed before anything that carries
                    // Arabic text.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CastBarIcon(
                            icon = Icons.Default.Subtitles,
                            label = stringResource(AYMR.strings.pref_player_subtitle),
                            enabled = info.subtitleTrackLoaded == true,
                            onClick = { CastController.toggleSubtitles() },
                        )
                        val subtitleNote = when (info.subtitleTrackLoaded) {
                            null -> stringResource(AYMR.strings.cast_subs_cannot)
                            false -> stringResource(AYMR.strings.cast_subs_none_sent)
                            true -> if (info.subtitlesOn) {
                                stringResource(AYMR.strings.cast_subs_on)
                            } else {
                                stringResource(AYMR.strings.cast_subs_off)
                            }
                        }
                        Text(
                            text = subtitleNote,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = if (info.subtitleTrackLoaded == true) 1f else 0.7f),
                        )
                    }
                    // The row under the volume: how much of the sound is taken off before the set
                    // plays it, for a set that is still loud at its own lowest step. Nothing here
                    // asks the set what it can do - the first press finds out and the row shows
                    // what came of it.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        CastBarButton(text = "\u2212", enabled = info.gainAvailable) { stepGain(-1) }
                        Text(
                            // The formatter for the digits, and the % sign stays in the string resource
                            // so where it goes is still a translation decision.
                            text = stringResource(
                                AYMR.strings.cast_volume_gain_percent,
                                formatEpisodeNumber(gainPercent.toDouble()),
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = if (gainActive) 1f else 0.7f),
                            textAlign = TextAlign.Center,
                            modifier = Modifier.weight(1f),
                        )
                        CastBarButton(text = "+", enabled = info.gainAvailable) { stepGain(1) }
                        CastBarButton(
                            text = stringResource(AYMR.strings.cast_volume_below_floor),
                            active = gainActive,
                            enabled = info.gainAvailable,
                        ) {
                            setGain(if (gainActive) 100 else GAIN_START)
                        }
                    }
                    if (!info.gainAvailable) {
                        // Said where the row is, not after a press: on this cast there is no level
                        // to set at all.
                        Text(
                            text = stringResource(AYMR.strings.cast_volume_gain_unsupported),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.55f),
                        )
                    } else if (volumeUnsupported) {
                        Text(
                            text = stringResource(AYMR.strings.cast_volume_fixed),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.55f),
                        )
                    } else if (info.gainMode == STAGE_PREPARING) {
                        // The stream this phone makes is being written and the set has not been
                        // touched: the wait is said here rather than left as a button that seems not
                        // to work, and it is said instead of "use the TV's volume", not as well as.
                        Text(
                            text = stringResource(AYMR.strings.cast_volume_gain_preparing),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.7f),
                        )
                    } else if (info.gainMode == STAGE_SWITCHING) {
                        // The set is being moved onto the stream: one switch, and this is what it
                        // looks like while it happens.
                        Text(
                            text = stringResource(AYMR.strings.cast_volume_gain_switching),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.7f),
                        )
                    } else if (info.gainMode == STAGE_SUBTITLES) {
                        // The press to 100% was turned down because the subtitle is burned into the
                        // picture at this level: the number stays where it is and this says why.
                        Text(
                            text = stringResource(AYMR.strings.cast_volume_gain_subtitles),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.7f),
                        )
                    } else if (info.gainMode == STAGE_UNKNOWN) {
                        // The set would not say the level it holds: the bar says it does not know,
                        // instead of a percentage nothing put there and no line under it.
                        Text(
                            text = stringResource(AYMR.strings.cast_volume_gain_unknown),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.7f),
                        )
                    } else if (gainActive && info.gainMode == STAGE_PARTIAL) {
                        // The stream is being gained, but the segment playing now could not be
                        // rebuilt exactly and went out as it came: he hears one segment louder than
                        // the ones around it, and this is the line that says why instead of leaving
                        // him to wonder whether the level is on at all.
                        Text(
                            text = stringResource(AYMR.strings.cast_volume_gain_partial),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.7f),
                        )
                    } else if (gainActive && info.gainMode == STAGE_APPLIED) {
                        // The level is in the sound the set is playing, so nothing here needs doing.
                        // Saying it is the difference between a level that works and a number that
                        // changed on its own.
                        Text(
                            text = stringResource(AYMR.strings.cast_volume_gain_applied),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.55f),
                        )
                    } else if (info.gainUnsupported) {
                        // Not only while a level is on: the level that was refused has already been
                        // put back to 100, so `gainActive` is false at exactly the moment this line
                        // is the one thing that explains why the press did nothing.
                        Text(
                            text = stringResource(AYMR.strings.cast_volume_gain_unsupported),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.55f),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Where "below the minimum" lands on the first press.
 *
 * The level is a linear amplitude (DlnaAudioGain.gainFactor is percent/100), so 80 was about -1.9 dB -
 * a number that moved and a sound that did not. 40 is about -8 dB: the first press is heard, and the
 * arrows fine-tune from there.
 */
private const val GAIN_START = 40

/** The four states the bar draws for the level, as the session names them. */
private const val STAGE_PREPARING = "PREPARING"
private const val STAGE_UNKNOWN = "UNKNOWN"
private const val STAGE_SWITCHING = "SWITCHING"
private const val STAGE_APPLIED = "APPLIED"
private const val STAGE_PARTIAL = "PARTIAL"
private const val STAGE_SUBTITLES = "SUBTITLES"

/** One press of the buttons while the reduction is on. */
private const val GAIN_STEP = 10

/** The quietest the sound is taken down to: a tenth of the level it came at. */
private const val GAIN_MIN = 10

/** One step of the TV's own volume: one of the hundred steps a DLNA set takes. */
private const val VOLUME_STEP = 0.01f

/**
 * The furthest one press may ask for, for a set whose own steps are coarser than one.
 *
 * The same ceiling the notification shade's buttons use (CastNotificationService's
 * MAX_VOLUME_STEP). At a lower number here the bar gave up on a set the shade could still move, so
 * one press said «this TV cannot be turned down» while the shade turned it down.
 */
private const val VOLUME_MAX_STEP = 0.25f

/** How often the bar reads the TV's own volume back while it is open. */
private const val VOLUME_REFRESH_MS = 1_500L

/** How long the TV has to report a volume change back before its volume counts as not controllable. */
private const val VOLUME_CONFIRM_TIMEOUT_MS = 5_000L

/**
 * Volumes closer than this count as the same value. It has to stay below one step, or a press that
 * asks for exactly one unit looks like no change and is dropped.
 */
private const val VOLUME_EPSILON = 0.004f

@Composable
private fun CastBarButton(text: String, active: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = if (active) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.85f)
        } else {
            Color.White.copy(alpha = 0.12f)
        },
        modifier = Modifier.clickable(enabled = enabled, onClick = onClick),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            // A control that cannot do anything here is drawn faded and does not take a press.
            color = if (enabled) Color.White else Color.White.copy(alpha = 0.4f),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun CastBarIcon(
    icon: ImageVector,
    label: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Icon(
        imageVector = icon,
        // A button drawn as an icon is nothing to a screen reader without a name, and every one of
        // these was unnamed.
        contentDescription = label,
        // A button that cannot do anything is drawn faded rather than looking pressable: the bar's
        // next and previous have no queue to move through once the player that started the cast is
        // closed.
        tint = if (enabled) Color.White else Color.White.copy(alpha = 0.4f),
        modifier = Modifier
            .size(28.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(2.dp),
    )
}

/**
 * The speaker on the left and on the right of the TV volume slider.
 *
 * A set that ignores the step is not shown by a faded icon: the buttons stay as they are, and the
 * line under the row says the set keeps its own volume. A button that looks half gone reads as a
 * button that is not there at all.
 */
@Composable
private fun VolumeIcon(icon: ImageVector, enabled: Boolean, label: String? = null, onClick: () -> Unit) {
    Icon(
        imageVector = icon,
        contentDescription = label,
        tint = Color.White,
        modifier = Modifier
            .size(28.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(2.dp),
    )
}
