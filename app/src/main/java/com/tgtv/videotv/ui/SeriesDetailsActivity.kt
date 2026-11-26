package com.tgtv.videotv.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.tgtv.videotv.R
import com.tgtv.videotv.model.SeriesEntry
import com.tgtv.videotv.model.VideoItem
import com.tgtv.videotv.model.Watchlist
import com.tgtv.videotv.svc.DownloadService
import com.tgtv.videotv.store.VideoLibrary
import com.tgtv.videotv.td.CloudBackup
import com.tgtv.videotv.td.TdLib
import com.tgtv.videotv.td.TmdbClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Serializable

/**
 * One card per series: the library folds every "S..E.." file of the same show
 * into a [SeriesEntry]; this screen shows its seasons as chips and each
 * season's episodes as playable rows. Ported from the mobile app so TV and
 * phone behave the same way.
 */
class SeriesDetailsActivity : AppCompatActivity() {

    private lateinit var series: SeriesEntry
    private val seasonMeta = HashMap<Int, List<TmdbClient.EpisodeMeta>>()
    private var tmdbId = 0
    private var activeSeason = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_series)
        series = SeriesEntry(
            intent.getStringExtra(EXTRA_TITLE).orEmpty(),
            @Suppress("UNCHECKED_CAST")
            (intent.getSerializableExtra(EXTRA_EPISODES) as? ArrayList<VideoItem>) ?: ArrayList(),
        )
        onBackPressedDispatcher.addCallback(this) { finish() }
        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }

        findViewById<TextView>(R.id.txtTitle).text =
            TmdbClient.parseTitle(series.title).ifBlank { series.title }
        findViewById<TextView>(R.id.txtSeriesMeta).text = series.metaLine()
        findViewById<TextView>(R.id.txtSeriesChat).text =
            series.episodes.map { it.chatTitle }.distinct().singleOrNull()?.let { "from $it" } ?: ""

        renderHeart()
        findViewById<View>(R.id.btnList).setOnClickListener { toggleList() }
        renderSeasons()
        renderEpisodes()
        fetchTmdb()
        findViewById<View>(R.id.txtTitle).post { findViewById<View>(R.id.btnBack).requestFocus() }
    }

    // ------------------------------------------------------------ watchlist

    /** The heart covers the whole show: any listed episode marks it selected. */
    private fun toggleList() {
        val anyListed = series.episodes.any { Watchlist.contains(this, it) }
        series.episodes.forEach { Watchlist.setMembership(this, it, !anyListed) }
        MainBrowseFragment.forceRebuild = true
        renderHeart()
        Toast.makeText(
            this,
            if (!anyListed) "Series added to My List" else "Series removed from My List",
            Toast.LENGTH_SHORT,
        ).show()
        CloudBackup.request(this)
    }

    private fun renderHeart() {
        val listed = series.episodes.any { Watchlist.contains(this, it) }
        findViewById<Button>(R.id.btnList).text = if (listed) "★  In My List" else "☆  My List"
        findViewById<Button>(R.id.btnList).setBackgroundResource(
            if (listed) R.drawable.bg_pill_red else R.drawable.bg_pill_dark,
        )
    }

    // ------------------------------------------------------------ seasons

    /** Season chips; the highest season opens first, like the phone app. */
    private fun renderSeasons() {
        if (activeSeason < 0) activeSeason = series.seasons.lastOrNull() ?: -1
        val lay = findViewById<LinearLayout>(R.id.laySeasons)
        lay.removeAllViews()
        for (season in series.seasons) {
            val chip = Button(this).apply {
                text = "Season $season"
                textSize = 15f
                isAllCaps = false
                minWidth = 0
                minimumHeight = 0
                setBackgroundResource(
                    if (season == activeSeason) R.drawable.bg_pill_red else R.drawable.bg_pill_dark,
                )
                setTextColor(0xFFFFFFFF.toInt())
                setPadding(dp(20), dp(10), dp(20), dp(10))
                setOnClickListener {
                    if (season != activeSeason) {
                        activeSeason = season
                        renderSeasons()
                        renderEpisodes()
                    }
                }
            }
            val p = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(12) }
            lay.addView(chip, p)
        }
        // Always show the chip: even a single-season show must display its
        // season number, not just a "1 season" count in the metadata line.
        findViewById<HorizontalScrollView>(R.id.seasonScroll).visibility =
            if (series.seasons.isNotEmpty()) View.VISIBLE else View.GONE
    }

    /** Episode rows for the active season, with TMDB names when available. */
    private fun renderEpisodes() {
        if (activeSeason < 0) return
        val lay = findViewById<LinearLayout>(R.id.layEpisodes)
        lay.removeAllViews()
        val metas = seasonMeta[activeSeason]
        for (v in series.episodes) {
            val coords = TmdbClient.parseEpisodeInfo(v.fileName) ?: continue
            if (coords.season != activeSeason) continue
            lay.addView(
                episodeRow(v, metas?.firstOrNull { it.episode == coords.episode }),
            )
        }
        findViewById<View>(R.id.txtTitle).post { lay.getChildAt(0)?.requestFocus() }
    }

    private fun episodeRow(v: VideoItem, meta: TmdbClient.EpisodeMeta?): View {
        val row = layoutInflater.inflate(R.layout.item_episode_row, null, false)
        row.tag = v
        val coords = TmdbClient.parseEpisodeInfo(v.fileName)
        val badge = coords?.let { "S%02dE%02d".format(it.season, it.episode) } ?: "Episode"
        val fallback = TmdbClient.parseTitle(v.fileName)
            .removePrefix(series.title.trim()).trim(' ', '-', '.', '_', '·')
        row.findViewById<TextView>(R.id.txtEpTitle).text = listOfNotNull(
            badge,
            meta?.name?.takeIf { it.isNotBlank() } ?: fallback.takeIf { it.isNotBlank() },
        ).joinToString("   ·   ")
        row.findViewById<TextView>(R.id.txtEpSub).text = listOfNotNull(
            meta?.overview?.takeIf { it.isNotBlank() },
            meta?.airDate?.takeIf { it.isNotBlank() },
            v.prettySize().takeIf { it.isNotBlank() },
            v.prettyDuration().takeIf { it.isNotBlank() },
        ).joinToString("   ·   ")

        val progress = VideoLibrary.progressOf(this, v.chatId, v.messageId)
        val posMs = progress?.first ?: 0L
        val durMs = progress?.second ?: 0L
        val bar = row.findViewById<ProgressBar>(R.id.epProgress)
        if (posMs > 10_000L && durMs > 0L && posMs < durMs * 97 / 100) {
            bar.progress = ((posMs * 1000L) / durMs).toInt().coerceIn(0, 1000)
            bar.visibility = View.VISIBLE
        } else {
            bar.visibility = View.GONE
        }

        fun play() = startActivity(PlayerActivity.intent(this, v, posMs))
        row.findViewById<View>(R.id.btnEpPlay).setOnClickListener { play() }
        row.setOnClickListener { play() }
        row.setOnLongClickListener {
            DownloadService.start(this, v)
            Toast.makeText(this, "Downloading \"${v.fileName}\"...", Toast.LENGTH_SHORT).show()
            true
        }

        val img = row.findViewById<ImageView>(R.id.imgStill)
        lifecycleScope.launch(Dispatchers.IO) {
            val bmp = meta?.stillPath?.let { path ->
                runCatching {
                    VideoCardPresenter.loadTmdbImage("https://image.tmdb.org/t/p/w300$path")
                }.getOrNull()
            } ?: withTimeoutOrNull(8_000L) {
                VideoCardPresenter.loadThumb(v, 340, 192)
            }
            if (bmp != null) withContext(Dispatchers.Main) {
                if (row.tag == v) img.setImageBitmap(bmp)
            }
        }
        return row
    }

    // ------------------------------------------------------------ TMDB

    private fun fetchTmdb() {
        lifecycleScope.launch(Dispatchers.IO) {
            if (!TmdbClient.enabled(applicationContext)) return@launch
            // Quick path only: no Wikipedia/DuckDuckGo fallback and no full
            // details/cast pass here. Series screens only need id + season data,
            // so the file rows stay usable while this resolves in the background.
            val info = TmdbClient.lookupQuick(
                applicationContext,
                "${series.title}.S01E01.mkv",
                preferTv = true,
            )?.takeIf { it.tmdbId > 0 && it.mediaType != "movie" } ?: return@launch
            tmdbId = info.tmdbId
            // Seasons are independent requests; fetching them together keeps a
            // 3-season show from taking three sequential network round-trips.
            val fetched = coroutineScope {
                series.seasons.map { s ->
                    async(Dispatchers.IO) {
                        s to TmdbClient.seasonDetails(applicationContext, tmdbId, s)
                    }
                }.awaitAll()
            }
            fetched.forEach { (s, metas) ->
                if (!metas.isNullOrEmpty()) seasonMeta[s] = metas
            }
            withContext(Dispatchers.Main) {
                findViewById<TextView>(R.id.txtTitle).text =
                    info.title.takeIf { it.isNotBlank() } ?: series.title
                info.rating?.takeIf { it > 0.0 }?.let {
                    findViewById<TextView>(R.id.txtSeriesRating).text = "★ %.1f".format(it)
                    findViewById<TextView>(R.id.txtSeriesRating).visibility = View.VISIBLE
                }
                if (info.overview.isNotBlank()) {
                    findViewById<TextView>(R.id.txtSeriesOverview).text = info.overview
                    findViewById<TextView>(R.id.txtSeriesOverview).visibility = View.VISIBLE
                }
                renderEpisodes()
            }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_TITLE = "series.title"
        const val EXTRA_EPISODES = "series.episodes"

        fun intent(context: Context, series: SeriesEntry): Intent =
            Intent(context, SeriesDetailsActivity::class.java)
                .putExtra(EXTRA_TITLE, series.title)
                .putExtra(EXTRA_EPISODES, ArrayList<Serializable>(series.episodes))
    }
}
