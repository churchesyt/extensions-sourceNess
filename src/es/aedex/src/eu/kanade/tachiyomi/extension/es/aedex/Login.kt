package eu.kanade.tachiyomi.extension.es.aedex

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.InputType
import android.widget.EditText
import android.widget.Toast
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.utils.getPreferences
import keiyoushi.utils.parseAs
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import okhttp3.CacheControl
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

private const val PREF_ACCESS_TOKEN = "pref_access_token"
private const val PREF_EXTERNAL_ACCOUNT = "pref_external_account"
private const val PREF_SESSION_COOKIES = "pref_session_cookies"
private const val PREF_SESSION_CHECKED = "pref_session_checked"
private const val SESSION_COOKIE = "__Secure-next-auth.session-token"
private const val LOGIN_PATH = "auth/login"
private const val SESSION_PATH = "api/auth/session"

internal fun Aedex.setupAccountPreferences(screen: PreferenceScreen) {
    val context = screen.context
    // The extension stubs omit Preference(Context). Action rows use the host's plain Preference.
    val preferenceConstructor = Preference::class.java.getConstructor(Context::class.java)
    val remove = preferenceConstructor.newInstance(context).apply {
        key = "aedex_remove_account"
        title = "Quitar cuenta de la extensión"
        summary = "Borra el token y la cookie importados."
        setEnabled(storedAccessToken() != null || getPreferences().contains(PREF_SESSION_COOKIES))
        setOnPreferenceClickListener {
            val preferences = getPreferences()
            synchronized(preferences) {
                preferences.edit()
                    .remove(PREF_ACCESS_TOKEN)
                    .remove(PREF_SESSION_COOKIES)
                    .remove(PREF_SESSION_CHECKED)
                    .putBoolean(PREF_EXTERNAL_ACCOUNT, true)
                    .apply()
            }
            setEnabled(false)
            true
        }
    }
    fun openInBrowser(path: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$baseUrl/$path")).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "No hay un navegador disponible.", Toast.LENGTH_SHORT).show()
        }
    }
    fun importCredential(title: String, hint: String, error: String, store: (String) -> Boolean) {
        val input = EditText(context).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Importar", null)
            .create()
        dialog.setOnDismissListener { input.text.clear() }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (store(input.text.toString())) {
                remove.setEnabled(true)
                dialog.dismiss()
                Toast.makeText(context, "Sesión importada.", Toast.LENGTH_SHORT).show()
            } else {
                input.error = error
            }
        }
    }
    screen.addPreference(
        preferenceConstructor.newInstance(context).apply {
            key = "aedex_open_login"
            title = "1. Iniciar sesión en el navegador"
            summary = "Entra con tu cuenta en la página oficial de Aedex."
            setOnPreferenceClickListener {
                openInBrowser(LOGIN_PATH)
                true
            }
        },
    )
    screen.addPreference(
        preferenceConstructor.newInstance(context).apply {
            key = "aedex_open_session"
            title = "2. Abrir datos de sesión"
            summary = "Usa el mismo navegador y copia el JSON de la página."
            setOnPreferenceClickListener {
                openInBrowser(SESSION_PATH)
                true
            }
        },
    )
    screen.addPreference(
        preferenceConstructor.newInstance(context).apply {
            key = "aedex_import_session"
            title = "Importar token del JSON"
            summary = "Importa el token de la API. El lector requiere la cookie de sesión."
            setOnPreferenceClickListener {
                importCredential("Importar token de Aedex", "JSON de sesión", "Pega el JSON de una sesión iniciada en Aedex.") { text ->
                    val token = sessionToken(text) ?: return@importCredential false
                    storeAccessToken(token, external = true)
                    true
                }
                true
            }
        },
    )
    screen.addPreference(
        preferenceConstructor.newInstance(context).apply {
            key = "aedex_import_cookie"
            title = "Importar cookie de sesión"
            summary = "Pega la cabecera Cookie del navegador para leer a partir del capítulo 4."
            setOnPreferenceClickListener {
                importCredential("Importar cookie de Aedex", "Cabecera Cookie", "No se encontró una cookie de sesión de Aedex válida.") { text ->
                    val cookies = parseSessionCookies(text)
                    if (cookies.isEmpty()) return@importCredential false
                    val preferences = getPreferences()
                    synchronized(preferences) {
                        preferences.edit()
                            .putStringSet(PREF_SESSION_COOKIES, cookies.map { (name, value) -> "$name=$value" }.toSet())
                            .putBoolean(PREF_EXTERNAL_ACCOUNT, true)
                            .remove(PREF_SESSION_CHECKED)
                            .remove(PREF_ACCESS_TOKEN)
                            .apply()
                    }
                    true
                }
                true
            }
        },
    )
    screen.addPreference(remove)
}

private val sessionCookieChunk = Regex("""\Q$SESSION_COOKIE\E\.(0|[1-9][0-9]*)""")
private val sessionCookieValue = Regex("[A-Za-z0-9_.-]+")

private fun isSessionCookie(name: String) = name == SESSION_COOKIE || sessionCookieChunk.matches(name)

