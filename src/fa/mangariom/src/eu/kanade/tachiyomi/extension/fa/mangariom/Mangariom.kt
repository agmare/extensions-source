package eu.kanade.tachiyomi.extension.fa.mangariom

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.ConfigurableSource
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
import keiyoushi.utils.getPreferencesLazy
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
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone
import kotlin.time.Duration.Companion.seconds

@Source
class Mangariom(
    override val lang: String,
    override val id: Long,
) : KeiSource(),
    ConfigurableSource {

    override val name = "Mangariom"
    override val baseUrl = "https://mangariom.top"

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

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
    // The site's advanced search form, which takes text, genres, status and sort together
    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = "$baseUrl/".toHttpUrl().newBuilder()
            .addQueryParameter("s", query.trim())
            .addQueryParameter("post_type", "wp-manga")

        filters.forEach { filter ->
            when (filter) {
                is SortFilter -> url.addQueryParameter("m_orderby", SORTS[filter.state].second)
                is GenreModeFilter -> if (filter.state == 1) url.addQueryParameter("op", "1")
                is StatusFilter -> filter.state.filter { it.state }.forEach { url.addQueryParameter("status[]", it.value) }
                is GenreFilter -> filter.state.filter { it.state }.forEach { url.addQueryParameter("genre[]", genreSlug(it.name)) }
                else -> {}
            }
        }
        if (page > 1) url.addQueryParameter("paged", page.toString())

        val document = client.get(url.build(), Fetch.DOCUMENT).asJsoup()
        return MangasPage(parseMangaCards(document), hasNextPage(document))
    }

    // The site's genre values are the genre names as slugs
    private fun genreSlug(name: String): String = name.lowercase()
        .replace("\u200c", "")
        .replace('–', '-')
        .replace(' ', '-')

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        SortFilter(),
        StatusFilter(STATUSES.map { StatusCheckBox(it.first, it.second) }),
        GenreModeFilter(),
        GenreFilter(GENRES.map { GenreCheckBox(it) }),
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

        val updatedChapters = if (fetchChapters) loadChapters(document, manga, chapters) else chapters
        var updatedManga = manga

        if (fetchDetails) {
            updatedManga = parseDetails(document, manga)
            val locked = updatedChapters.count { it.name.startsWith(LOCK) }
            val total = parseTotalChapters(document)
            val notes = listOfNotNull(
                if (total != null && updatedChapters.size < total) "⚠ Loaded ${updatedChapters.size} of $total chapters" else null,
                if (locked > 0) "$LOCK Locked chapters: $locked" else null,
            )
            if (notes.isNotEmpty()) {
                updatedManga.description = notes.joinToString("\n") + "\n\n" + updatedManga.description.orEmpty()
            }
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
    private suspend fun loadChapters(document: Document, manga: SManga, known: List<SChapter>): List<SChapter> {
        val mangaUrl = (baseUrl + manga.url).trimEnd('/') + "/"
        val slug = manga.url.trimEnd('/').substringAfterLast('/')
        val mangaId = document.selectFirst("input#comment_post_ID")?.attr("value")?.takeIf { it.isNotBlank() }
            ?: POST_ID_REGEX.find(document.body().className())?.groupValues?.get(1)

        if (mangaId != null) {
            // The series page states how many chapters exist, which tells whether the list is complete
            val total = parseTotalChapters(document)
            val knownUrls = known.map { it.url }.toSet()
            val tryIncremental = knownUrls.isNotEmpty() && !preferences.getBoolean(PREF_FULL_REFRESH, false)

            var chapters = fetchChapterPages(mangaId, mangaUrl, slug, if (tryIncremental) knownUrls else emptySet())
            if (tryIncremental) {
                known.forEach { chapters.putIfAbsent(it.url, it) }
                // Fewer chapters than the site says: the quick refresh missed some, so load everything
                if (total != null && chapters.size < total) {
                    chapters = fetchChapterPages(mangaId, mangaUrl, slug, emptySet())
                }
            }

            if (chapters.isNotEmpty()) {
                val paid = chapters.values.firstOrNull { it.name.startsWith(LOCK) }
                if (paid != null && isPremium(paid)) {
                    chapters.values.forEach { it.name = it.name.removePrefix("$LOCK ") }
                }
                return chapters.values.sortedByDescending { it.chapter_number }
            }
        }

        // Last resort: chapter links that are already inside the page
        val inPage = parseChapters(document, slug)
        if (inPage.isNotEmpty()) return inPage

        error("Could not load the chapter list from mangariom.top")
    }

    // Pages are newest first. With knownUrls, stops at the first page the app already has completely.
    private suspend fun fetchChapterPages(mangaId: String, mangaUrl: String, slug: String, knownUrls: Set<String>): LinkedHashMap<String, SChapter> {
        val chapters = LinkedHashMap<String, SChapter>()
        var totalPages: Int? = null
        var chapPage = 0

        while (chapPage <= (totalPages ?: MAX_CHAPTER_PAGES)) {
            val body = FormBody.Builder()
                .add("action", "get_chapter")
                .add("manga_id", mangaId)
                .add("chap_page", chapPage.toString())
                .add("chap_order", "desc")
                .build()
            val request = ajaxRequest("$baseUrl/wp-admin/admin-ajax.php", mangaUrl, body)
            val text = client.newCall(request).await().use { it.body.string() }
            val result = toDocument(text)

            val pageChapters = parseChapters(result, slug)
            if (knownUrls.isNotEmpty() && pageChapters.isNotEmpty() && pageChapters.all { it.url in knownUrls }) break

            val added = pageChapters.count { chapters.putIfAbsent(it.url, it) == null }
            if (totalPages == null) {
                totalPages = result.selectFirst(".goto-page-input")?.attr("data-total")?.toIntOrNull()
            }
            // Without a page count, stop at the first page that brings nothing new
            if (totalPages == null && chapPage > 0 && added == 0) break
            chapPage++
        }
        return chapters
    }

    // "تعداد قسمت‌های قرار گرفته : 75" on the series page
    private fun parseTotalChapters(document: Document): Int? = document.selectFirst(".chapter-listing-info-action-total-name")?.text()
        ?.map { if (it.isDigit()) Character.digit(it, 10).toString() else it.toString() }
        ?.joinToString("")
        ?.let { TOTAL_REGEX.findAll(it).lastOrNull()?.value?.toIntOrNull() }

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
        val lockedSlugs = mutableSetOf<String>()
        val dates = mutableMapOf<String, Long>()
        // The whole list is locked for visitors who are not allowed to read
        val allLocked = document.selectFirst(".mrl-chapter-access-wrap.mrl-is-locked") != null

        for (link in document.select("a[href]")) {
            val path = link.attr("href").substringBefore('?').substringBefore('#')
            val chapterSlug = pattern.find(path)?.groupValues?.get(1) ?: continue
            if (!CHAPTER_SLUG_REGEX.matches(chapterSlug)) continue

            val row = link.parents().firstOrNull { it.hasClass("wp-manga-chapter") }
            if (allLocked || row?.let(::isPaidRow) == true) lockedSlugs += chapterSlug
            row?.selectFirst(".chapter-release-date")?.let { dates[chapterSlug] = parseDate(it.text()) }

            val text = link.text().trim()
            if (labels[chapterSlug].isNullOrEmpty()) labels[chapterSlug] = text
        }

        return labels.map { (chapterSlug, label) ->
            val number = chapterSlug.replace('-', '.')
            SChapter.create().apply {
                setUrlWithoutDomain("/all-books/$slug/$chapterSlug/")
                val title = CHAPTER_NAME_REGEX.find(label)?.let { "Chapter ${it.groupValues[1]}" }
                    ?: label.ifEmpty { "Chapter $number" }
                name = if (chapterSlug in lockedSlugs) "$LOCK $title" else title
                chapter_number = number.toFloatOrNull() ?: -1f
                date_upload = dates[chapterSlug] ?: 0L
            }
        }.sortedByDescending { it.chapter_number }
    }

    // Free chapters carry a "free" badge, every other one needs a premium account
    private fun isPaidRow(row: Element): Boolean = row.selectFirst(".wp-manga-chapter-div-paid-status.free") == null

    // The reader page marks premium accounts on its server menu
    private suspend fun isPremium(chapter: SChapter): Boolean = client.get(baseUrl + chapter.url, Fetch.DOCUMENT).asJsoup()
        .selectFirst("#madara-cdn-dropdown[data-is-vip=1]") != null

    // The site shows Jalali (Persian calendar) dates such as 1404/12/04
    private fun parseDate(text: String): Long {
        val latin = text.map { if (it.isDigit()) Character.digit(it, 10).toString() else it.toString() }.joinToString("")
        val match = DATE_REGEX.find(latin) ?: return parseRelativeDate(latin)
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

        // The calendar rolls the day of the year over into the right month
        return GregorianCalendar(TimeZone.getTimeZone("Asia/Tehran")).apply {
            clear()
            set(gy, Calendar.JANUARY, days + 1, 12, 0)
        }.timeInMillis
    }

    // New chapters can show "2 days ago" in Persian instead of a date
    private fun parseRelativeDate(text: String): Long {
        val amount = NUMBER_REGEX.find(text)?.value?.toLongOrNull() ?: return 0L
        val unit = when {
            text.contains("ثانیه") -> 1_000L
            text.contains("دقیقه") -> 60_000L
            text.contains("ساعت") -> 3_600_000L
            text.contains("روز") -> 86_400_000L
            text.contains("هفته") -> 604_800_000L
            else -> return 0L
        }
        return System.currentTimeMillis() - amount * unit
    }

    // --- Pages ---
    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val cdn = preferences.getString(PREF_SERVER, DEFAULT_SERVER) ?: DEFAULT_SERVER
        val url = (baseUrl + chapter.url).toHttpUrl().newBuilder()
            .apply { if (cdn != "default") addQueryParameter("cdn", cdn) }
            .build()
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()

        // The site swaps the image host in the browser, so do the same. Servers your account can't use are skipped.
        val server = document.selectFirst(".madara-cdn-option[data-value=$cdn]:not([data-locked=1])")
        val oldHost = server?.attr("data-replace-part").orEmpty().trimEnd('/')
        val newHost = server?.attr("data-cdn-url").orEmpty().trimEnd('/')

        val images = document.select(".reading-content img").mapNotNull { image ->
            listOf("data-tsrc", "data-src", "data-lazy-src", "src")
                .map { image.attr(it).trim() }
                .firstOrNull { it.startsWith("http") }
                ?.let { if (oldHost.isNotEmpty() && newHost.isNotEmpty()) it.replace(oldHost, newHost) else it }
        }

        if (images.isEmpty()) {
            error("No images found. Log in on mangariom.top first: open this source in WebView, sign in at /login-or-register/, then try again.")
        }

        return images.mapIndexed { index, imageUrl -> Page(index, imageUrl = imageUrl) }
    }

    // --- Settings ---
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_SERVER
            title = "Image server"
            entries = SERVERS.map { it.first }.toTypedArray()
            entryValues = SERVERS.map { it.second }.toTypedArray()
            setDefaultValue(DEFAULT_SERVER)
            summary = "%s"
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_FULL_REFRESH
            title = "Always load the full chapter list"
            summary = "Off: only new chapters are downloaded on refresh (much less data). Turn on to refresh locks and dates of old chapters."
            setDefaultValue(false)
        }.also(screen::addPreference)
    }
}

