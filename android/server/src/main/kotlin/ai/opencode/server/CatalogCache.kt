package ai.opencode.server

import okhttp3.Cache
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okio.ByteString.Companion.encodeUtf8
import java.io.File
import java.io.IOException

/** The catalog routes the server answers with an `ETag` and without configured settings or headers. */
internal enum class CatalogRoute(val path: String) {
    ConfigShell("/api/config/shell"),
    Skill("/api/skill"),
    Project("/api/project"),
    Location("/api/location");

    companion object {
        private val byPath = entries.associateBy { it.path }

        fun of(method: String, path: String): CatalogRoute? = if (method == "GET") byPath[path] else null
    }
}

/** Catalog responses kept on disk and revalidated on every read. One instance per directory. */
internal class CatalogCache(cacheDirectory: File) {
    val cache = Cache(File(cacheDirectory, DIRECTORY), MAX_BYTES)

    fun install(client: OkHttpClient): OkHttpClient = client.newBuilder()
        .cache(cache)
        .addInterceptor(::scope)
        .addNetworkInterceptor(::revalidateOnly)
        .build()

    private fun scope(chain: Interceptor.Chain): Response {
        val request = chain.request().newBuilder().removeHeader(SCOPE_HEADER)
        val owner = chain.call().request().tag(Owner::class.java)
        if (owner != null) request.header(SCOPE_HEADER, owner.digest(request.build().headers))
        return chain.proceed(request.build())
    }

    private fun revalidateOnly(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val origin = chain.call().request()
        val scoped = origin.tag(Owner::class.java) != null && request.url == origin.url
        val response = chain.proceed(request.newBuilder().removeHeader(SCOPE_HEADER).build())
        val refused = response.cacheControl.noStore ||
            response.headers.values("Vary").any { vary -> vary.split(',').any { it.trim() == "*" } }
        val revalidated = response.code == 304 && request.header("If-None-Match") != null
        val storable = scoped && !refused && (revalidated || response.code == 200 && response.header("ETag") != null)
        if (scoped && revalidated && refused) evict(request.url)
        // OkHttp rewrites a revalidated entry even under `no-store`, with every request header `Vary` names.
        return response.newBuilder()
            .request(request)
            .header("Cache-Control", if (storable) "private, no-cache" else "no-store")
            .header("Vary", SCOPE_HEADER)
            .removeHeader("Set-Cookie")
            .removeHeader("Expires")
            .build()
    }

    /** Deletes every response stored from any of [server]'s addresses. Touches disk. */
    fun evict(server: OpenCodeServer) {
        val origins = server.candidateURLs.mapNotNull { server.copy(url = it).endpoint("/")?.origin() }.toSet()
        if (origins.isEmpty()) return
        evictWhere { it.toHttpUrlOrNull()?.origin() in origins }
    }

    private fun evict(url: HttpUrl) {
        val target = url.toString()
        evictWhere { it == target }
    }

    private inline fun evictWhere(matches: (String) -> Boolean) {
        try {
            val urls = cache.urls()
            while (urls.hasNext()) {
                if (matches(urls.next())) urls.remove()
            }
        } catch (_: IOException) {
        }
    }

    private fun HttpUrl.origin() = Triple(scheme, host, port)

    /** The server a cached response belongs to. */
    class Owner(private val serverID: String) {
        fun digest(headers: Headers): String = buildString {
            append(serverID.length).append(':').append(serverID)
            for ((name, value) in headers) {
                val key = name.lowercase()
                if (key in PER_REQUEST_HEADERS) continue
                append(key.length).append(':').append(key).append(value.length).append(':').append(value)
            }
        }.encodeUtf8().sha256().hex()
    }

    companion object {
        const val DIRECTORY = "http-cache"
        const val MAX_BYTES = 64L * 1024 * 1024
        private const val SCOPE_HEADER = "X-OpenCode-Cache-Scope"
        private val PER_REQUEST_HEADERS = setOf("x-opencode-op", "x-opencode-req", "x-opencode-attempt")
    }
}

/** Opens its one [CatalogCache] the first time [directory] is known. */
internal class DeferredCatalogCache(private val directory: () -> File?) {
    private var cache: CatalogCache? = null

    @Synchronized
    fun open(): CatalogCache? = cache ?: directory()?.let { CatalogCache(it) }?.also { cache = it }

    fun attach(client: OkHttpClient): OkHttpClient? = open()?.install(client)
}
