package eu.kanade.tachiyomi.ui.player

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * The player reads the decoder from mpv while its view model is being built. mpv may not be up at
 * that point, so the property can come back null, and a value this build does not know must not
 * throw either. Both cases fall back to the decoder the same preference hands mpv at startup.
 */
class PlayerDecoderMappingTest {

    @Test
    fun `null from mpv falls back to the configured default`() {
        assertEquals(Decoder.Auto, decoderFromMpvValue(null))
        assertEquals(Decoder.SW, decoderFromMpvValue(null, fallback = Decoder.SW))
    }

    @Test
    fun `unknown mpv value falls back to the configured default`() {
        assertEquals(Decoder.Auto, decoderFromMpvValue("auto-safe"))
        assertEquals(Decoder.Auto, decoderFromMpvValue(""))
        assertEquals(Decoder.SW, decoderFromMpvValue("vaapi", fallback = Decoder.SW))
    }

    @Test
    fun `known mpv values keep their decoder`() {
        assertEquals(Decoder.SW, decoderFromMpvValue("no"))
        assertEquals(Decoder.Auto, decoderFromMpvValue("auto"))
        assertEquals(Decoder.AutoCopy, decoderFromMpvValue("auto-copy"))
        assertEquals(Decoder.HW, decoderFromMpvValue("mediacodec-copy"))
        assertEquals(Decoder.HWPlus, decoderFromMpvValue("mediacodec"))
    }
}