private class GenreCheckBox(name: String) : Filter.CheckBox(name)

private class GenreFilter(genres: List<GenreCheckBox>) : Filter.Group<GenreCheckBox>("Genre", genres)

private class GenreModeFilter : Filter.Select<String>("Genre match", arrayOf("Any selected", "All selected"))

private class StatusCheckBox(name: String, val value: String) : Filter.CheckBox(name)

private class StatusFilter(statuses: List<StatusCheckBox>) : Filter.Group<StatusCheckBox>("Status", statuses)

private class SortFilter : Filter.Select<String>("Sort by", SORTS.map { it.first }.toTypedArray())

private const val MAX_CHAPTER_PAGES = 200
private const val LOCK = "🔒"
private const val PREF_SERVER = "image_server"
private const val PREF_FULL_REFRESH = "full_chapter_refresh"
private const val DEFAULT_SERVER = "cdn_3"

// Label to the value of `cdn`
private val SERVERS = listOf(
    "VIP half-price (نیم‌بها)" to "cdn_3",
    "Site default" to "default",
    "Alternative" to "cdn_5",
    "Outside Iran" to "cdn_2",
)

private const val CARD_SELECTOR = ".custom2-post-holder-item, .c-tabs-item__content"

private val THUMB_SIZE_REGEX = Regex("""-\d+x\d+(\.[A-Za-z0-9]+)$""")
private val DATE_REGEX = Regex("""(1[34]\d{2})/(\d{1,2})/(\d{1,2})""")
private val NUMBER_REGEX = Regex("""\d+""")
private val TOTAL_REGEX = Regex("""\d+""")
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
)

