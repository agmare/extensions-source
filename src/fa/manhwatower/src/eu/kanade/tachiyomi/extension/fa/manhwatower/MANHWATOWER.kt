package eu.kanade.tachiyomi.extension.fa.manhwatower

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.SMangaUpdate
import keiyoushi.utils.asJsoup
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone
import kotlin.time.Duration.Companion.seconds

@Source
class MANHWATOWER(
    override val lang: String,
    override val id: Long,
) : KeiSource() {

    override val name = "Manhwa Tower"
    override val baseUrl = "https://mt98.ir"

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 2, period = 1.seconds) { it.host == "mt98.ir" }

    // search.php answers HTTP 429 with "Retry-After: 900" after a few searches; no request is sent while that lasts
    @Volatile
    private var searchBlockedUntil = 0L

    // Offline index of every title, built from the Latest pages and used while search.php is blocked
    private val indexMutex = Mutex()
    private var index: List<IndexedManga> = emptyList()
    private var indexBuiltAt = 0L

    private suspend fun getIndex(): List<IndexedManga> = indexMutex.withLock {
        if (index.isEmpty() || System.currentTimeMillis() - indexBuiltAt > INDEX_MAX_AGE_MS) {
            val entries = LinkedHashMap<String, IndexedManga>()
            var page = 1
            while (page <= MAX_INDEX_PAGES) {
                val document = client.get("$baseUrl/page/$page", Fetch.DOCUMENT).asJsoup()
                val pageEntries = parseCardEntries(document)
                pageEntries.forEach { entries.putIfAbsent(it.manga.url, it) }
                if (pageEntries.isEmpty() || !hasNextPage(document)) break
                page++
            }
            index = entries.values.toList()
            indexBuiltAt = System.currentTimeMillis()
        }
        index
    }

    // Works like the site's search: Persian or English, any part of the name, every word has to match
    private suspend fun localSearch(query: String, status: String, sort: String, page: Int): MangasPage {
        // Everything comes back at once, so a later page has nothing new
        if (page > 1) return MangasPage(emptyList(), false)

        val tokens = queryTokens(query)
        val statusText = STATUS_TEXTS[status]

        val matches = getIndex().filter { entry ->
            tokens.all { it in entry.searchText } && (statusText == null || entry.status.contains(statusText))
        }

        val sorted = when (sort) {
            "oldest" -> matches.reversed()
            "az" -> matches.sortedBy { it.persianTitle }
            "za" -> matches.sortedByDescending { it.persianTitle }
            "chapters" -> matches.sortedByDescending { it.chapters }
            "chapters_asc" -> matches.sortedBy { it.chapters }
            else -> matches
        }

        return MangasPage(sorted.map { it.manga }, false)
    }

    // --- Shared helpers ---

    // The site shows the English title as an <h3> on cards, but some are written with underscores.
    // When it is missing, the English title is rebuilt from the URL slug.
    private fun titleFromUrl(url: String): String = url.trimEnd('/').substringAfterLast('/').replace('_', ' ').trim()

    private fun parseCardEntries(document: Document): List<IndexedManga> = document.select(".card").mapNotNull { element ->
        val link = element.selectFirst("a[href]")?.attr("href")
            ?: element.parent()?.takeIf { it.tagName() == "a" }?.attr("href")
            ?: return@mapNotNull null

        if (!link.contains("/Manhwa/")) return@mapNotNull null

        val manga = SManga.create().apply {
            setUrlWithoutDomain(link)
            title = element.selectFirst("h3")?.text()
                ?.replace('_', ' ')
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: titleFromUrl(link)
            thumbnail_url = element.selectFirst("img")?.attr("src")
        }
        val persianTitle = element.selectFirst("h2.card-title")?.text().orEmpty()

        IndexedManga(
            manga = manga,
            status = element.selectFirst(".status-badge")?.text().orEmpty(),
            chapters = CHAPTER_REGEX.find(element.text())?.groupValues?.get(1)?.toIntOrNull() ?: 0,
            persianTitle = persianTitle,
            searchText = normalize("${manga.title} $persianTitle ${titleFromUrl(link)}"),
        )
    }.distinctBy { it.manga.url }

    private fun parseMangaCards(document: Document): List<SManga> = parseCardEntries(document).map { it.manga }

    // Home uses "›" in .custom-pagination; genre/search pages use a Bootstrap pager ("بعدی") plus <link rel="next">
    private fun hasNextPage(document: Document): Boolean = document.selectFirst(
        "link[rel=next], .custom-pagination li:not(.disabled) a:contains(›), .pagination li:not(.disabled) a:contains(بعدی)",
    ) != null

    // --- Popular Manga ---
    override suspend fun getPopularManga(page: Int): MangasPage {
        val document = client.get(baseUrl, Fetch.DOCUMENT).asJsoup()

        val mangas = document.select(".swiper-slide:not(.swiper-slide-duplicate) .manhwa-card").mapNotNull { element ->
            val link = element.selectFirst("a")?.attr("href") ?: return@mapNotNull null

            SManga.create().apply {
                setUrlWithoutDomain(link)
                // The slider only shows the Persian title, so the English one comes from the URL
                title = titleFromUrl(link)
                thumbnail_url = element.selectFirst("img")?.attr("src")
            }
        }.distinctBy { it.url }

        return MangasPage(mangas, false)
    }

    // --- Latest Manga ---
    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val document = client.get("$baseUrl/page/$page", Fetch.DOCUMENT).asJsoup()

        return MangasPage(parseMangaCards(document), hasNextPage(document))
    }

    // --- Search Manga (the site's search first, the offline index when the site blocks it) ---
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val cleanQuery = query.trim()

        val genres = filters.filterIsInstance<GenreFilter>().firstOrNull()
            ?.state
            ?.filter { it.state }
            ?.map { it.slug }
            .orEmpty()
        val status = STATUSES[filters.filterIsInstance<StatusFilter>().firstOrNull()?.state ?: 0].second
        val sort = SORTS[filters.filterIsInstance<SortFilter>().firstOrNull()?.state ?: 0].second

        if (genres.isNotEmpty()) {
            // gener.php?slugs=action,fantasy&sort=newest&page=1 (this page only knows three sort values)
            val genreUrl = "$baseUrl/gener.php".toHttpUrl().newBuilder()
                .addQueryParameter("slugs", genres.joinToString(","))
                .addQueryParameter("sort", if (sort in GENRE_PAGE_SORTS) sort else "newest")
                .addQueryParameter("page", page.toString())
                .build()

            val document = client.get(genreUrl, Fetch.DOCUMENT).asJsoup()
            var entries = parseCardEntries(document)

            // The genre page has no text search, so a typed query narrows the page locally
            val tokens = queryTokens(cleanQuery)
            if (tokens.isNotEmpty()) {
                entries = entries.filter { entry -> tokens.all { it in entry.searchText } }
            }

            return MangasPage(entries.map { it.manga }, hasNextPage(document))
        }

        if (System.currentTimeMillis() < searchBlockedUntil) return localSearch(cleanQuery, status, sort, page)

        // search.php?Search=...&status=0&sort=newest&page=1 ("." lists everything, like the site's own menu links)
        val searchUrl = "$baseUrl/search.php".toHttpUrl().newBuilder()
            .addQueryParameter("Search", cleanQuery.ifEmpty { "." })
            .addQueryParameter("status", status)
            .addQueryParameter("sort", sort)
            .addQueryParameter("page", page.toString())
            .build()

        val response = client.get(searchUrl, Fetch.DOCUMENT, ensureSuccess = false)
        if (response.code == 429) {
            val retryAfter = response.header("Retry-After")?.toLongOrNull() ?: 900L
            response.close()
            searchBlockedUntil = System.currentTimeMillis() + retryAfter * 1000
            return localSearch(cleanQuery, status, sort, page)
        }
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            error("mt98.ir answered HTTP $code")
        }

        val document = response.asJsoup()
        return MangasPage(parseMangaCards(document), hasNextPage(document))
    }

    // --- Filters ---
    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("With a genre selected, Status is ignored and only 3 sort options apply"),
        SortFilter(),
        StatusFilter(),
        GenreFilter(GENRES.map { GenreCheckBox(it.first, it.second) }),
    )

    // --- Manga Details & Chapters ---
    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        var updatedManga = manga
        var updatedChapters = chapters

        if (fetchDetails || fetchChapters) {
            val document = client.get(baseUrl + manga.url, Fetch.DOCUMENT).asJsoup()

            if (fetchDetails) {
                updatedManga = SManga.create().apply {
                    url = manga.url
                    // English title sits in the grey <h2> under the Persian <h1>
                    title = document.selectFirst("h2.text-white-50")?.text()
                        ?.replace('_', ' ')
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?: titleFromUrl(manga.url)
                    thumbnail_url = document.selectFirst("img#poster")?.attr("src") ?: manga.thumbnail_url
                    description = document.selectFirst("p.kholase, p.lead")?.text()
                    genre = document.select("span.genre-tag").joinToString { it.text() }

                    val statusText = document.selectFirst("span.badge.px-4.py-3")?.text().orEmpty()
                    status = when {
                        statusText.contains("در حال پخش") -> SManga.ONGOING
                        statusText.contains("پایان") -> SManga.COMPLETED
                        else -> SManga.UNKNOWN
                    }
                }
            }

            if (fetchChapters) {
                val mangaName = manga.url.split("/").last { it.isNotBlank() }

                updatedChapters = document.select(".chapter-item").map { element ->
                    SChapter.create().apply {
                        val link = element.selectFirst("a")
                        name = element.selectFirst("h6")?.text() ?: "Chapter"

                        val href = link?.attr("href") ?: ""
                        val chapNum = href.substringAfter("Chapter=").substringBefore(",")

                        setUrlWithoutDomain("/Manhwa/readerpage.php?manga=$mangaName&chap=$chapNum")
                        date_upload = parseDate(element)
                    }
                }
            }
        }

        return SMangaUpdate(manga = updatedManga, chapters = updatedChapters)
    }

    // --- Dates ---
    // Looks for a date anywhere in the chapter row (Persian or Gregorian digits, Jalali or Gregorian year, or "2 days ago")
    private fun parseDate(element: Element): Long {
        element.selectFirst("time[datetime]")?.attr("datetime")?.let { value ->
            GREGORIAN_DATE_REGEX.find(value)?.let { return gregorian(it) }
        }

        val text = (element.text() + " " + element.select("[title], [data-date], [data-time]").joinToString(" ") { it.attr("title") + " " + it.attr("data-date") + " " + it.attr("data-time") })
            .map { if (it.isDigit()) Character.digit(it, 10).toString() else it.toString() }
            .joinToString("")
            .replace('-', '/')

        JALALI_DATE_REGEX.find(text)?.let { return jalali(it) }
        GREGORIAN_DATE_REGEX.find(text.replace('/', '-'))?.let { return gregorian(it) }
        return relative(text)
    }

    private fun gregorian(match: MatchResult): Long {
        val (year, month, day) = match.destructured
        return GregorianCalendar(TimeZone.getTimeZone("Asia/Tehran")).apply {
            clear()
            set(year.toInt(), month.toInt() - 1, day.toInt(), 12, 0)
        }.timeInMillis
    }

    // Jalali (Persian calendar) to Gregorian
    private fun jalali(match: MatchResult): Long {
        val (year, month, day) = match.destructured
        val jy = year.toInt() + 1595
        val jm = month.toInt()
        var days = -355668 + 365 * jy + jy / 33 * 8 + (jy % 33 + 3) / 4 + day.toInt() +
            if (jm < 7) (jm - 1) * 31 else (jm - 7) * 30 + 186
        var gy = 400 * (days / 146097)
        days %= 146097
        if (days > 36524) {
            days--
            gy += 100 * (days / 36524)
            days %= 36524
            if (days >= 365) days++
        }
        gy += 4 * (days / 1461)
        days %= 1461
        if (days > 365) {
            gy += (days - 1) / 365
            days = (days - 1) % 365
        }
        return GregorianCalendar(TimeZone.getTimeZone("Asia/Tehran")).apply {
            clear()
            set(gy, Calendar.JANUARY, days + 1, 12, 0)
        }.timeInMillis
    }

    private fun relative(text: String): Long {
        val amount = Regex("""\d+""").find(text)?.value?.toLongOrNull()
            ?: return if (text.contains("امروز")) System.currentTimeMillis() else 0L
        val unit = when {
            text.contains("ثانیه") -> 1_000L
            text.contains("دقیقه") -> 60_000L
            text.contains("ساعت") -> 3_600_000L
            text.contains("روز") -> 86_400_000L
            text.contains("هفته") -> 604_800_000L
            text.contains("ماه") -> 2_592_000_000L
            text.contains("سال") -> 31_536_000_000L
            else -> return 0L
        }
        return System.currentTimeMillis() - amount * unit
    }

    // --- Page Links (Multi-Server Fallback & Dynamic Generation) ---
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val url = chapter.url

        if (!url.contains("manga=") || !url.contains("chap=")) {
            error("لطفاً یکبار لیست چپترها را به پایین بکشید تا رفرش شود (Please refresh chapters)")
        }

        val mangaName = url.substringAfter("manga=").substringBefore("&")
        val chapNum = url.substringAfter("chap=")

        val servers = listOf(
            "https://dozigame.ir",
            "https://dozigame.862720.ir.cdn.ir",
            "https://cdn.megaman-server.ir/users/564",
            "https://megamane.533644.ir.cdn.ir/users/564",
        )

        var activeServer = ""
        var qualityPath = ""
        var isServerFound = false

        for (server in servers) {
            val cleanServer = server.trimEnd('/')

            val hdUrl = "$cleanServer//$mangaName/$chapNum/HD/1.webp"
            val hdReq = Request.Builder().head().url(hdUrl).headers(headers).build()

            if (client.newCall(hdReq).await().isSuccessful) {
                activeServer = cleanServer
                qualityPath = "HD/"
                isServerFound = true
                break
            }

            val sdUrl = "$cleanServer//$mangaName/$chapNum/1.webp"
            val sdReq = Request.Builder().head().url(sdUrl).headers(headers).build()

            if (client.newCall(sdReq).await().isSuccessful) {
                activeServer = cleanServer
                qualityPath = ""
                isServerFound = true
                break
            }
        }

        if (!isServerFound) {
            error("هیچ تصویری برای این چپتر در هیچ سروری یافت نشد (Servers are down or chapter is empty).")
        }

        val pages = mutableListOf<Page>()

        coroutineScope {
            var currentPage = 1
            var hitEnd = false

            while (!hitEnd && currentPage <= 200) {
                val batch = (currentPage until currentPage + 10).toList()
                val deferreds = batch.map { p ->
                    async {
                        val imgUrl = "$activeServer//$mangaName/$chapNum/$qualityPath$p.webp"
                        val req = Request.Builder().head().url(imgUrl).headers(headers).build()
                        val isSuccess = client.newCall(req).await().isSuccessful
                        p to (if (isSuccess) imgUrl else null)
                    }
                }

                val results = deferreds.awaitAll().sortedBy { it.first }
                for ((_, imgUrl) in results) {
                    if (imgUrl != null) {
                        pages.add(Page(pages.size, imageUrl = imgUrl))
                    } else {
                        hitEnd = true
                        break
                    }
                }
                currentPage += 10
            }
        }

        return pages
    }

    override fun getImageRequest(page: Page): Request = GET(page.imageUrl!!, headers)
}

