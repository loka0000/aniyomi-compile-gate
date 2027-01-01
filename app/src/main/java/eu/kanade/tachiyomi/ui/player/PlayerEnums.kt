/*
 * Copyright 2024 Abdallah Mehiz
 * https://github.com/abdallahmehiz/mpvKt
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package eu.kanade.tachiyomi.ui.player

import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.ui.player.settings.DecoderPreferences
import tachiyomi.core.common.preference.Preference
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR

/**
 * Results of the set as art feature.
 */
enum class SetAsArt {
    Success,
    AddToLibraryFirst,
    Error,
}

enum class ArtType {
    Cover,
    Background,
    Thumbnail,
}

enum class PlayerOrientation(val titleRes: StringResource) {
    Free(MR.strings.rotation_free),
    Video(AYMR.strings.rotation_video),
    Portrait(MR.strings.rotation_portrait),
    ReversePortrait(MR.strings.rotation_reverse_portrait),
    SensorPortrait(AYMR.strings.rotation_sensor_portrait),
    Landscape(MR.strings.rotation_landscape),
    ReverseLandscape(AYMR.strings.rotation_reverse_landscape),
    SensorLandscape(AYMR.strings.rotation_sensor_landscape),
}

/**
 * How the picture is fitted, in the order a single tap on the resize button walks them: the whole
 * picture, then the screen filled by cutting, then the screen filled by stretching, then a shape
 * imposed on the picture - wide, then tall, then square.
 *
 * The order is the cycle: the button reads it from here, so a mode added here is a mode the button
 * walks, the sheet offers and the long-press dialog lists, without a second list to keep in step.
 */
enum class VideoAspect(val titleRes: StringResource) {
    Fit(AYMR.strings.video_fit_screen),
    Crop(AYMR.strings.video_crop_screen),
    Stretch(AYMR.strings.video_stretch_screen),
    Ratio16x9(AYMR.strings.video_ratio_16_9),
    Ratio4x3(AYMR.strings.video_ratio_4_3),
    Ratio9x16(AYMR.strings.video_ratio_9_16),
    Ratio1x1(AYMR.strings.video_ratio_1_1),
}

/** Which decoder the Media3 engine asks for. */
enum class DecoderMode(val titleRes: StringResource) {
    /** Whatever the phone offers, with the engine's own fallback when one refuses a stream. */
    Automatic(AYMR.strings.player_decoder_automatic),

    /**
     * Kept for a stored value only: it is what the engine does by itself, and the settings row does
     * not offer it, because a row that promises a hardware lock nothing implements is a lie.
     */
    Hardware(AYMR.strings.player_decoder_hardware),

    /** Software decoding: slower, and it draws exactly what the stream says. */
    Software(AYMR.strings.player_decoder_software),
}

/**
 * What the long press on the resize or rotate button asks: keep this change for every episode of the
 * series being watched. A single tap is not this - it changes the app-wide setting.
 *
 * There used to be a third scope, «this episode only». It lived in memory alone, so a mode picked for
 * one episode was gone as soon as he left the player and came back - the same complaint the resize
 * work exists to fix, one scope smaller. The two scopes he asked for are these: everything, or this
 * series.
 */
enum class PlayerChangeScope(val titleRes: StringResource) {
    Series(AYMR.strings.player_change_scope_series),

    /**
     * Drops the series' own choice and goes back to the app-wide one.
     *
     * Without it a series that had been long-pressed once was pinned for good: nothing else ever
     * cleared the stored value, so a single tap stopped sticking for that series and the only way out
     * was to never use the long press. A single tap must not clear it - his rule is that a tap applies
     * to everything except the series he set differently.
     */
    Default(AYMR.strings.player_change_scope_default),
}

/**
 * Action performed by a button, like double tap or media controls
 */
enum class SingleActionGesture(val stringRes: StringResource) {
    None(stringRes = AYMR.strings.single_action_none),
    Seek(stringRes = AYMR.strings.single_action_seek),
    PlayPause(stringRes = AYMR.strings.single_action_playpause),
    Switch(stringRes = AYMR.strings.single_action_switch),
    Custom(stringRes = AYMR.strings.single_action_custom),
}

/**
 * Key codes sent through the `Custom` option in gestures
 */
enum class CustomKeyCodes(val keyCode: String) {
    DoubleTapLeft("0x10001"),
    DoubleTapCenter("0x10002"),
    DoubleTapRight("0x10003"),
    MediaPrevious("0x10004"),
    MediaPlay("0x10005"),
    MediaNext("0x10006"),
}

enum class Decoder(val title: String, val value: String) {
    AutoCopy("Auto", "auto-copy"),
    Auto("Auto", "auto"),
    SW("SW", "no"),
    HW("HW", "mediacodec-copy"),
    HWPlus("HW+", "mediacodec"),
}

fun getDecoderFromValue(value: String): Decoder {
    return Decoder.entries.first { it.value == value }
}

