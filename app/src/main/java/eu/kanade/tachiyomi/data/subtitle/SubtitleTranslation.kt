package eu.kanade.tachiyomi.data.subtitle

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import eu.kanade.tachiyomi.ui.player.settings.SubtitlePreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume

/**
 * Subtitle translation on the device, into Arabic, with no account and no key.
 *
 * ML Kit's own models are used, unbundled: the app carries the client and the Arabic model is
 * downloaded to the phone the first time it is asked for. Nothing is sent anywhere, and nothing
 * happens at all until he asks for a translation - this object holds no timer and no startup work.
 *
 * The path that is promised is English to Arabic. Any other source language is translated through
 * English inside the model, which costs quality, and the caller says so rather than pretending the
 * two are the same.
 */
object SubtitleTranslation {

    /** What the model is doing, so the player can say it and he can decide to wait or not. */
    sealed interface ModelState {
        /** Nothing has been asked for yet: no download, no network, nothing. */
        data object Idle : ModelState

        /**
         * The Arabic model is being downloaded.
         *
         * No percentage: ML Kit reports success or failure for a model download and nothing in
         * between, so a bar here would be invented. The player says it is downloading and shows the
         * cues being translated once it starts.
         */
        data object Downloading : ModelState

        data object Ready : ModelState

        /** Something stopped it; the episode keeps the track it had. The reason is said in the sheet. */
        data class Failed(val reason: Reason) : ModelState
    }

    /** Why a translation did not happen, in the few cases worth telling him apart. */
    enum class Reason {
        /** The track is not in a language the translator has a model for. */
        NotSupported,

        /** The Arabic model could not be downloaded. */
        DownloadFailed,

        /** The track is already in Arabic, so there was nothing to translate. */
        AlreadyArabic,

        /** Anything else: the file could not be read, or the model answered nothing. */
        Failed,
    }

    /** Arabic, which is the only target: he watches in Arabic and it is not a setting. */
    private const val ARABIC = TranslateLanguage.ARABIC

    /** What an unsure identification falls back to. */
    private const val FALLBACK = TranslateLanguage.ENGLISH

    /** ML Kit's own answer for "I cannot tell". */
    private const val UNKNOWN = "und"

    /**
     * The language a track is in, identified from its text.
     *
     * A few cues are enough and a whole file is not needed. An Arabic track comes back as Arabic,
     * which is how the caller knows there is nothing to translate; anything ML Kit is unsure about
     * is taken as English, because that is the pair this promises and the one that reads best.
     */
    suspend fun identify(text: String): String {
        if (text.isBlank()) return FALLBACK
        val sample = text.take(SAMPLE_CHARS)
        val code = suspendCancellableCoroutine { continuation ->
            LanguageIdentification.getClient().identifyLanguage(sample)
                .addOnSuccessListener { continuation.resume(it) }
                .addOnFailureListener { continuation.resume(UNKNOWN) }
        }
        return if (code.isNullOrBlank() || code == UNKNOWN) FALLBACK else code
    }

    /** Whether a track is already Arabic, in which case there is nothing to translate. */
    fun isArabic(language: String): Boolean = language.equals(ARABIC, ignoreCase = true)

