package eu.kanade.tachiyomi.extension.es.aedex

import android.util.Base64
import android.util.LruCache
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.multisrc.catharsis.Catharsis
import eu.kanade.tachiyomi.multisrc.catharsis.ChapterDto
import eu.kanade.tachiyomi.multisrc.catharsis.GenreFilter
import eu.kanade.tachiyomi.multisrc.catharsis.LetterFilter
import eu.kanade.tachiyomi.multisrc.catharsis.MangaDto
import eu.kanade.tachiyomi.multisrc.catharsis.ReaderPassDto
import eu.kanade.tachiyomi.multisrc.catharsis.ReaderPassRequest
import eu.kanade.tachiyomi.multisrc.catharsis.ScanFilter
import eu.kanade.tachiyomi.multisrc.catharsis.SortFilter
import eu.kanade.tachiyomi.multisrc.catharsis.StatusFilter
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.lib.webviewpatch.ensureRequestedWithStripped
import keiyoushi.network.Fetch
import keiyoushi.network.fetch
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.SMangaUpdate
import keiyoushi.utils.applicationContext
import keiyoushi.utils.asJsoup
import keiyoushi.utils.attrOrNull
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.getStringOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.tryParse
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import okhttp3.CacheControl
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import java.io.IOException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@Source
abstract class Aedex :
    Catharsis(),
    ConfigurableSource {

    // With the Keiyoushi Runtime, strip `X-Requested-With` process-wide so the site accepts Mihon's own WebView
    // ("Abrir en WebView") for logging in. Without it nothing is needed: only the login depends on it.
    init {
        if (isRuntimeInstalled()) {
            @OptIn(DelicateCoroutinesApi::class)
            GlobalScope.launch { runCatching { ensureRequestedWithStripped(applicationContext) } }
        }
    }

    // The account's token goes only to the site's own host, never to a CDN or any redirect target
    private val bearerInterceptor get() = Interceptor { chain ->
        val request = chain.request()
        val token = storedAccessToken()
        if (token == null || !request.url.isSecureHost(baseUrl.toHttpUrl().host) || request.header("Authorization") != null) {
            chain.proceed(request)
        } else {
            chain.proceed(request.newBuilder().header("Authorization", "Bearer $token").build())
        }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) = setupAccountPreferences(screen)

    public override val apiUrl get() = "$baseUrl/api/backend"

    public override val apiHeaders get() = headersBuilder()
        .set("System", "aedex")
        .set("X-FK-Sistema", "1")
        .build()

    override val mangaPath = "comic"

    override fun mangaKey(manga: MangaDto) = manga.slug

    override fun OkHttpClient.Builder.addReaderInterceptors(): OkHttpClient.Builder = cookieJar(accountCookieJar(network.client.cookieJar))
        .followRedirects(false)
        .addInterceptor(CoverInterceptor { baseUrl.toHttpUrl().host })
        .addInterceptor(bearerInterceptor)
        .addInterceptor(ImageInterceptor(::renewSession))
        .addInterceptor(safeRequests({ baseUrl.toHttpUrl().host }, reader = true))

    private val seriesPreferences by getPreferencesLazy()

    private fun storedSeriesUuid(key: String) = key.takeIf(SERIES_UUID::matches)
        ?: seriesPreferences.getString("$SERIES_UUID_PREFIX$key", null)

    private fun rememberSeriesUuid(key: String, uuid: String) {
        seriesPreferences.edit().putString("$SERIES_UUID_PREFIX$key", uuid).apply()
    }

    private fun storedSeriesKey(uuid: String) = seriesPreferences.all.entries.firstOrNull { (name, value) ->
        name.startsWith(SERIES_UUID_PREFIX) && value == uuid
    }?.key?.removePrefix(SERIES_UUID_PREFIX) ?: uuid

    override suspend fun getPopularManga(page: Int) = publicMangasPage(page, "-n_visitas")

    override suspend fun getLatestUpdates(page: Int) = publicMangasPage(page, "-fecha_ultimo_capitulo")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val result = super.getSearchMangaList(page, query, filters)
        if (result.mangas.singleOrNull()?.url != "merry-christmas") return result
        return publicMangasPage(page, filters.firstInstanceOrNull<SortFilter>()?.value.orEmpty(), query, filters)
    }

    private suspend fun publicMangasPage(page: Int, sort: String, query: String = "", filters: FilterList = FilterList()): MangasPage {
        if (filters.firstInstanceOrNull<ScanFilter>()?.value != null) {
            throw IOException("El catálogo público de Aedex no admite el filtro por grupo.")
        }
        val url = "$baseUrl/comics".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            addQueryParameter(
                "sort",
                when (sort.removePrefix("-")) {
                    "n_visitas" -> "total_views"
                    "date_created" -> "created_at"
                    "nombre" -> "title"
                    else -> "update_chapter"
                },
            )
            if (sort.isNotEmpty() && !sort.startsWith("-")) addQueryParameter("order", "asc")
            if (query.isNotBlank()) addQueryParameter("search", query.trim())
            filters.firstInstanceOrNull<StatusFilter>()?.value?.let { addQueryParameter("status", it) }
            filters.firstInstanceOrNull<LetterFilter>()?.value?.let { addQueryParameter("letter", it) }
            val genres = filters.firstInstanceOrNull<GenreFilter>()?.state.orEmpty().filter { it.state }
            if (genres.isNotEmpty()) addQueryParameter("genre", genres.joinToString("|") { it.id })
        }.build()
        val catalog = catalogDocument(url).publicCatalog() ?: throw IOException("Aedex no devolvió el catálogo público.")
        val mangas = catalog.allComics.mapNotNull { info ->
            val manga = info.parseAs<MangaDto>()
            if (!SERIES_UUID.matches(manga.slug)) return@mapNotNull null
            seriesDetails(info, manga, storedSeriesKey(manga.slug), url)
        }
        return MangasPage(mangas, catalog.initialPagination.page == page && page < catalog.initialPagination.totalPages)
    }

    private suspend fun resolveSeriesUuid(key: String): String {
        storedSeriesUuid(key)?.let { return it }
        val uuid = client.get("$apiUrl/mangas/$key", apiHeaders, Fetch.XHR).parseAs<SeriesIdentityDto>().uuid
        if (uuid == "merry-christmas") {
            throw IOException("La API de Aedex devolvió una obra señuelo. Busca la obra con su enlace actual de Aedex.")
        }
        if (!SERIES_UUID.matches(uuid)) throw IOException("Aedex no devolvió un identificador de obra válido.")
        rememberSeriesUuid(key, uuid)
        return uuid
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (!url.isSecureHost(baseUrl.toHttpUrl().host) || url.pathSegments.firstOrNull() != mangaPath) return null
        val requestedKey = url.pathSegments.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
        val uuid = resolveSeriesUuid(requestedKey)
        val key = if (requestedKey == uuid) {
            storedSeriesKey(uuid)
        } else {
            requestedKey
        }
        val seriesUrl = "$baseUrl/$mangaPath/$uuid".toHttpUrl()
        val series = catalogDocument(seriesUrl).seriesData(uuid) ?: return null
        return seriesDetails(series.info, series.info.parseAs<MangaDto>(), key, seriesUrl).apply { initialized = true }
    }

    override fun getMangaUrl(manga: SManga) = "$baseUrl/$mangaPath/${storedSeriesUuid(manga.url) ?: manga.url}"

    override fun getChapterUrl(chapter: SChapter): String {
        val key = chapter.url.substringBeforeLast('/')
        return "$baseUrl/$mangaPath/${storedSeriesUuid(key) ?: key}/${chapter.url.substringAfterLast('/')}"
    }

    // fecha_publicacion has no offset; the site shows date_created
    override fun chapterDate(chapter: ChapterDto) = Instant.tryParse(chapter.dateCreated)

    // Keep the public catalog request independent of Mihon's user-agent interceptor and WebView session.
    private val catalogClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor(safeRequests({ baseUrl.toHttpUrl().host }))
            .rateLimit(3, 1.seconds)
            .build()
    }

    private val verifiedCatalogClient by lazy {
        catalogClient.newBuilder().cookieJar(object : CookieJar {
            override fun loadForRequest(url: HttpUrl): List<Cookie> {
                if (!url.isSecureHost(baseUrl.toHttpUrl().host)) return emptyList()
                return network.client.cookieJar.loadForRequest(url).filter { it.name == "cf_clearance" }
            }

            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                if (url.isSecureHost(baseUrl.toHttpUrl().host)) {
                    network.client.cookieJar.saveFromResponse(url, cookies.filter { it.name == "cf_clearance" })
                }
            }
        }).build()
    }

    private suspend fun catalogDocument(url: HttpUrl): Document {
        val catalogHeaders = Headers.Builder()
            .set("User-Agent", CATALOG_USER_AGENT)
            .set("Accept", "text/html")
            .build()
        val response = catalogClient.get(url, catalogHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
        if (response.header("cf-mitigated") != "challenge") {
            return response.use {
                if (!it.isSuccessful) throw IOException("HTTP error ${it.code}")
                it.asJsoup()
            }
        }
        response.close()
        if (verifiedCatalogClient.cookieJar.loadForRequest(url).isEmpty()) throw IOException(CLOUDFLARE_MESSAGE)
        val browserHeaders = headers.newBuilder().set("Accept", "text/html").build()
        return verifiedCatalogClient.get(url, browserHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false).use {
            if (it.header("cf-mitigated") == "challenge") throw IOException(CLOUDFLARE_MESSAGE)
            if (!it.isSuccessful) throw IOException("HTTP error ${it.code}")
            it.asJsoup()
        }
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        // The backend and WebView can return decoys even when the desktop series page has the full list.
        val uuid = resolveSeriesUuid(manga.url)
        val url = "$baseUrl/$mangaPath/$uuid".toHttpUrl()
        val document = catalogDocument(url)
        val series = document.seriesData(uuid) ?: throw IOException("Aedex no devolvió los datos de la obra.")
        val dto = series.info.parseAs<MangaDto>()
        val details = seriesDetails(series.info, dto, manga.url, url)
        val published = series.chapters(dto)
            .filter { it.estado == null || it.estado == "publicado" }
            .sortedWith(compareByDescending<ChapterDto> { it.temporada }.thenByDescending { it.numero })
            .map { it.toSChapter(manga.url, dto.scanlator, chapterDate(it)) }
        val valid = published.filterNot(::isDecoyChapter)
        if (published.isNotEmpty() && valid.isEmpty()) throw IOException(DECOY_CHAPTER_MESSAGE)
        return SMangaUpdate(details, valid)
    }

    private fun seriesDetails(info: JsonObject, manga: MangaDto, key: String, url: HttpUrl) = manga.toSManga(key, baseUrl).apply {
        info.getStringOrNull("portada_url")?.takeIf { it.startsWith("/assets/") }?.let {
            thumbnail_url = url.resolve(it)?.toString()
        }
    }

    private fun isDecoyChapter(chapter: SChapter): Boolean {
        val number = chapter.url.substringAfterLast('/').toIntOrNull() ?: return false
        return number in DECOY_CHAPTER_NUMBERS
    }

    // Signs the site's reader calls; its keys come with the chapter page
    @Volatile
    private var signer: ReaderSigner? = null

    // The reader pass is the site's `ax_rp` cookie, bound to the connection's IP
    override fun storedReaderPass(): ReaderPassDto? = client.cookieJar.loadForRequest("$baseUrl/lector/".toHttpUrl())
        .firstOrNull { it.name == PASS_COOKIE }
        ?.let { ReaderPassDto(it.value, it.expiresAt) }

    override suspend fun redeemReaderPass(capToken: String, sitekey: String, fetch: Fetch): ReaderPassDto {
        val signer = signer ?: throw IOException("Reader keys not found")
        val headers = headersBuilder().set(signer.buildName, signer.buildId).build()
        client.post(
            "$baseUrl/lector/pase",
            headers,
            fetch,
            ReaderPassRequest(capToken, sitekey).toJsonRequestBody(),
            ensureSuccess = false,
        ).use { response ->
            if (response.code == 409) throw OutdatedReaderException()
            if (response.code == 401) {
                val code = runCatching { response.apiError()?.code }.getOrNull()
                val detail = code?.takeIf { READER_ERROR_CODE.matches(it) }?.let { " · $it" }.orEmpty()
                val message = if (code == "LOGIN_REQUIRED" || code == "SESSION_EXPIRED") {
                    loginRequiredMessage()
                } else {
                    "Aedex rechazó el pase de lectura (HTTP 401$detail)."
                }
                throw ReaderPassUnauthorizedException(message)
            }
            if (!response.isSuccessful) throw response.siteError(response.apiError()?.code)
        }
        return storedReaderPass() ?: throw IOException("The site didn't hand out a reader pass")
    }

    // 409: the site rotated its reader keys, the chapter page has the new ones
    private class OutdatedReaderException : IOException("The site's reader changed, try again")
    private class ReaderPassUnauthorizedException(message: String) : IOException(message)

    private suspend fun requestFreeReader(chapter: SChapter, fetch: Fetch, freeReader: FreeReader): FreeReaderDto {
        val slug = resolveSeriesUuid(chapter.url.substringBeforeLast('/'))
        // The site sends the number as parseFloat does
        val number = chapter.url.substringAfterLast('/').let { it.toDoubleOrNull()?.toString()?.removeSuffix(".0") ?: it }
        val body = FreeReaderRequest(slug, number, "gratis").toJsonRequestBody()
        var renewPass = false
        var refreshedToken = false
        for (attempt in 1..MAX_ATTEMPTS) {
            val retry = attempt < MAX_ATTEMPTS
            try {
                val readerSigner = signer ?: loadSigner(chapter).also { signer = it }
                readerPass(fetch, renewPass)
                val time = Clock.System.now().toEpochMilliseconds()
                val (proofName, proof) = readerSigner.proof("c", "$slug/$number", time)
                val headers = headersBuilder()
                    .set("X-Catharsis-Ws-Pub", freeReader.publicKey)
                    .set(readerSigner.buildName, readerSigner.buildId)
                    .set(proofName, proof)
                    .build()
                client.post("$baseUrl/lector/capitulo", headers, fetch, body, ensureSuccess = false).use { response ->
                    when {
                        response.isSuccessful -> return response.parseAs<FreeReaderDto>()
                        response.code == 409 && retry -> signer = null
                        else -> {
                            val code = response.apiError()?.code
                            val loginRequired = code == "LOGIN_REQUIRED"
                            when {
                                // The pass is gone, or was given to another IP: solve a new one
                                response.code == 403 && code == "READER_PASS_REQUIRED" && retry -> renewPass = true
                                // The token may have expired: the session cookie can mint a fresh one
                                (loginRequired || response.code == 401) && retry && !refreshedToken && refreshAccountSession(force = true) -> refreshedToken = true
                                loginRequired -> throw IOException(loginRequiredMessage())
                                response.code == 401 -> throw IOException("Aedex rechazó la solicitud del capítulo (HTTP 401).")
                                else -> throw response.siteError(code)
                            }
                        }
                    }
                }
            } catch (error: ReaderPassUnauthorizedException) {
                if (!retry || refreshedToken || !refreshAccountSession(force = true)) throw error
                refreshedToken = true
                renewPass = true
            } catch (_: OutdatedReaderException) {
                if (!retry) throw OutdatedReaderException()
                signer = null
            }
        }
        throw IOException("Couldn't open the reader")
    }

    private suspend fun loadSigner(chapter: SChapter): ReaderSigner {
        val doc = client.get(getChapterUrl(chapter), Fetch.DOCUMENT).asJsoup()
        doc.selectFirst("[data-t][data-s]")?.let { vault ->
            return ReaderSigner("ax", vault.attr("data-t"), vault.attr("data-s"))
        }
        val hexAttrs = doc.select("[hidden]").firstNotNullOfOrNull { el ->
            el.attributes()
                .filter { it.key.startsWith("data-") && HEX_32_REGEX.matches(it.value) }
                .takeIf { it.size == 2 }
        } ?: throw IOException("Reader keys not found")
        return ReaderSigner("ax", hexAttrs[0].value, hexAttrs[1].value)
    }

    private suspend fun openReader(chapter: SChapter): Document {
        resolveSeriesUuid(chapter.url.substringBeforeLast('/'))
        refreshAccountSession()
        val fetch = Fetch.XHR.from("${getChapterUrl(chapter)}?modo=gratis")
        val freeReader = FreeReader()
        val free = requestFreeReader(chapter, fetch, freeReader)
        // WebSockets stay on OkHttp: Cronet can't upgrade a connection
        val wsHeaders = headersBuilder().set("Origin", baseUrl).build()
        val ready = freeReader.countdown(socketClient, wsHeaders, free.wsUrl, free.wsTicket)
        val destination = ready.redirectUrl?.toHttpUrlOrNull()?.takeIf {
            it.isSecureHost(baseUrl.toHttpUrl().host) || it.isSecureHost(READER_FORM_HOST)
        } ?: throw IOException("Aedex devolvió un destino de lectura no permitido.")
        return client.post(
            destination,
            Fetch.DOCUMENT.from(getChapterUrl(chapter)),
            FormBody.Builder().add("data", ready.redirectData!!).build(),
            ensureSuccess = false,
        ).use { response ->
            if (response.code == 401) throw IOException("El servidor rechazó la apertura del lector de Aedex (HTTP 401).")
            if (!response.isSuccessful) throw response.siteError(response.apiError()?.code)
            response.asJsoup()
        }
    }

    private val socketClient by lazy { OkHttpClient.Builder().followRedirects(false).build() }
    internal val accountRefreshLock = Mutex()

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        if (isDecoyChapter(chapter)) throw IOException(DECOY_CHAPTER_MESSAGE)
        val session = readerSession(openReader(chapter))
        sessions.put(chapter.url, session)
        return List(session.pageCount) { index ->
            Page(index, url = session.readerUrl, imageUrl = session.imageUrl(index, chapter.url))
        }
    }

    private fun readerSession(reader: Document): ReaderSession {
        // Same lookups as the site's own reader script
        val seed = reader.selectFirst("meta[name=reader-token]")?.attr("content")
            ?: reader.getElementById("bv-frame")?.attr("data-seed")
            ?: throw IOException("Reader seed not found")
        val lector = reader.select("script").firstNotNullOfOrNull { LECTOR_REGEX.find(it.data())?.groupValues?.get(1) }
            ?.let { Base64.decode(it, Base64.DEFAULT).decodeToString().parseAs<LectorDto>() }
            ?: throw IOException("Reader keys not found")
        val handles = lector.pages.ifEmpty {
            reader.select("canvas.manga-page-canvas").mapNotNull { it.attrOrNull("data-cid") ?: it.attrOrNull("data-h") }
        }.ifEmpty { throw IOException("Reader pages not found") }
        return ReaderSession(
            readerUrl = reader.location(),
            keys = VisitKeys(lector.token, seed, lector.liveKey, lector.now - Clock.System.now().toEpochMilliseconds()),
            handles = handles,
        )
    }

    private val sessions = LruCache<String, ReaderSession>(10)
    private val sessionLock = Mutex()

    // The page list Mihon caches can hold the keys of a visit the site forgot:
    // a new visit replaces it, unless another page request already made one
    private fun renewSession(chapterKey: String, staleSeed: String): ReaderSession? = runBlocking {
        sessionLock.withLock {
            sessions[chapterKey]?.takeIf { it.keys.seed != staleSeed }
                ?: readerSession(openReader(SChapter.create().apply { url = chapterKey })).also { sessions.put(chapterKey, it) }
        }
    }

    override fun getImageRequest(page: Page): Request = super.getImageRequest(page).newBuilder()
        .fetch(Fetch.XHR.from(page.url))
        .build()

    companion object {
        private val READER_ERROR_CODE = Regex("[A-Z0-9_]{1,64}")
        private const val SERIES_UUID_PREFIX = "series_uuid_"
        private val SERIES_UUID = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
        private const val CLOUDFLARE_MESSAGE = "Cloudflare bloqueó Aedex. Abre en WebView, completa la verificación y vuelve a actualizar."
        private const val CATALOG_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        // Aedex sends 2,000 placeholder chapters counting down from 9,999,999.
        private val DECOY_CHAPTER_NUMBERS = 9_998_000..9_999_999
        private const val DECOY_CHAPTER_MESSAGE = "Aedex devolvió capítulos falsos. Abre el enlace de la obra en un navegador externo."
        private const val PASS_COOKIE = "ax_rp"
        private const val MAX_ATTEMPTS = 3
        private val HEX_32_REGEX = Regex("^[0-9a-f]{32}$")
        private val LECTOR_REGEX = Regex("""window\.(?:readerContext|__BV_CTX__)\s*=\s*JSON\.parse\(atob\("([^"]+)"\)\)""")
    }
}

private const val RUNTIME_PACKAGE = "keiyoushi.runtime"

internal fun isRuntimeInstalled(): Boolean = runCatching { applicationContext.packageManager.getPackageInfo(RUNTIME_PACKAGE, 0) }.isSuccess

internal fun loginRequiredMessage(): String = "Importa una cookie de sesión vigente en Ajustes de Aedex."