private class GenreCheckBox(name: String, val slug: String) : Filter.CheckBox(name)

private class GenreFilter(genres: List<GenreCheckBox>) : Filter.Group<GenreCheckBox>("Genre", genres)

private class StatusFilter : Filter.Select<String>("Status", STATUSES.map { it.first }.toTypedArray())

private class SortFilter : Filter.Select<String>("Sort by", SORTS.map { it.first }.toTypedArray())

// Label to the value of the `status` parameter on search.php
private val STATUSES = listOf(
    "All" to "0",
    "Ongoing" to "1",
    "Completed" to "2",
    "Season finished" to "5",
    "Paused (English team)" to "3",
    "Paused (Persian team)" to "4",
)

// Label to the value of the `sort` parameter on search.php
private val SORTS = listOf(
    "Latest update" to "newest",
    "Oldest update" to "oldest",
    "Title A-Z (Persian)" to "az",
    "Title Z-A (Persian)" to "za",
    "Most chapters" to "chapters",
    "Fewest chapters" to "chapters_asc",
)

// gener.php only offers these sort values
private val GENRE_PAGE_SORTS = setOf("newest", "az", "chapters")

// Genre name to the slug used by the site's gener.php page
private val GENRES = listOf(
    "Action" to "action",
    "Adventure" to "adventure",
    "Anti-Hero" to "anti-hero",
    "Apocalyptic" to "apocalyptic",
    "Artificial Intelligence" to "artificial-intelligence",
    "Comedy" to "comedy",
    "Crime" to "crime",
    "Drama" to "drama",
    "Dungeon" to "dungeon",
    "Fantasy" to "fantasy",
    "Game" to "game",
    "Historical" to "historical",
    "Horror" to "horror",
    "Isekai" to "isekai",
    "Mafia" to "mafia",
    "Magic" to "magic",
    "Maid" to "maid",
    "Martial Arts" to "martial-arts",
    "Medical" to "medical",
    "Modern" to "modern",
    "Mystery" to "mystery",
    "Police" to "police",
    "Reincarnation" to "reincarnation",
    "Revenge" to "revenge",
    "Romance" to "romance",
    "School" to "school",
    "Slice of Life" to "slice-of-life",
    "Special Powers" to "special-powers",
    "Sports" to "sports",
    "Super Power" to "super-power",
    "Superhero" to "superhero",
    "System" to "system",
    "Vampire" to "vampire",
    "Virtual Reality" to "virtual-reality",
    "War" to "war",
    "Zombie" to "zombie",
)

