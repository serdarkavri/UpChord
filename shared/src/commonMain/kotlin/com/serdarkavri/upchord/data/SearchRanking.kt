package com.serdarkavri.upchord.data

import com.serdarkavri.upchord.data.model.SearchResult
import com.serdarkavri.upchord.data.model.Song

/**
 * Multi-signal relevance ranker for both the YouTube Video search engine and
 * the general YouTube Music search engine.
 *
 * Normalizes Turkish and common Latin diacritics (`İ/I/ı -> i`, `ş -> s`,
 * `ğ -> g`, `ü -> u`, `ö -> o`, `ç -> c`, etc.) so queries typed with or
 * without accents match channel names, artist names, and titles reliably,
 * while preserving YouTube's own popularity ordering as a tiebreaker.
 */
object SearchRanking {

    /**
     * Re-ranks a page of YouTube video search results against [query].
     */
    fun rankVideos(query: String, videos: List<Song>): List<Song> {
        val normQuery = normalize(query)
        if (normQuery.isBlank() || videos.size <= 1) return videos
        val tokens = tokenize(normQuery)
        if (tokens.isEmpty()) return videos

        return videos
            .mapIndexed { index, song ->
                val score = scoreEntry(
                    normQuery = normQuery,
                    queryTokens = tokens,
                    title = song.title,
                    subtitle = song.artist,
                    originalIndex = index,
                )
                IndexedScore(song, score, index)
            }
            .sortedWith(compareByDescending<IndexedScore<Song>> { it.score }.thenBy { it.originalIndex })
            .map { it.item }
    }

    /**
     * Re-ranks a page of general YouTube Music search results against [query].
     *
     * Keeps any promoted [SearchResult.TopTrack] anchored at the top when it
     * already leads the page, and ranks the remaining rows by query relevance.
     */
    fun rankSearchResults(query: String, rows: List<SearchResult>): List<SearchResult> {
        val normQuery = normalize(query)
        if (normQuery.isBlank() || rows.size <= 1) return rows
        val tokens = tokenize(normQuery)
        if (tokens.isEmpty()) return rows

        val head = if (rows.first() is SearchResult.TopTrack) rows.first() else null
        val body = if (head != null) rows.drop(1) else rows
        if (body.size <= 1) return rows

        val rankedBody = body
            .mapIndexed { index, row ->
                val (title, subtitle) = when (row) {
                    is SearchResult.TopTrack -> row.song.title to row.song.artist
                    is SearchResult.Track -> row.song.title to row.song.artist
                    is SearchResult.Browse -> row.item.title to row.item.subtitle
                }
                val score = scoreEntry(
                    normQuery = normQuery,
                    queryTokens = tokens,
                    title = title,
                    subtitle = subtitle,
                    originalIndex = index,
                )
                IndexedScore(row, score, index)
            }
            .sortedWith(compareByDescending<IndexedScore<SearchResult>> { it.score }.thenBy { it.originalIndex })
            .map { it.item }

        return if (head != null) listOf(head) + rankedBody else rankedBody
    }

    private data class IndexedScore<T>(
        val item: T,
        val score: Int,
        val originalIndex: Int,
    )

    private fun scoreEntry(
        normQuery: String,
        queryTokens: List<String>,
        title: String,
        subtitle: String,
        originalIndex: Int,
    ): Int {
        val normTitle = normalize(title)
        val normSub = normalize(subtitle)
        val combined = "$normTitle $normSub"

        var score = (30 - originalIndex * 2).coerceAtLeast(0)

        // Exact matches
        if (normTitle == normQuery) score += 160
        if (normSub == normQuery) score += 150

        // Phrase containment & prefix
        if (normTitle.startsWith(normQuery)) {
            score += 95
        } else if (normTitle.contains(normQuery)) {
            score += 75
        }
        if (normSub.startsWith(normQuery)) {
            score += 90
        } else if (normSub.contains(normQuery)) {
            score += 70
        }

        // Token-level coverage
        val titleTokens = tokenize(normTitle).toSet()
        val subTokens = tokenize(normSub).toSet()
        var matchedInTitle = 0
        var matchedInSub = 0
        var matchedAny = 0

        for (token in queryTokens) {
            val inTitle = token in titleTokens || normTitle.contains(token)
            val inSub = token in subTokens || normSub.contains(token)
            if (inTitle) matchedInTitle++
            if (inSub) matchedInSub++
            if (inTitle || inSub) matchedAny++
        }

        val total = queryTokens.size
        if (matchedAny == total) {
            score += 60
        } else if (matchedAny > 0) {
            score += (matchedAny * 40) / total
        } else if (!combined.contains(normQuery)) {
            score -= 15
        }

        score += (matchedInTitle * 24) / total
        score += (matchedInSub * 22) / total

        return score
    }

    internal fun normalize(input: String): String {
        if (input.isBlank()) return ""
        val sb = StringBuilder(input.length)
        var prevSpace = true
        for (raw in input) {
            val mapped = when (raw) {
                'İ', 'I', 'ı', 'i', 'í', 'ì', 'î', 'ï', 'Í', 'Ì', 'Î', 'Ï' -> 'i'
                'ş', 'Ş' -> 's'
                'ğ', 'Ğ' -> 'g'
                'ü', 'Ü', 'ú', 'ù', 'û', 'Ú', 'Ù', 'Û' -> 'u'
                'ö', 'Ö', 'ó', 'ò', 'ô', 'õ', 'Ó', 'Ò', 'Ô', 'Õ' -> 'o'
                'ç', 'Ç' -> 'c'
                'á', 'à', 'â', 'ä', 'ã', 'Á', 'À', 'Â', 'Ä', 'Ã' -> 'a'
                'é', 'è', 'ê', 'ë', 'É', 'È', 'Ê', 'Ë' -> 'e'
                'ñ', 'Ñ' -> 'n'
                else -> raw.lowercaseChar()
            }
            if (mapped.isLetterOrDigit()) {
                sb.append(mapped)
                prevSpace = false
            } else if (!prevSpace) {
                sb.append(' ')
                prevSpace = true
            }
        }
        return sb.toString().trim()
    }

    private fun tokenize(normalized: String): List<String> =
        normalized.split(' ').filter { it.isNotEmpty() }
}
