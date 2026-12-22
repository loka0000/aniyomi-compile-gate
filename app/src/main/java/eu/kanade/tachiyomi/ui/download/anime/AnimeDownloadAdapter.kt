package eu.kanade.tachiyomi.ui.download.anime

import android.view.MenuItem
import eu.davidea.flexibleadapter.FlexibleAdapter
import eu.davidea.flexibleadapter.items.AbstractFlexibleItem

/**
 * Adapter storing a list of downloads.
 *
 * @param downloadItemListener Listener called when an item of the list is released.
 */
class AnimeDownloadAdapter(val downloadItemListener: DownloadItemListener) : FlexibleAdapter<AbstractFlexibleItem<*>>(
    null,
    downloadItemListener,
    true,
) {

    override fun shouldMove(fromPosition: Int, toPosition: Int): Boolean {
        // Don't let sub-items changing group
        return getHeaderOf(getItem(fromPosition)) == getHeaderOf(getItem(toPosition))
    }

    interface DownloadItemListener {
        fun onItemReleased(position: Int)
        fun onMenuItemClick(position: Int, menuItem: MenuItem)

        /** Called when the pause button of one running download is pressed. */
        fun onStopClick(download: eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload)

        /** Called when the resume button of a paused download is pressed. */
        fun onResumeClick(download: eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload)

        /** Called when the retry button of a download the downloader gave up on is pressed. */
        fun onRetryClick(download: eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload)
    }
}