/**
 * The decoder mpv reports, or [fallback] when mpv is not up yet or reports a value this build does
 * not know. Reading an mpv property before mpv exists returns null, and that used to crash the
 * player as soon as it opened.
 *
 * The fallback is not a guess at what mpv will do: it is the decoder the same preference picks for
 * mpv's own "hwdec" option in AniyomiMPVView.initOptions, which is "auto" or "no".
 */
fun decoderFromMpvValue(value: String?, fallback: Decoder = Decoder.Auto): Decoder {
    if (value == null) return fallback
    return Decoder.entries.firstOrNull { it.value == value } ?: fallback
}

enum class Debanding {
    None,
    CPU,
    GPU,
}

enum class Sheets {
    None,

    /** Every option the player has, in one list he pins from. */
    PlayerActions,
    PlaybackSpeed,
    AspectRatio,
    SubtitleTracks,
    AudioTracks,
    QualityTracks,
    Chapters,
    More,
    Screenshot,
}

enum class Panels {
    None,
    SubtitleSettings,
    SubtitleDelay,
    AudioDelay,
    VideoFilters,
}

sealed class Dialogs {
    data object None : Dialogs()
    data object EpisodeList : Dialogs()
    data class IntegerPicker(
        val defaultValue: Int,
        val minValue: Int,
        val maxValue: Int,
        val step: Int,
        val nameFormat: String,
        val title: String,
        val onChange: (Int) -> Unit,
        val onDismissRequest: () -> Unit,
    ) : Dialogs()
}

sealed class PlayerUpdates {
    data object None : PlayerUpdates()
    data object DoubleSpeed : PlayerUpdates()
    data object AspectRatio : PlayerUpdates()
    data class ShowText(val value: String) : PlayerUpdates()
    data class ShowTextResource(val textResource: StringResource) : PlayerUpdates()
}

enum class VideoFilters(
    val titleRes: StringResource,
    val preference: (DecoderPreferences) -> Preference<Int>,
    val mpvProperty: String,
) {
    BRIGHTNESS(
        AYMR.strings.player_sheets_filters_brightness,
        { it.brightnessFilter() },
        "brightness",
    ),
    SATURATION(
        AYMR.strings.player_sheets_filters_Saturation,
        { it.saturationFilter() },
        "saturation",
    ),
    CONTRAST(
        AYMR.strings.player_sheets_filters_contrast,
        { it.contrastFilter() },
        "contrast",
    ),
    GAMMA(
        AYMR.strings.player_sheets_filters_gamma,
        { it.gammaFilter() },
        "gamma",
    ),
    HUE(
        AYMR.strings.player_sheets_filters_hue,
        { it.hueFilter() },
        "hue",
    ),
}

/**
 * Everything the player can do, named so it can stand on the screen or be folded into the ⋮ list.
 *
 * The strip used to be written out by hand in the order the buttons happened to be added, and four of
 * those buttons did something else entirely under a long press. Now the strip draws the actions he
 * pinned, the sheet lists them all, and a long press means one thing in both places: pin it, or hide
 * it.
 */
enum class PlayerAction {
    Lock,
    Rotate,
    RotateScope,
    Aspect,
    AspectScope,
    SpeedStep,
    SpeedBoost,
    Quality,
    Subtitles,
    Audio,
    SubtitleDelay,
    CoverBar,
    CoverBarSettings,
    Screenshot,
    Cast,
    Pip,
    AutoPlay,
    EngineSwitch,
    More,
    ;

    companion object {
        /**
         * The strip as it was before he could arrange it, in the same order, so the update moves
         * nothing on his screen until he decides to move it.
         */
        val DEFAULT_PINNED = listOf(
            Lock,
            Rotate,
            Aspect,
            SpeedStep,
            Quality,
            Subtitles,
            Audio,
            SubtitleDelay,
            CoverBar,
            Screenshot,
            Cast,
            Pip,
            AutoPlay,
            EngineSwitch,
        )

        /** The actions he keeps on the screen, in this enum's order, from the names he stored. */
        fun pinned(names: Set<String>): List<PlayerAction> =
            entries.filter { it.name in names && it !in NOT_PINNABLE }

        /**
         * The rows the strip cannot draw as buttons.
         *
         * The three scope dialogs and More are settings, and More is already the ⋮ that opens this
         * list. They were offered the same long press as everything else and said «مثبّت على الشاشة»,
         * so a pin that could never show anything promised something the screen did not do. They are
         * not offered a pin at all now, and a name stored from before is ignored by [pinned].
         */
        val NOT_PINNABLE = setOf(Rotate, Aspect, RotateScope, AspectScope, CoverBarSettings, More)

        /**
         * The actions that open a sheet or a panel of their own.
         *
         * A row in the ⋮ list that opens something must not also close the list: the sheet it just
         * opened was written and then overwritten by the close, so quality, subtitles, audio,
         * screenshot and More all closed the list and showed nothing.
         */
        val OPEN_SOMETHING = setOf(Quality, Subtitles, Audio, SubtitleDelay, Screenshot, More)
    }
}
