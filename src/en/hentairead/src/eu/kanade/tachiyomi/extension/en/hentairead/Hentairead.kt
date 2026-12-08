package eu.kanade.tachiyomi.extension.en.hentairead

import android.util.Base64
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.SMangaUpdate
import keiyoushi.utils.asJsoup
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParseDateTime
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException
import java.time.format.DateTimeFormatterBuilder
import java.util.Locale

@Source
abstract class Hentairead : KeiSource() {

    override suspend fun getPopularManga(page: Int): MangasPage = mangasPage("$baseUrl/hentai/${searchPage(page)}?sortby=views")

    override suspend fun getLatestUpdates(page: Int): MangasPage = mangasPage("$baseUrl/hentai/${searchPage(page)}?sortby=new")

    private fun searchPage(page: Int): String = if (page == 1) "" else "page/$page/"

    private suspend fun mangasPage(url: String): MangasPage {
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val mangas = document.select(".manga-item").map(::mangaFromElement)
        return MangasPage(mangas, document.selectFirst("a[rel=next]") != null)
    }

    private fun mangaFromElement(element: Element) = SManga.create().apply {
        element.selectFirst("a.manga-item__link")!!.let {
            setUrlWithoutDomain(it.absUrl("href"))
            title = it.ownText()
        }
        thumbnail_url = element.selectFirst("img")?.let(::imageFromElement)
    }

    private fun imageFromElement(element: Element): String = when {
        element.hasAttr("data-src") -> element.absUrl("data-src")
        element.hasAttr("data-lazy-src") -> element.absUrl("data-lazy-src")
        element.hasAttr("srcset") -> element.absUrl("srcset").substringBefore(" ").removeSuffix(",")
        element.hasAttr("data-cfsrc") -> element.absUrl("data-cfsrc")
        else -> element.absUrl("src")
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            addPathSegments("page/$page")
            addQueryParameter("s", query)
            addQueryParameter("title-type", "contains")

            filters.firstInstanceOrNull<TypeFilter>()?.state?.filter { it.state }?.forEach {
                addQueryParameter("categories[]", it.value)
            }

            filters.firstInstanceOrNull<PageFilter>()?.state?.takeIf(String::isNotBlank)?.let {
                val (min, max) = parsePageRange(it)
                addQueryParameter("pages", "$min-$max")
            }

            filters.firstInstanceOrNull<UploadedFilter>()?.state?.takeIf(String::isNotBlank)?.let {
                val type = when (it.firstOrNull()) {
                    '>' -> "after"
                    '<' -> "before"
                    else -> "in"
                }
                addQueryParameter("release-type", type)
                addQueryParameter("release", it.filter(Char::isDigit))
            }

            filters.filterIsInstance<TextFilter>().filter { it.state.isNotEmpty() }.forEach { filter ->
                filter.state.split(",").filter(String::isNotBlank).forEach { tag ->
                    val trimmed = tag.trim()
                    val name = trimmed.removePrefix("-")
                    val id = getTagId(name, filter.type)?.toString()
                        ?: throw Exception("${filter.type.lowercase().replaceFirstChar(Char::uppercase)} not found: $name")
                    if (filter.type == "manga_tag") {
                        addQueryParameter(if (trimmed.startsWith('-')) "excluding[]" else "including[]", id)
                    } else {
                        addQueryParameter("${filter.type}s[]", id)
                    }
                }
            }

            filters.firstInstanceOrNull<SortFilter>()?.let {
                addQueryParameter("sortby", it.getValue())
                addQueryParameter("order", if (it.state!!.ascending) "asc" else "desc")
            }
        }.build()

        val results = mangasPage(url.toString())
        if (filters.firstInstanceOrNull<IncludeCollectionsFilter>()?.state != true) return results

