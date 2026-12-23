package mihon.core.migration.migrations

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import eu.kanade.tachiyomi.ui.player.settings.GesturePreferences
import eu.kanade.tachiyomi.ui.player.settings.PlayerPreferences
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext

class MovePlayerPreferencesMigration : Migration {
    override val version = 93f

    // more migrations for player prefs
    @Suppress("SwallowedException")
    override suspend fun invoke(migrationContext: MigrationContext): Boolean {
        val context = migrationContext.get<Application>() ?: return false
        val playerPreferences = migrationContext.get<PlayerPreferences>() ?: return false
        val gesturePreferences = migrationContext.get<GesturePreferences>() ?: return false
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)

        listOf(
            playerPreferences.defaultPlayerOrientationType(),
            gesturePreferences.skipLengthPreference(),
        ).forEach { pref ->
            if (pref.isSet()) {
                prefs.edit {
                    val oldString = try {
                        prefs.getString(pref.key(), null)
                    } catch (e: ClassCastException) {
                        null
                    } ?: return@edit
                    val newInt = oldString.toIntOrNull() ?: return@edit
                    putInt(pref.key(), newInt)
                }
                val trackingQueuePref =
                    context.getSharedPreferences("tracking_queue", Context.MODE_PRIVATE)
                trackingQueuePref.all.forEach {
                    // The old value was "<something>:<chapter>", and the queue now also holds keys
                    // and values this reader cannot take - an anime entry's "r:..." key or a
                    // "<episode>|<remoteId>" value. A migration that throws is worse than one that
                    // does nothing, so anything that does not read cleanly is left where it is.
                    val parts = it.value.toString().split(":")
                    val lastChapterRead = parts.getOrNull(1)?.toFloatOrNull() ?: return@forEach
                    if (it.key.toLongOrNull() == null) return@forEach
                    trackingQueuePref.edit {
                        remove(it.key)
                        putFloat(it.key, lastChapterRead)
                    }
                }
            }
        }

        return true
    }
}
