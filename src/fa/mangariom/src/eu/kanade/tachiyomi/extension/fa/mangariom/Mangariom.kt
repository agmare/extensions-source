package eu.kanade.tachiyomi.extension.fa.mangariom

import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.jsonInstance
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.time.Duration.Companion.seconds

@Source
class Mangariom(
    override val lang: String,
    override val id: Long,
) : KeiSource() {

    override val name = "Mangariom"
    override val baseUrl = "https://mangariom.top"

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 2, period = 1.seconds) { it.host == "mangariom.top" }

    // --- Lists ---
    override suspend fun getPopularManga(page: Int): MangasPage = fetchArchive(page, listOf("m_orderby" to "views"))

    override suspend fun getLatestUpdates(page: Int): MangasPage = fetchArchive(page, listOf("m_orderby" to "latest"))

    private suspend fun fetchArchive(page: Int, params: List<Pair<String, String>>): MangasPage {
        val url = "$baseUrl/all-books/".toHttpUrl().newBuilder()
            .apply {
                if (page > 1) addPathSegments("page/$page/")
                params.forEach { (key, value) -> addQueryParameter(key, value) }
            }
            .build()

        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        return MangasPage(parseMangaCards(document), hasNextPage(document))
    }

    // --- Search and filters ---
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val cleanQuery = query.trim()

        // The site's own text search (WordPress search, manga only). It has no filters.
        if (cleanQuery.isNotEmpty()) {
            val url = "$baseUrl/".toHttpUrl().newBuilder()
                .addQueryParameter("s", cleanQuery)
                .addQueryParameter("post_type", "wp-manga")
                .apply {
                    if (page > 1) addQueryParameter("paged", page.toString())
                }
                .build()

            val document = client.get(url, Fetch.DOCUMENT).asJsoup()
            return MangasPage(parseMangaCards(document), hasNextPage(document))
        }

        val sort = SORTS[filters.filterIsInstance<SortFilter>().firstOrNull()?.state ?: 0].second
        val status = TRANSLATE_STATUSES[filters.filterIsInstance<StatusFilter>().firstOrNull()?.state ?: 0].second
        val type = MANGA_TYPES[filters.filterIsInstance<TypeFilter>().firstOrNull()?.state ?: 0].second
        val genres = filters.filterIsInstance<GenreFilter>().firstOrNull()
            ?.state
            ?.filter { it.state }
            ?.map { it.id }
            .orEmpty()

        val params = mutableListOf("m_orderby" to sort)
        if (sort == "trending") params += "tg" to "year"
        if (status.isNotEmpty()) params += "ts[]" to status
        if (type.isNotEmpty()) params += "manga_type[]" to type
        genres.forEach { params += "genre[]" to it }

        return fetchArchive(page, params)
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Filters are ignored when searching by text"),
        SortFilter(),
        StatusFilter(),
        TypeFilter(),
        GenreFilter(GENRES.map { GenreCheckBox(it.first, it.second) }),
    )

    // --- Cards ---
    private fun parseMangaCards(document: Document): List<SManga> = document.select(CARD_SELECTOR).mapNotNull { element ->
        val link = element.selectFirst("a[href*=/all-books/]")?.attr("href") ?: return@mapNotNull null

        SManga.create().apply {
            setUrlWithoutDomain(link)
            title = element.selectFirst(".widget-title a, .post-title a, h3 a, h4 a")?.text()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: link.trimEnd('/').substringAfterLast('/').replace('-', ' ')
            thumbnail_url = coverUrl(element.selectFirst("img"))
        }
    }.distinctBy { it.url }

    // Turns ".../cover-175x238.webp" into ".../cover.webp" (the full size file)
    private fun coverUrl(image: Element?): String? {
        val raw = image?.attr("src")?.takeIf { it.isNotBlank() } ?: return null
        return raw.replace(THUMB_SIZE_REGEX, "$1")
    }

    private fun hasNextPage(document: Document): Boolean = document.selectFirst("link[rel=next], a.next-page:not([style*=none])") != null

    // --- Details and chapters ---
    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(baseUrl + manga.url, Fetch.DOCUMENT).asJsoup()

        var updatedManga = manga
        var updatedChapters = chapters

        if (fetchDetails) {
            updatedManga = parseDetails(document, manga)
        }
        if (fetchChapters) {
            updatedChapters = loadChapters(document, manga)
        }

        return SMangaUpdate(manga = updatedManga, chapters = updatedChapters)
    }

    private fun parseDetails(document: Document, manga: SManga): SManga = SManga.create().apply {
        url = manga.url

        // English title is the second span of the <h1>, the Persian name is listed under "other names"
        title = document.selectFirst("h1 .h1-book-title")?.text()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: manga.title
        thumbnail_url = document.selectFirst(".book-image img")?.attr("src")?.takeIf { it.isNotBlank() }
            ?: manga.thumbnail_url

        val summary = document.select(".book-excerpt-text-content p").joinToString("\n\n") { it.text() }
        val otherNames = document.select(".book-another-name-inner p").joinToString("\n") { it.text() }
        description = listOf(
            summary,
            if (otherNames.isNotBlank()) "Other names:\n$otherNames" else "",
        ).filter { it.isNotBlank() }.joinToString("\n\n")

        val type = document.selectFirst(".summary-book-type")?.text()?.trim()
        val tags = document.select(".genres-content a").map { it.text().trim() }
        genre = (listOfNotNull(type) + tags).filter { it.isNotEmpty() }.joinToString()

        author = document.select(".author-content a").joinToString { it.text() }.ifBlank { null }
        artist = document.select(".artist-content a").joinToString { it.text() }.ifBlank { null }

        status = parseStatus(document.selectFirst(".post-title-status-tag-inner a")?.text().orEmpty())
    }

    private fun parseStatus(text: String): Int = when {
        text.contains("در حال ترجمه") -> SManga.ONGOING
        text.contains("پایان یافته") -> SManga.COMPLETED
        text.contains("پایان فصل") -> SManga.ON_HIATUS
        text.contains("رها شده") -> SManga.CANCELLED
        else -> SManga.UNKNOWN
    }

    // The chapter list is not in the page. The site loads it with
    // POST /wp-admin/admin-ajax.php (action=get_chapter) one page at a time.
    private suspend fun loadChapters(document: Document, manga: SManga): List<SChapter> {
        val mangaUrl = (baseUrl + manga.url).trimEnd('/') + "/"
        val slug = manga.url.trimEnd('/').substringAfterLast('/')
        val mangaId = document.selectFirst("input#comment_post_ID")?.attr("value")?.takeIf { it.isNotBlank() }
            ?: POST_ID_REGEX.find(document.body().className())?.groupValues?.get(1)

        if (mangaId != null) {
            val chapters = LinkedHashMap<String, SChapter>()

            for (chapPage in 0 until MAX_CHAPTER_PAGES) {
                val body = FormBody.Builder()
                    .add("action", "get_chapter")
                    .add("manga_id", mangaId)
                    .add("chap_page", chapPage.toString())
                    .add("chap_order", "desc")
                    .build()
                val request = ajaxRequest("$baseUrl/wp-admin/admin-ajax.php", mangaUrl, body)
                val text = client.newCall(request).await().use { it.body.string() }

                // Stop at the first page that brings nothing new
                val added = parseChapters(toDocument(text), slug).count { chapters.putIfAbsent(it.url, it) == null }
                if (added == 0) break
            }

            if (chapters.isNotEmpty()) return chapters.values.sortedByDescending { it.chapter_number }
        }

        // Last resort: chapter links that are already inside the page
        val inPage = parseChapters(document, slug)
        if (inPage.isNotEmpty()) return inPage

        error("Could not load the chapter list from mangariom.top")
    }

    private fun ajaxRequest(url: String, referer: String, body: FormBody): Request = Request.Builder()
        .url(url)
        .headers(headers)
        .header("X-Requested-With", "XMLHttpRequest")
        .post(body)
        .fetch(Fetch.XHR.from(referer))
        .build()

    // The answer can be plain HTML or JSON with HTML inside, so both are accepted
    private fun toDocument(body: String): Document {
        val trimmed = body.trim()
        val html = if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            runCatching {
                val strings = mutableListOf<String>()
                collectStrings(jsonInstance.parseToJsonElement(trimmed), strings)
                strings.filter { it.contains('<') }.joinToString("\n")
            }.getOrDefault(trimmed)
        } else {
            trimmed
        }
        return Jsoup.parseBodyFragment(html, baseUrl)
    }

    private fun collectStrings(element: JsonElement, out: MutableList<String>) {
        when (element) {
            is JsonObject -> element.values.forEach { collectStrings(it, out) }
            is JsonArray -> element.forEach { collectStrings(it, out) }
            is JsonPrimitive -> if (element.isString) out += element.content
        }
    }

    // Takes every link shaped like /all-books/<slug>/<number>/ so it works with any list markup
    private fun parseChapters(document: Document, slug: String): List<SChapter> {
        val pattern = Regex("""/all-books/${Regex.escape(slug)}/([^/?#]+)/?$""")
        val labels = LinkedHashMap<String, String>()

        for (link in document.select("a[href]")) {
            val path = link.attr("href").substringBefore('?').substringBefore('#')
            val chapterSlug = pattern.find(path)?.groupValues?.get(1) ?: continue
            if (!CHAPTER_SLUG_REGEX.matches(chapterSlug)) continue

            val text = link.text().trim()
            if (labels[chapterSlug].isNullOrEmpty()) labels[chapterSlug] = text
        }

        return labels.map { (chapterSlug, label) ->
            val number = chapterSlug.replace('-', '.')
            SChapter.create().apply {
                setUrlWithoutDomain("/all-books/$slug/$chapterSlug/")
                name = CHAPTER_NAME_REGEX.find(label)?.let { "Chapter ${it.groupValues[1]}" }
                    ?: label.ifEmpty { "Chapter $number" }
                chapter_number = number.toFloatOrNull() ?: -1f
            }
        }.sortedByDescending { it.chapter_number }
    }

    // --- Pages ---
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(baseUrl + chapter.url, Fetch.DOCUMENT).asJsoup()

        val images = document.select(".reading-content img").mapNotNull { image ->
            listOf("data-tsrc", "data-src", "data-lazy-src", "src")
                .map { image.attr(it).trim() }
                .firstOrNull { it.startsWith("http") }
        }

        if (images.isEmpty()) {
            error("No images found. Log in on mangariom.top first: open this source in WebView, sign in at /login-or-register/, then try again.")
        }

        return images.mapIndexed { index, imageUrl -> Page(index, imageUrl = imageUrl) }
    }
}

