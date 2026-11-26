package com.tgtv.videotv.model

import com.tgtv.videotv.td.TmdbClient

/**
 * A TV series detected inside the library: two or more files whose names carry
 * season/episode coordinates and resolve to the same normalized series title
 * become one card instead of a pile of loose "S01E01..." files.
 *
 * Ported from the mobile app so both TVs and phones show one show card with
 * its episode list inside.
 */
data class SeriesEntry(
    /** Cleaned series name (episode markers + release junk already stripped). */
    val title: String,
    /** Member files, season/episode ascending. */
    val episodes: List<VideoItem>,
) {
    /** Distinct seasons present, ascending. */
    val seasons: List<Int> =
        episodes.map { TmdbClient.parseEpisodeInfo(it.fileName)?.season ?: 1 }.distinct().sorted()

    /**
     * Season numbers, not a count: "Season 2 · 12 episodes" or
     * "Seasons 1–3 · 30 episodes". Files without an explicit season land in
     * season 1, so the badge still shows a real number instead of "1 season".
     */
    fun metaLine(): String {
        val sTxt = when {
            seasons.isEmpty() -> "Episodes"
            seasons.size == 1 -> "Season ${seasons.first()}"
            seasons.last() - seasons.first() == seasons.size - 1 ->
                "Seasons ${seasons.first()}–${seasons.last()}"
            else -> "Seasons " + seasons.joinToString(", ")
        }
        val e = episodes.size
        val eTxt = if (e == 1) "1 episode" else "$e episodes"
        return "$sTxt · $eTxt"
    }

    companion object {

        /** Stable per-file identity (a forwarded copy lives in its own chat). */
        private fun sig(v: VideoItem) = "${v.chatId}:${v.messageId}:${v.fileId}"

        /**
         * Folds a flat library into a mixed display list of [VideoItem]s and
         * [SeriesEntry]s. Any title that appears with episode markers in two
         * or more files is grouped; lone episodes and plain movies stay
         * standalone. Series sort A->Z and lead the row, like mobile.
         */
        fun group(items: List<VideoItem>): List<Any> {
            val buckets = LinkedHashMap<String, MutableList<VideoItem>>()
            for (v in items) {
                if (TmdbClient.parseEpisodeInfo(v.fileName) == null) continue
                val key = TmdbClient.parseTitle(v.fileName).trim().lowercase()
                    .ifBlank { null } ?: continue
                buckets.getOrPut(key) { mutableListOf() }.add(v)
            }
            val seriesKeys = buckets.filterValues { it.size >= 2 }.keys
            val seriesCards = mutableListOf<SeriesEntry>()
            val singles = mutableListOf<VideoItem>()
            val done = HashSet<String>()
            for (v in items) {
                if (sig(v) in done) continue
                val ep = TmdbClient.parseEpisodeInfo(v.fileName)
                val key = ep?.let { TmdbClient.parseTitle(v.fileName).trim().lowercase() }
                if (key != null && key in seriesKeys) {
                    val eps = buckets.getValue(key).distinctBy { it.fileId }.sortedWith(
                        compareBy(
                            { TmdbClient.parseEpisodeInfo(it.fileName)?.season ?: 0 },
                            { TmdbClient.parseEpisodeInfo(it.fileName)?.episode ?: 0 },
                        ),
                    )
                    eps.forEach { done.add(sig(it)) }
                    seriesCards.add(SeriesEntry(TmdbClient.parseTitle(v.fileName).trim(), eps))
                } else {
                    done.add(sig(v))
                    singles.add(v)
                }
            }
            seriesCards.sortBy { it.title.lowercase() }
            return seriesCards + singles
        }
    }
}
