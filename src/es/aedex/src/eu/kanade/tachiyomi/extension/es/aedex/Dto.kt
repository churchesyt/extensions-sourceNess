package eu.kanade.tachiyomi.extension.es.aedex

import eu.kanade.tachiyomi.multisrc.catharsis.ChapterDto
import eu.kanade.tachiyomi.multisrc.catharsis.MangaChaptersDto
import eu.kanade.tachiyomi.multisrc.catharsis.MangaDto
import keiyoushi.utils.extractNextJsRsc
import keiyoushi.utils.getStringOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.stringOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.jsoup.nodes.Document
import kotlin.io.encoding.Base64

@Serializable
internal class SeriesIdentityDto(val uuid: String)

private fun Document.flightData(): String {
    // Next.js can send a text record's length and contents in separate script tags.
    return buildString {
        for (script in select("script:not([src])")) {
            val payload = script.data().substringAfter("self.__next_f.push(", "").substringBeforeLast(')')
            if (payload.startsWith("[1,")) append(payload.parseAs<JsonArray>()[1].stringOrNull.orEmpty())
        }
    }
}

internal fun Document.seriesData(slug: String): SeriesDto? = flightData().extractNextJsRsc<SeriesDto> { element ->
    val info = (element as? JsonObject)?.get("info") as? JsonObject ?: return@extractNextJsRsc false
    info.getStringOrNull("slug") == slug
}

internal fun Document.publicCatalog(): PublicCatalogDto? = flightData().extractNextJsRsc<PublicCatalogDto> { element ->
    element is JsonObject && element["allComics"] is JsonArray && element["initialPagination"] is JsonObject
}

@Serializable
internal class PublicCatalogDto(val allComics: List<JsonObject>, val initialPagination: CatalogPaginationDto)

@Serializable
internal class CatalogPaginationDto(val page: Int, val totalPages: Int)

@Serializable
class SeriesDto(
    val info: JsonObject,
    private val packedChapters: String? = null,
) {
    fun chapters(manga: MangaDto): List<ChapterDto> {
        val packed = packedChapters ?: return info.parseAs<MangaChaptersDto>().capitulos
        val bytes = Base64.decode(packed)

        // The public series page seeds its XOR stream with the FNV-1a hash of the series identity.
        var state = 0x811c9dc5.toInt()
        for (character in "${manga.id}~${manga.slug}") {
            state = (state xor character.code) * 0x01000193
        }
        if (state == 0) state = 0x9e3779b9.toInt()
        for (index in bytes.indices) {
            state = state xor (state shl 13)
            state = state xor (state ushr 17)
            state = state xor (state shl 5)
            bytes[index] = (bytes[index].toInt() xor (state ushr 8)).toByte()
        }
        return bytes.decodeToString().parseAs<List<ChapterDto>>()
    }
}

@Serializable
class FreeReaderRequest(
    private val slug: String,
    private val chapter: String,
    private val modo: String,
)

@Serializable
class FreeReaderDto(
    @SerialName("ws_url") val wsUrl: String,
    @SerialName("ws_ticket") val wsTicket: String,
)

@Serializable
class FreeReaderFrameDto(
    val type: String,
    val challenge: String? = null,
    val code: String? = null,
    @SerialName("redirect_url") val redirectUrl: String? = null,
    @SerialName("redirect_data") val redirectData: String? = null,
)

@Serializable
class FreeReaderAckDto(
    private val type: String,
    private val challenge: String,
    private val sig: String,
)

// The reader page's `window.readerContext`
@Serializable
class LectorDto(
    @SerialName("t") val token: String,
    @SerialName("h") val liveKey: String,
    val now: Long,
    val pages: List<String> = emptyList(),
)

@Serializable
class LiveRequest(
    @SerialName("h") private val liveKey: String,
)

@Serializable
class LiveTokenDto(
    @SerialName("l") val token: String,
    val ttl: Long,
)

// The NextAuth session, which carries the backend access token used as a Bearer
@Serializable
class AedexSessionDto(
    @SerialName("access_token") val accessToken: String? = null,
    private val user: AedexSessionUserDto? = null,
) {
    fun token(): String? = accessToken ?: user?.accessToken
}

@Serializable
class AedexSessionUserDto(
    @SerialName("access_token") val accessToken: String? = null,
)