private class GenreCheckBox(name: String, val id: String) : Filter.CheckBox(name)

private class GenreFilter(genres: List<GenreCheckBox>) : Filter.Group<GenreCheckBox>("Genre", genres)

private class SortFilter : Filter.Select<String>("Sort by", SORTS.map { it.first }.toTypedArray())

private class StatusFilter : Filter.Select<String>("Translation status", TRANSLATE_STATUSES.map { it.first }.toTypedArray())

private class TypeFilter : Filter.Select<String>("Type", MANGA_TYPES.map { it.first }.toTypedArray())

private const val MAX_CHAPTER_PAGES = 100

private const val CARD_SELECTOR = ".custom2-post-holder-item, .c-tabs-item__content"

private val THUMB_SIZE_REGEX = Regex("""-\d+x\d+(\.[A-Za-z0-9]+)$""")
private val POST_ID_REGEX = Regex("""postid-(\d+)""")
private val CHAPTER_SLUG_REGEX = Regex("""\d+([-.]\d+)*""")
private val CHAPTER_NAME_REGEX = Regex("""قسمت\s*([\d.]+)""")

// Label to the value of `m_orderby`
private val SORTS = listOf(
    "Latest update" to "latest",
    "Newest" to "new-manga",
    "Top rated" to "upr-rating",
    "Trending" to "trending",
    "Alphabetical" to "alphabet",
    "Most viewed" to "views",
    "Last comment" to "last-comment",
)

