package eu.kanade.tachiyomi.ui.download.anime

import android.text.format.Formatter
import android.view.View
import androidx.recyclerview.widget.ItemTouchHelper
import eu.davidea.viewholders.FlexibleViewHolder
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadManager
import eu.kanade.tachiyomi.data.download.anime.AnimeDownloadProvider
import eu.kanade.tachiyomi.data.download.anime.DOWNLOADED_QUALITY_FILE
import eu.kanade.tachiyomi.data.download.anime.DownloadStatsFormatter
import eu.kanade.tachiyomi.data.download.anime.model.AnimeDownload
import eu.kanade.tachiyomi.databinding.DownloadItemBinding
import eu.kanade.tachiyomi.util.view.popupMenu
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Class used to hold the data of a download.
 * All the elements from the layout file "download_item" are available in this class.
 *
 * @param view the inflated view for this holder.
 * @constructor creates a new download holder.
 */
class AnimeDownloadHolder(private val view: View, val adapter: AnimeDownloadAdapter) :
    FlexibleViewHolder(view, adapter) {

    private val binding = DownloadItemBinding.bind(view)

    init {
        setDragHandleView(binding.reorder)
        binding.menu.setOnClickListener { it.post { showPopupMenu(it) } }
        // The row's own button pauses this download, and starts it again once it is paused: it
        // stays a row either way. Everything in the queue is stopped from the downloads page
        // itself, so the two are never the same press.
        binding.pauseResume.setOnClickListener {
            when (download.status) {
                AnimeDownload.State.PAUSED -> adapter.downloadItemListener.onResumeClick(download)
                // A row the downloader gave up on has nothing to pause and nothing to resume: its
                // button tries the download again, from what it already fetched.
                AnimeDownload.State.ERROR -> adapter.downloadItemListener.onRetryClick(download)
                else -> adapter.downloadItemListener.onStopClick(download)
            }
        }
    }

    private val downloadManager = Injekt.get<AnimeDownloadManager>()
    private val downloadProvider = Injekt.get<AnimeDownloadProvider>()

    private lateinit var download: AnimeDownload

    /**
     * Binds this holder with the given category.
     *
     * @param download the download to bind.
     */
    fun bind(download: AnimeDownload) {
        this.download = download
        // Update the chapter name, with the size of the downloaded episode next to it.
        val size = downloadedSizeText()
        binding.chapterTitle.text = if (size == null) download.episode.name else "${download.episode.name} · $size"

        // Update the manga title
        binding.mangaFullTitle.text = download.anime.title

        // Update the progress bar and the number of downloaded pages
        val video = download.video
        if (video == null) {
            binding.downloadProgress.progress = 0
            binding.downloadProgress.max = 1
        } else {
            binding.downloadProgress.max = 100
        }
        // Outside the branch: a restored row has no video until it is started, and the state text was
        // emptied with the bar - so after a restart a paused row showed no «Paused», a failed row no
        // «Error» and a row waiting for a slot said nothing at all, until it was started. The text does not
        // depend on the video; notifyProgress leaves the bar indeterminate while progress is 0.
        notifyProgress()
        notifyDownloadedPages()
        // Outside the branch above: a row restored from the store has no video yet, and the button
        // was configured only in the branch that needs one - so after a restart a paused row showed
        // no button on a fresh holder, and a recycled holder kept a stale icon that did nothing.
        updatePauseResumeButton()
    }

    /**
     * Updates the progress bar of the download.
     */
    fun notifyProgress() {
        if (binding.downloadProgress.max == 1) {
            binding.downloadProgress.max = 100
        }
        // A length the server never declared leaves progress at -1, which used to fall into the
        // determinate branch and draw a bar sitting at -1.
        if (download.progress <= 0) {
            binding.downloadProgress.isIndeterminate = true
        } else {
            binding.downloadProgress.isIndeterminate = false
            binding.downloadProgress.setProgressCompat(download.progress, true)
        }
    }

    /**
     * Updates the text field of the number of downloaded pages.
     */
    fun notifyDownloadedPages() {
        binding.downloadProgressText.text = when {
            // An error row with no progress used to say it was downloading.
            download.status == AnimeDownload.State.ERROR ->
                view.context.stringResource(MR.strings.download_notifier_title_error)
            download.status == AnimeDownload.State.PAUSED ->
                view.context.stringResource(AYMR.strings.download_paused)
            // A row waiting for a slot, or held by the charging gate, is not downloading yet: it
            // said «جارٍ التنزيل…» with a spinner while nothing was moving.
            download.status == AnimeDownload.State.QUEUE ->
                view.context.stringResource(AYMR.strings.download_waiting)
            // A finished row says it finished: with progress 0 it fell through to the line below and
            // read «جارٍ التنزيل…» for an episode that was already on the phone.
            download.status == AnimeDownload.State.DOWNLOADED ->
                view.context.stringResource(MR.strings.label_downloaded)
            download.progress <= 0 ->
                view.context.stringResource(MR.strings.update_check_notification_download_in_progress)
            else -> view.context.stringResource(AYMR.strings.episode_download_progress, download.progress)
        }
        binding.downloadStatsText.text = downloadStatsText()
        updatePauseResumeButton()
    }

    /**
     * Points the row's button at what it will do: pause what is moving, start what he paused, try
     * again what failed.
     */
    private fun updatePauseResumeButton() {
        // Pausing is offered for what is queued or transferring, starting again for what he paused,
        // and trying again for what the downloader gave up on: the button says which of the three it
        // will do. An error row used to have no button at all, so a download that failed once could
        // only be retried from its series page.
        val running = download.status == AnimeDownload.State.DOWNLOADING ||
            download.status == AnimeDownload.State.QUEUE
        val paused = download.status == AnimeDownload.State.PAUSED
        val failed = download.status == AnimeDownload.State.ERROR
        binding.pauseResume.visibility = if (running || paused || failed) View.VISIBLE else View.GONE
        if (running) {
            binding.pauseResume.setImageResource(R.drawable.ic_pause_24dp)
            binding.pauseResume.contentDescription = view.context.stringResource(
                AYMR.strings.download_pause,
            )
        } else if (paused) {
            binding.pauseResume.setImageResource(R.drawable.ic_play_arrow_24dp)
            binding.pauseResume.contentDescription = view.context.stringResource(
                AYMR.strings.download_resume,
            )
        } else if (failed) {
            binding.pauseResume.setImageResource(R.drawable.ic_refresh_24dp)
            binding.pauseResume.contentDescription = view.context.stringResource(
                MR.strings.action_retry,
            )
        }
    }

    /**
     * The transfer line under the progress bar: how much has been written of how much, how fast, and
     * how long is left. The same figures the episode list and the notification show.
     */
    private fun downloadStatsText(): String {
        return DownloadStatsFormatter.format(view.context, download.stats).orEmpty()
    }

    /** The size of the downloaded episode on disk, once it has finished. */
    private fun downloadedSizeText(): String? {
        if (download.status != AnimeDownload.State.DOWNLOADED) return null
        // Read once per episode, not on every bind: this ran a directory listing and a sum on the
        // main thread for every finished row, every time the row came back on screen.
        downloadedSizes[download.episode.id]?.let { return it.ifEmpty { null } }
        val dir = downloadProvider.findEpisodeDir(
            download.episode.name,
            download.episode.scanlator,
            download.anime.title,
            download.source,
        ) ?: return null
        // Only the episode itself: the folder also holds the .nomedia, the .quality sidecar and the
        // Arabic subtitle, and adding those up said the episode was bigger than it is.
        val bytes = dir.listFiles()
            ?.filterNot { file ->
                val name = file.name.orEmpty().lowercase()
                name == ".nomedia" ||
                    name == DOWNLOADED_QUALITY_FILE ||
                    name.endsWith(".srt") ||
                    name.endsWith(".ass") ||
                    name.endsWith(".ssa") ||
                    name.endsWith(".vtt")
            }
            ?.sumOf { it.length() }
            ?: 0L
        val text = if (bytes > 0L) Formatter.formatFileSize(view.context, bytes) else ""
        downloadedSizes[download.episode.id] = text
        return text.ifEmpty { null }
    }

    override fun onItemReleased(position: Int) {
        super.onItemReleased(position)
        adapter.downloadItemListener.onItemReleased(position)
        binding.container.isDragged = false
    }

    override fun onActionStateChanged(position: Int, actionState: Int) {
        super.onActionStateChanged(position, actionState)
        if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
            binding.container.isDragged = true
        }
    }

    private fun showPopupMenu(view: View) {
        view.popupMenu(
            menuRes = R.menu.download_single,
            initMenu = {
                findItem(R.id.move_to_top).isVisible = bindingAdapterPosition > 1
                findItem(R.id.move_to_bottom).isVisible =
                    bindingAdapterPosition != adapter.itemCount - 1
            },
            onMenuItemClick = {
                adapter.downloadItemListener.onMenuItemClick(bindingAdapterPosition, this)
            },
        )
    }
}

/**
 * The size each downloaded episode was measured at, by episode id.
 *
 * Shared by every holder, so a row that scrolls off and back is not measured again.
 */
private val downloadedSizes = java.util.concurrent.ConcurrentHashMap<Long, String>()