        val titles = results.mangas.distinctBy { it.url }
        val collectionUrls = titles.chunked(COLLECTION_LOOKUP_BATCH_SIZE).flatMap { batch ->
            coroutineScope {
                batch.map { manga ->
                    async { searchDocument(getMangaUrl(manga))?.let(::collectionLinks).orEmpty() }
                }.awaitAll().flatten()
            }
        }.distinct()
        val collections = collectionUrls.chunked(COLLECTION_LOOKUP_BATCH_SIZE).flatMap { batch ->
            coroutineScope {
                batch.map { collectionUrl ->
                    async { searchDocument(collectionUrl)?.let { collectionDetails(it, collectionUrl) } }
                }.awaitAll().filterNotNull()
            }
        }
        return MangasPage(collections + results.mangas, results.hasNextPage)
    }

    private suspend fun searchDocument(url: String): Document? = try {
        client.get(url, Fetch.DOCUMENT, ensureSuccess = false).use { response ->
            if (response.isSuccessful) response.asJsoup() else null
        }
    } catch (_: IOException) {
        null
    }

    private suspend fun getTagId(tag: String, type: String): Int? {
        val url = "$baseUrl/wp-admin/admin-ajax.php?action=search_manga_terms&search=$tag&taxonomy=$type".replace("artist", "manga_artist")
        return client.get(url, Fetch.XHR).parseAs<Results>().results
            .firstOrNull { it.text.lowercase() == tag.lowercase() }
            ?.id
    }

    private fun parsePageRange(query: String, minPages: Int = 1, maxPages: Int = 9999): Pair<Int, Int> {
        val num = query.filter(Char::isDigit).toIntOrNull() ?: -1
        fun limitedNum(number: Int = num): Int = number.coerceIn(minPages, maxPages)

        if (num < 0) return minPages to maxPages
        return when (query.firstOrNull()) {
            '<' -> 1 to if (query[1] == '=') limitedNum() else limitedNum(num + 1)

            '>' -> limitedNum(if (query[1] == '=') num else num + 1) to maxPages

            '=' -> when (query[1]) {
                '>' -> limitedNum() to maxPages
                '<' -> 1 to limitedNum(maxPages)
                else -> limitedNum() to limitedNum()
            }

            else -> limitedNum() to limitedNum()
        }
    }

    override fun getFilterList(data: JsonElement?): FilterList = getFilters()

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val slug = url.encodedPathSegments.getOrNull(1)?.takeIf(String::isNotEmpty) ?: return null
        val type = url.pathSegments.first()
        if (type != "hentai" && type != "collection") return null
        val mangaUrl = "$baseUrl/$type/$slug/"
        val document = client.get(mangaUrl, Fetch.DOCUMENT).asJsoup()
        if (type == "collection") return collectionDetails(document, mangaUrl)
        if (url.fragment == "mangaCollection") {
            val collectionUrl = collectionLinks(document).firstOrNull() ?: return null
            return collectionDetails(client.get(collectionUrl, Fetch.DOCUMENT).asJsoup(), collectionUrl)
        }
        return mangaDetailsParse(document).apply {
            setUrlWithoutDomain(mangaUrl)
        }
    }

    private fun collectionLinks(document: Document): List<String> {
        val links = document.select("#mangaCollection a[href*=/collection/], .collection-listing a[href*=/collection/]")
            .ifEmpty { document.select("a[href*=/collection/]") }
        val host = baseUrl.toHttpUrl().host
        return links.mapNotNull { link ->
            val url = link.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
            val slug = url.encodedPathSegments.getOrNull(1)?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            if (url.host != host || url.pathSegments.first() != "collection") return@mapNotNull null
            "$baseUrl/collection/$slug/"
        }.distinct()
    }

    private fun collectionDetails(document: Document, collectionUrl: String): SManga? {
        val collectionTitle = document.selectFirst("h1")?.text()?.takeIf(String::isNotBlank)
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.takeIf(String::isNotBlank)
            ?: return null
        return SManga.create().apply {
            setUrlWithoutDomain(collectionUrl)
            title = collectionTitle
            thumbnail_url = document.selectFirst("meta[property=og:image]")?.absUrl("content")?.takeIf(String::isNotEmpty)
                ?: document.selectFirst(".manga-item img")?.let(::imageFromElement)
            description = document.selectFirst("meta[name=description]")?.attr("content")
        }
    }

    private suspend fun collectionChapters(collectionUrl: String, firstPage: Document): List<SChapter> {
        val entries = linkedMapOf<String, Element>()
        val visited = mutableSetOf(collectionUrl)
        val collection = collectionUrl.toHttpUrl()
        var document = firstPage
        while (true) {
            document.select(".manga-item a.manga-item__link[href*=/hentai/]").forEach { link ->
                entries.putIfAbsent(link.absUrl("href"), link)
            }
            val next = document.selectFirst("a[rel=next]")?.absUrl("href")?.toHttpUrlOrNull() ?: break
            if (next.host != collection.host || !next.encodedPath.startsWith(collection.encodedPath) || !visited.add(next.toString())) break
            document = client.get(next, Fetch.DOCUMENT).asJsoup()
        }
        if (entries.isEmpty()) throw IOException("No chapters found in this collection.")

        return entries.entries.mapIndexed { index, (chapterUrl, link) ->
            val badge = link.closest(".manga-item")?.selectFirst(".collection-badge")?.text()
            val number = badge?.toFloatOrNull() ?: (index + 1).toFloat()
            val numberLabel = if (number % 1f == 0f) number.toInt().toString() else number.toString()
            SChapter.create().apply {
                url = chapterUrl
                name = "$numberLabel - ${link.text()}"
                chapter_number = number
            }
        }.sortedByDescending { it.chapter_number }
    }

    private val dateFormat = DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .appendPattern("MMMM d, yyyy h:mm a")
        .toFormatter(Locale.ENGLISH)

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val mangaUrl = getMangaUrl(manga)
        val document = client.get(mangaUrl, Fetch.DOCUMENT).asJsoup()
        if (manga.url.startsWith("/collection/")) {
            val details = if (fetchDetails) collectionDetails(document, mangaUrl) ?: throw IOException("Collection title not found.") else manga
            return SMangaUpdate(details, if (fetchChapters) collectionChapters(mangaUrl, document) else chapters)
        }
        val details = mangaDetailsParse(document).apply { url = manga.url }
        if (!fetchChapters) return SMangaUpdate(details, chapters)

        val chapter = SChapter.create().apply {
            name = "Chapter"
            chapter_number = 1f
            url = chapters.firstOrNull { getChapterUrl(it) == mangaUrl }?.url ?: manga.url
            if (details.description?.contains("Scanlators") == true) {
                scanlator = details.description?.substringAfter("Scanlators: ")?.substringBefore("\n")
            }
            if (details.description?.contains("Uploaded") == true) {
                date_upload = dateFormat.tryParseDateTime(details.description?.substringAfter("Uploaded: ")?.substringBefore("\n"))
            }
        }

        return SMangaUpdate(details, listOf(chapter))
    }

    private fun mangaDetailsParse(document: Document): SManga {
        fun String.capitalizeEach() = this.split(" ").joinToString(" ") { s ->
            s.replaceFirstChar { sr ->
                if (sr.isLowerCase()) sr.titlecase(Locale.getDefault()) else sr.toString()
            }
        }
        return SManga.create().apply {
            title = document.selectFirst("h1")!!.ownText()
            thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")
            val authors = document.select("a[href*=/circle/] span:first-of-type").eachText().joinToString()
            val artists = document.select("a[href*=/artist/] span:first-of-type").eachText().joinToString()
            initialized = true
            author = authors.ifEmpty { artists }
            artist = artists.ifEmpty { authors }
            genre = document.select("a[href*=/tag/] span:first-of-type").eachText().joinToString()

            description = buildString {
                document.select("a[href*=/characters/] span:first-of-type").eachText().joinToString().ifEmpty { null }?.let {
                    append("Characters: ", it.capitalizeEach(), "\n\n")
                }
                document.select("a[href*=/parody/] span:first-of-type").eachText().joinToString().ifEmpty { null }?.let {
                    append("Parodies: ", it.capitalizeEach(), "\n\n")
                }
                document.select("a[href*=/circle/] span:first-of-type").eachText().joinToString().ifEmpty { null }?.let {
                    append("Circles: ", it.capitalizeEach(), "\n\n")
                }
                document.select("a[href*=/convention/] span:first-of-type").eachText().joinToString().ifEmpty { null }?.let {
                    append("Convention: ", it.capitalizeEach(), "\n\n")
                }
                document.select("a[href*=/scanlator/] span:first-of-type").eachText().joinToString().ifEmpty { null }?.let {
                    append("Scanlators: ", it.capitalizeEach(), "\n\n")
                }
                document.selectFirst(".manga-titles h2")?.text()?.ifEmpty { null }?.let {
                    val titles = it.split("|").joinToString("\n") { "- ${it.trim()}" }
                    append("Alternative Titles: ", "\n", titles, "\n\n")
                }
                document.selectFirst(".text-primary:contains(uploaded:) + div")?.text()?.ifEmpty { null }?.let {
                    append("Uploaded: ", it, "\n\n")
                }
                append(document.select(".items-center:contains(pages:)").text(), "\n")
            }
            status = SManga.COMPLETED
            update_strategy = UpdateStrategy.ONLY_FETCH_ONCE
        }
    }

    // chapterExtraData = ({...});
    private val chapterExtraDataRegex = Regex("""= (\{[^;]+)""")

    // window.mMjM5MjM2 = '(eyJkYX...);
    private val pagesDataRegex = Regex(""".(ey\S+).\s""")

    override fun getChapterUrl(chapter: SChapter): String = if (chapter.url.startsWith("http")) chapter.url else super.getChapterUrl(chapter)

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        // There's like 2 non-English entries where this breaks
        val url = "${getChapterUrl(chapter)}english/p/1/"
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()

        val pageBaseUrl = document.selectFirst("[id=single-chapter-js-extra]")?.data()
            ?.let { chapterExtraDataRegex.find(it)?.groups }?.get(1)?.value
            ?.parseAs<ImageBaseUrlDto>()?.baseUrl

        val pages = document.selectFirst("[id=single-chapter-js-before]")?.data()
            ?.let { pagesDataRegex.find(it)?.groups }?.get(1)?.value
            ?.let { String(Base64.decode(it, Base64.DEFAULT)).parseAs<PagesDto>() }
            ?: throw Exception("Failed to find page list. Non-English entries are not supported.")

        return pages.data.chapter.images.mapIndexed { idx, page ->
            Page(idx, imageUrl = "$pageBaseUrl/${page.src}")
        }
    }

    companion object {
        private const val COLLECTION_LOOKUP_BATCH_SIZE = 4
    }
}
