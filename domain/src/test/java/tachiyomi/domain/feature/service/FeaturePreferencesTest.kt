package tachiyomi.domain.feature.service

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore

/**
 * Tapping an episode plays it. The server sheet sits behind this switch, and the switch ships off,
 * so a tap reaches the player without a sheet on an install where nobody turned it on.
 */
class FeaturePreferencesTest {

    @Test
    fun `the servers sheet is off by default`() {
        val preferences = FeaturePreferences(InMemoryPreferenceStore())

        preferences.serversSheet().get() shouldBe false
    }
}