private fun parseSessionCookies(header: String): List<Pair<String, String>> {
    val cookies = header.split(';').mapNotNull { entry ->
        val pair = entry.trim().substringAfter("Cookie:", entry.trim()).trim().split('=', limit = 2)
        val name = pair.first()
        val value = pair.getOrNull(1)?.trim() ?: return@mapNotNull null
        if (isSessionCookie(name) && sessionCookieValue.matches(value)) name to value else null
    }
    return cookies.singleOrNull { it.first == SESSION_COOKIE }?.let(::listOf) ?: cookies
        .filter { it.first != SESSION_COOKIE }
        .sortedBy { it.first.substringAfterLast('.').toIntOrNull() }
        .takeIf { chunks -> chunks.withIndex().all { (index, cookie) -> cookie.first == "$SESSION_COOKIE.$index" } }
        .orEmpty()
}

internal fun Aedex.accountCookieJar(delegate: CookieJar): CookieJar = object : CookieJar {
    private fun usesImportedSession(url: HttpUrl) = url.isSecureHost(baseUrl.toHttpUrl().host) &&
        getPreferences().getBoolean(PREF_EXTERNAL_ACCOUNT, false)

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val cookies = delegate.loadForRequest(url)
        if (!usesImportedSession(url)) return cookies
        val imported = getPreferences().getStringSet(PREF_SESSION_COOKIES, emptySet()).orEmpty()
        return cookies.filterNot { isSessionCookie(it.name) } + parseSessionCookies(imported.joinToString("; ")).map { (name, value) ->
            Cookie.Builder().name(name).value(value).hostOnlyDomain(url.host).path("/").secure().httpOnly().build()
        }
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        delegate.saveFromResponse(url, if (usesImportedSession(url)) cookies.filterNot { isSessionCookie(it.name) } else cookies)
    }
}

private fun sessionToken(session: String): String? = try {
    session.parseAs<AedexSessionDto>().token()?.trim()?.takeIf { it.isNotEmpty() && it.none(Char::isWhitespace) }
} catch (_: SerializationException) {
    null
}

/**
 * The `access_token` the site's own client pulls from the NextAuth session and sends as
 * `Authorization: Bearer` on the backend and reader calls.
 */
internal fun Aedex.storedAccessToken(): String? = getPreferences().getString(PREF_ACCESS_TOKEN, null)

private fun Aedex.storeAccessToken(token: String?, external: Boolean = false) {
    getPreferences().edit().apply {
        if (token == null) remove(PREF_ACCESS_TOKEN) else putString(PREF_ACCESS_TOKEN, token)
        if (external) putBoolean(PREF_EXTERNAL_ACCOUNT, true)
    }.apply()
}

/**
 * Asks the site's session endpoint (authenticated by the session cookie) for a fresh access token.
 *
 * @return true if a new, different token was stored.
 */
private suspend fun Aedex.refreshAccessToken(): Boolean {
    if (getPreferences().getBoolean(PREF_EXTERNAL_ACCOUNT, false)) return false
    val token = runCatching {
        client.get("$baseUrl/$SESSION_PATH", headers, Fetch.XHR).parseAs<AedexSessionDto>().token()
    }.getOrNull()
    if (token == null || token == storedAccessToken()) return false
    storeAccessToken(token)
    return true
}

internal suspend fun Aedex.refreshAccountSession(force: Boolean = false): Boolean = accountRefreshLock.withLock {
    val preferences = getPreferences()
    val now = Clock.System.now().toEpochMilliseconds()
    val interval = if (force) 1.minutes else 12.hours
    val current = synchronized(preferences) {
        val imported = preferences.getStringSet(PREF_SESSION_COOKIES, null)?.toSet()
        if (imported != null) {
            val checked = preferences.getLong(PREF_SESSION_CHECKED, 0L)
            if (now - checked in 0 until interval.inWholeMilliseconds) return@withLock false
            preferences.edit().putLong(PREF_SESSION_CHECKED, now).apply()
        }
        imported
    } ?: return@withLock force && refreshAccessToken()
    val url = "$baseUrl/$SESSION_PATH".toHttpUrl()
    val updated = try {
        client.get(url, headers, Fetch.XHR, cacheControl = CacheControl.FORCE_NETWORK, ensureSuccess = false).use { response ->
            if (!response.isSuccessful || response.request.url != url) return@withLock false
            val cookies = Cookie.parseAll(url, response.headers).filter {
                isSessionCookie(it.name) && it.domain == url.host && it.secure && it.path == "/" && it.expiresAt > now
            }
            parseSessionCookies(cookies.joinToString("; ") { "${it.name}=${it.value}" })
                .map { (name, value) -> "$name=$value" }.toSet()
        }
    } catch (_: IOException) {
        return@withLock false
    }
    if (updated.isEmpty() || updated == current) return@withLock false
    synchronized(preferences) {
        if (preferences.getStringSet(PREF_SESSION_COOKIES, null) != current) return@withLock false
        preferences.edit().putStringSet(PREF_SESSION_COOKIES, updated).apply()
    }
    true
}
