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
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import kotlin.time.Duration.Companion.seconds

@Source
class MANHWATOWER(
    override val lang: String,
    override val id: Long,
) : KeiSource() {

    override val name = "Manhwa Tower"
    override val baseUrl = "https://mt98.ir"

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder {
        rateLimit(permits = 2, period = 1.seconds) { it.host == "mt98.ir" }
        // search.php answers HTTP 429 after a few quick searches, so it gets its own slow pace
        rateLimit(permits = 1, period = 15.seconds) { it.host == "mt98.ir" && it.encodedPath == "/search.php" }
        return this
    }

    // --- Shared helpers ---

    // The site shows the English title as an <h3> on cards, but some are written with underscores.
    // When it is missing, the English title is rebuilt from the URL slug.
    private fun titleFromUrl(url: String): String = url.trimEnd('/').substringAfterLast('/').replace('_', ' ').trim()

    private fun parseMangaCards(document: Document): List<SManga> = document.select(".card").mapNotNull { element ->
        val link = element.selectFirst("a[href]")?.attr("href")
            ?: element.parent()?.takeIf { it.tagName() == "a" }?.attr("href")
            ?: return@mapNotNull null

        if (!link.contains("/Manhwa/")) return@mapNotNull null

        SManga.create().apply {
            setUrlWithoutDomain(link)
            title = element.selectFirst("h3")?.text()
                ?.replace('_', ' ')
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: titleFromUrl(link)
            thumbnail_url = element.selectFirst("img")?.attr("src")
        }
    }.distinctBy { it.url }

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

    // --- Search Manga (uses the site's own search and genre pages) ---
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val cleanQuery = query.trim()

        val genres = filters.filterIsInstance<GenreFilter>().firstOrNull()
            ?.state
            ?.filter { it.state }
            ?.map { it.slug }
            .orEmpty()
        val status = STATUSES[filters.filterIsInstance<StatusFilter>().firstOrNull()?.state ?: 0].second
        val sort = SORTS[filters.filterIsInstance<SortFilter>().firstOrNull()?.state ?: 0].second

        val url = if (genres.isNotEmpty()) {
            // gener.php?slugs=action,fantasy&sort=newest&page=1 (this page only knows three sort values)
            "$baseUrl/gener.php".toHttpUrl().newBuilder()
                .addQueryParameter("slugs", genres.joinToString(","))
                .addQueryParameter("sort", if (sort in GENRE_PAGE_SORTS) sort else "newest")
                .addQueryParameter("page", page.toString())
                .build()
        } else {
            // search.php?Search=...&status=0&sort=newest&page=1 ("." lists everything, like the site's own menu links)
            "$baseUrl/search.php".toHttpUrl().newBuilder()
                .addQueryParameter("Search", cleanQuery.ifEmpty { "." })
                .addQueryParameter("status", status)
                .addQueryParameter("sort", sort)
                .addQueryParameter("page", page.toString())
                .build()
        }

        val response = client.get(url, Fetch.DOCUMENT, ensureSuccess = false)
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            if (code == 429) error("mt98.ir is limiting searches (HTTP 429). Wait a few minutes, then search again.")
            error("mt98.ir answered HTTP $code")
        }
        val document = response.asJsoup()
        var mangas = parseMangaCards(document)

        // The genre page has no text search, so a typed query narrows the page locally
        if (genres.isNotEmpty() && cleanQuery.isNotEmpty()) {
            mangas = mangas.filter { it.title.contains(cleanQuery, ignoreCase = true) }
        }

        return MangasPage(mangas, hasNextPage(document))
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
                    }
                }
            }
        }

        return SMangaUpdate(manga = updatedManga, chapters = updatedChapters)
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
