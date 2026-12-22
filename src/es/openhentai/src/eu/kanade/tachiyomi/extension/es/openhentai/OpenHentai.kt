package eu.kanade.tachiyomi.extension.es.openhentai

import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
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
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.tryParseDate
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import java.io.IOException
import java.time.format.DateTimeFormatter
import java.util.Locale

@Source
abstract class OpenHentai :
    KeiSource(),
    ConfigurableSource {

    private val preferences by getPreferencesLazy()
    private val dateFormat = DateTimeFormatter.ofPattern("d 'de' MMMM 'de' uuuu", Locale.forLanguageTag("es"))

    override suspend fun getPopularManga(page: Int): MangasPage = fetchCatalogue(catalogueUrl("trending", page))

    override suspend fun getLatestUpdates(page: Int): MangasPage = fetchCatalogue(catalogueUrl("", page))

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isBlank()) return getLatestUpdates(page)
        val url = catalogueUrl("search", page).newBuilder()
            .addQueryParameter("q", query.trim())
            .build()
        return fetchCatalogue(url)
    }

    private fun catalogueUrl(section: String, page: Int): HttpUrl = baseUrl.toHttpUrl().newBuilder().apply {
        addPathSegment("es")
        if (section.isNotEmpty()) addPathSegment(section)
        if (page > 1) {
            addPathSegment("page")
            addPathSegment(page.toString())
        } else if (section.isEmpty()) {
            addPathSegment("")
        }
    }.build()

    private suspend fun fetchCatalogue(url: HttpUrl): MangasPage {
        val document = fetchDocument(url.toString())
        val mangas = document.select("article.om-card").mapNotNull { card ->
            val link = card.selectFirst("a.om-card-link[href]") ?: return@mapNotNull null
            SManga.create().apply {
                setUrlWithoutDomain(link.absUrl("href"))
                title = card.selectFirst(".om-card-title")?.text() ?: link.attr("aria-label")
                thumbnail_url = card.selectFirst("img.om-cover[src]")?.absUrl("src")
            }
        }
        val hasNextPage = document.selectFirst("link[rel=next], .pagination li:last-child:not(.disabled) a[href]:not([href='#'])") != null
        return MangasPage(mangas, hasNextPage)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments.dropLastWhile(String::isEmpty)
        if (segments.size !in 2..3 || segments[segments.lastIndex - 1] != "mangas") return null
        val id = segments.last().toLongOrNull() ?: return null
        val path = "/es/mangas/$id"
        return mangaDetails(fetchDocument(baseUrl + path), path)
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = fetchDocument(getMangaUrl(manga))
        val details = if (fetchDetails) mangaDetails(document, manga.url) else manga
        val updatedChapters = if (fetchChapters) {
            listOf(
                SChapter.create().apply {
                    url = manga.url
                    name = "Capítulo único"
                    chapter_number = 1f
                    date_upload = dateFormat.tryParseDate(
                        document.selectFirst(".om-show-meta > span:has(.fa-calendar-alt)")?.text(),
                    )
                },
            )
        } else {
            chapters
        }
        return SMangaUpdate(details, updatedChapters)
    }

    private fun mangaDetails(document: Document, path: String): SManga = SManga.create().apply {
        url = path
        title = document.selectFirst(".om-show-title")?.text() ?: throw IOException("No se encontró el título en OpenHentai.")
        thumbnail_url = document.selectFirst(".om-show-cover img[src]")?.absUrl("src")
        author = document.select(".om-show-author-link").joinToString { it.ownText() }.ifEmpty { null }
        genre = document.select(".om-show-info .om-chips .om-chip").joinToString { it.ownText() }.ifEmpty { null }
        val languages = document.select(".om-show-row .om-chip[href*='t=language']")
        if (languages.isNotEmpty()) description = languages.joinToString(prefix = "Idioma: ") { it.ownText() }
        status = SManga.COMPLETED
        update_strategy = UpdateStrategy.ONLY_FETCH_ONCE
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = fetchDocument(getChapterUrl(chapter))
        val images = document.select("#lightgallery a.om-show-page[data-src]").eachAttr("abs:data-src")
        if (images.isEmpty()) throw IOException("No se encontraron páginas para leer en OpenHentai.")
        return images.mapIndexed { index, imageUrl -> Page(index, imageUrl = imageUrl) }
    }

    private suspend fun fetchDocument(url: String): Document {
        if (!preferences.getBoolean(PREF_ADULT_CONFIRMED, false)) {
            throw IOException("Confirma que tienes 18 años o más en los ajustes de OpenHentai.")
        }
        val document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val gate = document.selectFirst("a[data-gate-enter][href]") ?: return document
        val accepted = client.get(gate.absUrl("href"), Fetch.DOCUMENT.from(document.location())).asJsoup()
        if (accepted.location() == url) return accepted
        return client.get(url, Fetch.DOCUMENT).asJsoup().also {
            if (it.selectFirst("a[data-gate-enter]") != null) throw IOException("OpenHentai no conservó la confirmación de edad.")
        }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_ADULT_CONFIRMED
                title = "Confirmo que tengo 18 años o más"
                summary = "Al activar esta opción, aceptas el aviso y las condiciones de uso de OpenHentai."
                setDefaultValue(false)
            },
        )
    }

    companion object {
        private const val PREF_ADULT_CONFIRMED = "adult_confirmed"
    }
}