private class IndexedManga(
    val manga: SManga,
    val status: String,
    val chapters: Int,
    val persianTitle: String,
    val searchText: String,
)

private const val INDEX_MAX_AGE_MS = 30 * 60 * 1000L
private const val MAX_INDEX_PAGES = 200

private val JALALI_DATE_REGEX = Regex("""(1[34]\d{2})/(\d{1,2})/(\d{1,2})""")
private val GREGORIAN_DATE_REGEX = Regex("""(20\d{2})-(\d{1,2})-(\d{1,2})""")
private val CHAPTER_REGEX = Regex("""آخرین قسمت منتشر شده:\s*(\d+)""")
private val NON_WORD_REGEX = Regex("""[^\p{L}\p{N}\s]""")
private val SPACES_REGEX = Regex("""\s+""")

// What the status badge says on a card, by the value the site's status filter uses
private val STATUS_TEXTS = mapOf(
    "1" to "در حال پخش",
    "2" to "پایان یافته",
    "5" to "پایان فصل",
    "3" to "توقف تیم انگلیسی",
    "4" to "توقف تیم فارسی",
)

private fun queryTokens(query: String): List<String> = normalize(query).split(' ').filter { it.isNotEmpty() }

// Makes Persian and Arabic spellings equal, so "آ" matches "ا", "ي" matches "ی" and so on
private fun normalize(text: String): String {
    val folded = buildString {
        for (char in text.lowercase()) {
            when (char) {
                // half-space, tatweel and short vowel marks are dropped
                '\u200C', '\u0640', in '\u064B'..'\u065F', '\u0670' -> Unit

                // alef with madda, hamza or wasla: آ أ إ ٱ -> ا
                '\u0622', '\u0623', '\u0625', '\u0671' -> append('\u0627')

                // ؤ -> و
                '\u0624' -> append('\u0648')

                // ئ ى ي -> ی
                '\u0626', '\u0649', '\u064A' -> append('\u06CC')

                // ة ۀ ھ -> ه
                '\u0629', '\u06C0', '\u06BE' -> append('\u0647')

                // ك -> ک
                '\u0643' -> append('\u06A9')

                // Persian and Arabic digits -> 0-9
                in '\u06F0'..'\u06F9' -> append('0' + (char - '\u06F0'))
                in '\u0660'..'\u0669' -> append('0' + (char - '\u0660'))

                else -> append(char)
            }
        }
    }

    return folded.replace(NON_WORD_REGEX, " ").replace(SPACES_REGEX, " ").trim()
}
