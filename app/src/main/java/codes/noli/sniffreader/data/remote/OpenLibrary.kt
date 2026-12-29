package codes.noli.sniffreader.data.remote

import codes.noli.sniffreader.domain.FoundAuthor
import codes.noli.sniffreader.domain.FoundWork
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * openlibrary.org, for what the library server doesn't know. It gets a title and an author's name and nothing else: no
 * account, no name of this app, and a client of its own that has never seen the server's password.
 */
class OpenLibrary(private val http: OkHttpClient, private val site: String = "https://openlibrary.org", private val pictures: String = "https://covers.openlibrary.org") {
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false }

    @Serializable private class Results(val docs: List<Doc> = emptyList())
    @Serializable private class Doc(val title: String = "", @SerialName("author_key") val keys: List<String> = emptyList(), @SerialName("author_name") val names: List<String> = emptyList(),
        val subject: List<String> = emptyList(), @SerialName("edition_count") val editions: Int = 0)
    @Serializable private class Person(val name: String = "", @SerialName("personal_name") val personal: String = "", @SerialName("alternate_names") val others: List<String> = emptyList(), val photos: List<Long?> = emptyList())
    class Author(val names: List<String>, val photo: Long?)

    suspend fun search(title: String, author: String): List<FoundWork> {
        val url = "$site/search.json".toHttpUrl().newBuilder().addQueryParameter("title", title).addQueryParameter("author", author)
            .addQueryParameter("fields", "title,author_key,author_name,subject,edition_count").addQueryParameter("limit", "20").build()
        return decode<Results>(url).docs.map { d -> FoundWork(d.title, d.keys.zip(d.names).map { FoundAuthor(it.first, it.second) }, d.subject, d.editions) }
    }

    suspend fun author(key: String): Author {
        val p = decode<Person>("$site/authors".toHttpUrl().newBuilder().addPathSegment("$key.json").build())
        return Author(p.others + p.personal + p.name, p.photos.firstOrNull { it != null && it > 0 }) // -1 stands for a photo that was taken down.
    }

    suspend fun photo(id: Long): ByteArray = get("$pictures/a/id/$id-L.jpg".toHttpUrl(), MAX_PHOTO)

    private suspend inline fun <reified T> decode(url: HttpUrl): T =
        try { json.decodeFromString<T>(get(url, MAX_ANSWER).decodeToString()) } catch (e: IllegalArgumentException) { throw ServerException.BadAnswer("not what Open Library usually says", e) }

    private suspend fun get(url: HttpUrl, limit: Long): ByteArray = withContext(Dispatchers.IO) {
        try {
            http.newCall(Request.Builder().url(url).header("User-Agent", "ereader/1.0").build()).await().use { r ->
                if (!r.isSuccessful) throw ServerException.BadStatus(r.code)
                r.body.source().run { if (request(limit + 1)) throw ServerException.BadAnswer("too big"); readByteArray() }
            }
        } catch (e: IOException) { throw ServerException.Unreachable(e) }
    }

    private companion object { const val MAX_ANSWER = 4L * 1024 * 1024; const val MAX_PHOTO = 4L * 1024 * 1024 }
}