// Label to the value of `ts[]`
private val TRANSLATE_STATUSES = listOf(
    "All" to "",
    "Translating (در حال ترجمه)" to "35",
    "Completed (پایان یافته)" to "11",
    "Season finished (پایان فصل)" to "998",
    "Not translated (ترجمه نشده)" to "500",
    "Dropped (رها شده)" to "90",
)

// Label to the value of `manga_type[]`
private val MANGA_TYPES = listOf(
    "All" to "",
    "Manga (مانگا)" to "6",
    "Manhwa (مانهوا)" to "18",
    "Manhua (مانها)" to "41",
    "Comic (کمیک)" to "40",
    "Light novel (لایت ناول)" to "43",
    "Novel (ناول)" to "42",
    "One-shot (وان-شات)" to "44",
)

// Genre name to the value of `genre[]`
private val GENRES = listOf(
    "Eligible Titles for You Should Read This" to "1133",
    "Otaku Culture" to "1130",
    "Zombie" to "905",
    "آرامش بخش" to "88",
    "اسطوره‌ای" to "308",
    "اکشن" to "5",
    "انتقامی" to "936",
    "انگست" to "61",
    "بازی" to "1013",
    "برشی از زندگی" to "86",
    "برنده جایزه" to "7",
    "بقا" to "588",
    "پادآرمان‌شهری" to "1052",
    "پزشکی" to "67",
    "پسا–آخرالزمانی" to "375",
    "تاریخی" to "48",
    "تراژدی" to "69",
    "ترسناک" to "68",
    "تقلید" to "323",
    "تناسخ" to "103",
    "جادو" to "102",
    "جنایی" to "141",
    "جنگی" to "985",
    "جوسی" to "545",
    "حارم" to "977",
    "خلافکار" to "889",
    "خون آشام" to "232",
    "خون‌آشامی" to "1025",
    "درام" to "4",
    "دلهره‌آور" to "612",
    "رازآلود" to "33",
    "روان‌شناختی" to "66",
    "زن شرور" to "801",
    "زندگی روزمره" to "927",
    "سامورایی" to "465",
    "سایبرپانک" to "812",
    "سفر در زمان" to "381",
    "سوپر قهرمان" to "39",
    "سیستمی" to "941",
    "سینن" to "171",
    "شخصیت بالغ" to "963",
    "شوجو" to "185",
    "شوونن" to "8",
    "شیاطین" to "982",
    "شیطان" to "62",
    "عاشقانه" to "98",
    "علمی تخیلی" to "30",
    "فانتزی" to "17",
    "فراطبیعی" to "966",
    "فضا" to "537",
    "فلسفی" to "125",
    "قدرت‌های فوق‌العاده" to "339",
    "کارآگاهی" to "992",
    "کاراگاهی" to "203",
    "کمدی" to "31",
    "گور" to "231",
    "ماجراجویی" to "16",
    "مافیا" to "939",
    "ماورا طبیعی" to "55",
    "ماورایی" to "951",
    "محیط کار" to "668",
    "مدرسه‌ای" to "3",
    "مدرن" to "920",
    "موریم" to "859",
    "موسیقی" to "672",
    "نظامی" to "587",
    "هنرهای تجسمی" to "679",
    "هنرهای رزمی" to "290",
    "هیجان‌انگیز" to "65",
    "ورزشی" to "116",
    "ویدیو گیم" to "856",
)
