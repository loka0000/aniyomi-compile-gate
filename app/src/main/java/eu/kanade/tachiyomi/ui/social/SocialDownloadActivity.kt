package eu.kanade.tachiyomi.ui.social

import android.content.Intent
import android.os.Bundle
import androidx.core.view.WindowCompat
import eu.kanade.presentation.download.SocialDownloadDialog
import eu.kanade.tachiyomi.ui.base.activity.BaseActivity
import eu.kanade.tachiyomi.util.view.setComposeContent
import tachiyomi.domain.feature.service.FeaturePreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Takes a link shared from another app and hands it to the social download, so sharing a video
 * from anywhere lands in the «Aniyomi videos» folder.
 */
class SocialDownloadActivity : BaseActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val links = intent.sharedLinks()
        if (links.isEmpty() || !Injekt.get<FeaturePreferences>().socialDownloads().get()) {
            finish()
            return
        }

        setComposeContent {
            SocialDownloadDialog(
                onDismissRequest = { finish() },
                initialLinks = links,
            )
        }
    }

    /**
     * Every link the share carried, in the order it was written.
     *
     * A share can hold more than one link - a post that quotes another video, or a message with
     * several of them - so all of them are read, and the dialog offers them to choose from.
     */
    private fun Intent.sharedLinks(): List<String> {
        val text = getStringExtra(Intent.EXTRA_TEXT)
        val found = text?.let { LINK.findAll(it).map { match -> match.value }.toList() }.orEmpty()
        return found.distinct()
    }

    companion object {
        private val LINK = Regex("""https?://\S+""")
    }
}