// Label to the value of `status[]`
private val STATUSES = listOf(
    "Ongoing (در حال انتشار)" to "on-going",
    "Ended (پایان یافته)" to "end",
    "Canceled (لغو شده)" to "canceled",
    "On hold (توقف موقت)" to "on-hold",
    "Upcoming (به زودی)" to "upcoming",
)

// Genre names as the site lists them
private val GENRES = listOf(
    "Eligible Titles for You Should Read This",
    "Otaku Culture",
    "Zombie",
    "آرامش بخش",
    "اسطوره‌ای",
    "اکشن",
    "انتقامی",
    "انگست",
    "بازی",
    "برشی از زندگی",
    "برنده جایزه",
    "بقا",
    "پادآرمان‌شهری",
    "پزشکی",
    "پسا–آخرالزمانی",
    "تاریخی",
    "تراژدی",
    "ترسناک",
    "تقلید",
    "تناسخ",
    "جادو",
    "جنایی",
    "جنگی",
    "جوسی",
    "حارم",
    "خلافکار",
    "خون آشام",
    "خون‌آشامی",
    "درام",
    "دلهره‌آور",
    "رازآلود",
    "روان‌شناختی",
    "زن شرور",
    "زندگی روزمره",
    "سامورایی",
    "سایبرپانک",
    "سفر در زمان",
    "سوپر قهرمان",
    "سیستمی",
    "سینن",
    "شخصیت بالغ",
    "شوجو",
    "شوونن",
    "شیاطین",
    "شیطان",
    "عاشقانه",
    "علمی تخیلی",
    "فانتزی",
    "فراطبیعی",
    "فضا",
    "فلسفی",
    "قدرت‌های فوق‌العاده",
    "کارآگاهی",
    "کاراگاهی",
    "کمدی",
    "گور",
    "ماجراجویی",
    "مافیا",
    "ماورا طبیعی",
    "ماورایی",
    "محیط کار",
    "مدرسه‌ای",
    "مدرن",
    "موریم",
    "موسیقی",
    "نظامی",
    "هنرهای تجسمی",
    "هنرهای رزمی",
    "هیجان‌انگیز",
    "ورزشی",
    "ویدیو گیم",
)