    /**
     * Translates a whole track's cues into Arabic, one after another, and answers with the file body.
     *
     * The translator is downloaded first when it is not on the phone yet, and every failure is
     * answered with null: the episode then keeps the track it was playing, which is what a subtitle
     * that could not be made should cost him.
     *
     * @param onProgress called with how many cues are done and how many there are.
     */
    suspend fun translate(
        cues: List<SubtitleTranslator.Cue>,
        language: String,
        onState: (ModelState) -> Unit,
        onProgress: (done: Int, total: Int) -> Unit,
    ): String? {
        if (cues.isEmpty()) return null
        // language-id knows more languages than the translator has models for, so the tag is asked of
        // the translator itself: a Persian or Urdu track is identified fine and then has nothing to
        // translate into Arabic with, and asking here is how that is said instead of thrown.
        val source = TranslateLanguage.fromLanguageTag(language)
        if (source == null) {
            onState(ModelState.Failed(Reason.NotSupported))
            return null
        }
        return try {
            val translator = Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(source)
                    .setTargetLanguage(ARABIC)
                    .build(),
            )
            try {
                onState(ModelState.Downloading)
                val ready = suspendCancellableCoroutine { continuation ->
                    translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
                        .addOnSuccessListener { continuation.resume(true) }
                        .addOnFailureListener { continuation.resume(false) }
                }
                if (ready != true) {
                    onState(ModelState.Failed(Reason.DownloadFailed))
                    return null
                }
                onState(ModelState.Ready)
                var done = 0
                // Each cue on its own. The cue before is not glued on: the translator has no way to
                // tell the context from the line, and the answer came back with its line breaks, so a
                // cue of two lines lost one of them on every cue but the first.
                val translated = SubtitleTranslator.translate(cues) { text, _ ->
                    val answer = suspendCancellableCoroutine<String?> { continuation ->
                        translator.translate(text)
                            .addOnSuccessListener { continuation.resume(it) }
                            .addOnFailureListener { continuation.resume(null) }
                    }
                    done++
                    onProgress(done, cues.size)
                    answer.orEmpty()
                }
                SubtitleTranslator.render(cues, translated)
            } finally {
                runCatching { translator.close() }
            }
        } catch (e: CancellationException) {
            // A cancelled run is not a failed one: it is thrown on, so nothing downstream treats a
            // half-done track as an answer.
            throw e
        } catch (e: Exception) {
            onState(ModelState.Failed(Reason.Failed))
            null
        }
    }

    /**
     * The Arabic track for one episode, from the cache when it is there and by translating when it is
     * not.
     *
     * The cache is keyed by the episode's address and the source track, so opening the episode again
     * attaches the file with no work and no network, and a different source track is translated on its
     * own instead of being handed another language's answer.
     *
     * @return the file, or null when there is nothing to translate or the translation failed.
     */
    suspend fun file(
        preferences: SubtitlePreferences,
        videoUrl: String,
        sourceTrackKey: String,
        episodeId: Long,
        sourceFile: File,
        onState: (ModelState) -> Unit,
        onProgress: (done: Int, total: Int) -> Unit,
    ): File? = withContext(Dispatchers.IO) {
        val target = preferences.translatedSubtitleFile(videoUrl, sourceTrackKey, episodeId)
        if (target.length() > 0L) return@withContext target
        // Read through the app's one subtitle reader: a Windows-1256 Arabic file read as UTF-8 came
        // out as replacement characters, was not recognised as Arabic, and was translated from that
        // and cached under the episode's key - and a UTF-16 file found no cue at all, so pressing
        // translate said it had not been made, for ever.
        val body = runCatching { SubtitleText.read(sourceFile).text }.getOrNull() ?: return@withContext null
        val format = SubtitleTranslator.Format.of(sourceFile.name, body.take(400))
        val cues = SubtitleTranslator.cues(format, body)
        if (cues.isEmpty()) return@withContext null
        // What language the track is in decides whether there is anything to do at all: an Arabic
        // track translated into Arabic is worse than no translation, and it would be cached as one.
        val language = identify(cues.joinToString(" ") { it.text })
        if (isArabic(language)) {
            // Its own answer rather than a failure: the track needed nothing, and the sheet says that
            // instead of «the translation could not be made» about a track that is already Arabic.
            onState(ModelState.Failed(Reason.AlreadyArabic))
            return@withContext null
        }
        val translated = translate(cues, language, onState, onProgress) ?: return@withContext null
        // Written beside the target and moved onto it, so a run that is stopped part-way - the player
        // closed, the app killed - never leaves half a file that a later open reads as a finished
        // translation. The move is what makes the file appear, and it appears whole or not at all.
        val partial = File(target.absolutePath + ".part")
        // A phone with no free space answers null here, the way every other failure in this file does:
        // an IOException thrown out of this coroutine reaches no handler and closes the app.
        if (runCatching { partial.writeText(translated) }.isFailure) {
            runCatching { partial.delete() }
            return@withContext null
        }
        if (!partial.renameTo(target)) {
            partial.delete()
            return@withContext null
        }
        preferences.pruneArabicSubtitles()
        target
    }

    /** How much text is enough to tell what language a track is in. */
    private const val SAMPLE_CHARS = 600
}
