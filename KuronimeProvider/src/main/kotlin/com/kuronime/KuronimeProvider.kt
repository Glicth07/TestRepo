package com.kuronime

import android.util.Base64
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.nicehttp.RequestBodyTypes
import kotlinx.coroutines.CancellationException
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.nodes.Document
import java.math.BigInteger
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class KuronimeProvider : MainAPI() {
    override var mainUrl = "https://kuronime.sbs"
    override var name = "Kuronime"
    override val hasQuickSearch = true
    override val hasMainPage = true
    override var lang = "id"
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA
    )

    private val mapper = ObjectMapper()

    private val baseHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Accept-Language" to "id-ID,id;q=0.9,en;q=0.8"
    )

    private data class ApiSession(
        val xsrfToken: String,
        val cookieHeader: String
    )

    companion object {
        // <html data-key-namespace="kuro">
        private const val NAMESPACE = "kuro"
    }

    override val mainPage = mainPageOf(
        "$mainUrl/anime/page/%d/?status=ongoing&order=update" to "Ongoing Anime",
        "$mainUrl/anime/page/%d/?status=completed&order=update" to "Completed Anime",
        "$mainUrl/anime/page/%d/?order=update" to "New Anime Series",
        "$mainUrl/popular-anime/page/%d" to "Most Popular",
        "$mainUrl/anime/page/%d/?type=movie&order=update" to "Movies",
        "$mainUrl/anime/page/%d/?type=ova&order=update" to "OVA"
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val response = app.get(
            request.data.replace("%d", page.toString()),
            headers = baseHeaders
        )
        val props = response.document.pageProps()
        val home = props?.get("anime").arrayOrEmpty().mapNotNull { it.toSearchResult() }
        val hasNext = props?.get("pagination")?.intOrNull("lastPage")?.let { it > page }
            ?: home.isNotEmpty()

        return newHomePageResponse(request.name, home, hasNext = hasNext)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    override suspend fun search(query: String): List<SearchResponse>? {
        if (query.isBlank()) return null
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val response = app.get("$mainUrl/anime?q=$encodedQuery", headers = baseHeaders)
        return response.document.pageProps()
            ?.get("anime")
            .arrayOrEmpty()
            .mapNotNull { it.toSearchResult() }
    }

    override suspend fun load(url: String): LoadResponse {
        val response = app.get(url, headers = baseHeaders)
        val props = response.document.pageProps()
            ?: throw ErrorLoadingException("Unable to read page data")
        val anime = props.get("anime")?.takeIf { it.isObject }
            ?: throw ErrorLoadingException("Anime data not found")

        val title = anime.textOrNull("title")
            ?: throw ErrorLoadingException("Anime title not found")
        val href = fixUrl(anime.textOrNull("href") ?: url)
        val poster = anime.textOrNull("poster")?.let { fixUrl(it) }
        val banner = anime.textOrNull("banner")?.let { fixUrl(it) }
        val tvType = getType(anime.textOrNull("type"))
        val status = getStatus(anime.textOrNull("status"))
        val year = anime.intOrNull("year")
        val score = anime.doubleOrNull("score")
        val duration = parseDuration(anime.textOrNull("duration"))
        val trailer = anime.textOrNull("trailer")

        val tags = (
            anime.labelList("genres") +
                anime.labelList("studios") +
                anime.labelList("tags")
            ).distinct()

        val isMovie = tvType == TvType.AnimeMovie
        val episodes = props.get("episodes").arrayOrEmpty().mapNotNull { episode ->
            val episodeHref = episode.textOrNull("href") ?: return@mapNotNull null
            val number = episode.intOrNull("number")

            newEpisode(fixUrl(episodeHref)) {
                this.episode = if (isMovie) (number ?: 0).coerceAtLeast(1) else number
                this.name = episodeName(episode.textOrNull("title"), number, title)
                this.posterUrl = episode.textOrNull("cover")?.let { fixUrl(it) } ?: poster
            }
        }.sortedByDescending { it.episode ?: 0 }

        val recommendations = props.get("recommended")
            .arrayOrEmpty()
            .mapNotNull { it.toSearchResult() }

        return newAnimeLoadResponse(title, href, tvType) {
            this.posterUrl = poster
            this.backgroundPosterUrl = banner ?: poster
            this.plot = anime.textOrNull("description")
            this.year = year
            this.duration = duration
            this.score = Score.from10(score)
            this.showStatus = status
            this.engName = anime.textOrNull("english")
            this.japName = anime.textOrNull("japanese")
            this.tags = tags
            this.recommendations = recommendations
            addEpisodes(DubStatus.Subbed, episodes)
            addTrailer(trailer)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val episodeUrl = fixUrl(data)
        val slug = episodeUrl
            .substringBefore('?')
            .substringBefore('#')
            .trimEnd('/')
            .substringAfterLast('/')
        if (slug.isBlank()) return false

        val session = createApiSession() ?: return false
        val stream = securePost(
            kind = "stream",
            path = "/api/v1/episodes/$slug/stream",
            payload = emptyMap(),
            referer = episodeUrl,
            session = session
        ) ?: return false

        var found = false

        // The direct HLS master playlist is the fastest and most reliable source.
        stream.textOrNull("url")?.let { hlsUrl ->
            try {
                M3u8Helper.generateM3u8(
                    this.name,
                    hlsUrl,
                    episodeUrl,
                    headers = mapOf(
                        "Referer" to episodeUrl,
                        "Origin" to mainUrl
                    )
                ).forEach {
                    callback(it)
                    found = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Mirror servers may still work.
            }
        }

        // Resolve the best available quality from every mirror host.
        stream.get("mirrors").arrayOrEmpty().forEach { mirror ->
            val host = mirror.textOrNull("host") ?: return@forEach
            val bestSource = mirror.get("sources")
                .arrayOrEmpty()
                .maxByOrNull { qualityRank(it.textOrNull("label")) }
                ?: return@forEach
            val label = bestSource.textOrNull("label") ?: "auto"

            val resolved = securePost(
                kind = "mirror",
                path = "/api/v1/episodes/$slug/mirror",
                payload = mapOf(
                    "kind" to "embed",
                    "host" to host,
                    "label" to label
                ),
                referer = episodeUrl,
                session = session
            ) ?: return@forEach
            val embedUrl = resolved.textOrNull("url") ?: return@forEach

            try {
                loadExtractor(embedUrl, episodeUrl, subtitleCallback) { link ->
                    link.quality = getQualityFromName(label)
                    callback(link)
                    found = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Try the remaining mirrors.
            }
        }

        stream.get("embeds").arrayOrEmpty().forEach { embed ->
            val embedUrl = when {
                embed.isTextual -> embed.asText().trim().takeIf { it.isNotEmpty() }
                else -> embed.textOrNull("url")
                    ?: embed.textOrNull("embed")
                    ?: embed.textOrNull("src")
            } ?: return@forEach

            try {
                loadExtractor(embedUrl, episodeUrl, subtitleCallback) { link ->
                    callback(link)
                    found = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Try the remaining embeds.
            }
        }

        return found
    }

    private fun JsonNode.toSearchResult(): SearchResponse? {
        val title = textOrNull("title") ?: return null
        val href = textOrNull("href") ?: return null
        val released = get("episodes").intOrNull("released")

        return newAnimeSearchResponse(title, fixUrl(href), getType(textOrNull("type"))) {
            this.posterUrl = textOrNull("poster")?.let { fixUrl(it) }
            addSub(released)
        }
    }

    private fun Document.pageProps(): JsonNode? {
        val script = selectFirst("script[data-page=app]") ?: return null
        return try {
            mapper.readTree(script.data()).get("props")
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun createApiSession(): ApiSession? {
        val response = try {
            app.get(
                "$mainUrl/api/v1/csrf-token",
                headers = baseHeaders + mapOf("Accept" to "application/json"),
                referer = "$mainUrl/"
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }

        if (!response.isSuccessful) return null

        val cookies = response.headers
            .filter { it.first.equals("set-cookie", ignoreCase = true) }
            .mapNotNull { parseCookie(it.second) }
            .toMap()
        if (cookies.isEmpty()) return null

        val xsrfToken = cookies.entries
            .firstOrNull { it.key.endsWith("-xsrf", ignoreCase = true) }
            ?.value
            ?.let { URLDecoder.decode(it, "UTF-8") }
            ?: return null

        return ApiSession(
            xsrfToken = xsrfToken,
            cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        )
    }

    private suspend fun securePost(
        kind: String,
        path: String,
        payload: Map<String, String>,
        referer: String,
        session: ApiSession
    ): JsonNode? {
        return try {
            val keyPair = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()

            val encodedPublicKey = keyPair.public.encoded
            if (encodedPublicKey.size < 65) return null

            // X.509 SubjectPublicKeyInfo ends with the uncompressed EC point (0x04 || X || Y).
            val publicKeyRaw = encodedPublicKey.copyOfRange(
                encodedPublicKey.size - 65,
                encodedPublicKey.size
            )

            val body = mapper.createObjectNode().apply {
                payload.forEach { (key, value) -> put(key, value) }
                put("k", base64UrlEncode(publicKeyRaw))
            }

            val response = app.post(
                "$mainUrl$path",
                requestBody = body.toString()
                    .toRequestBody(RequestBodyTypes.JSON.toMediaTypeOrNull()),
                headers = baseHeaders + mapOf(
                    "Accept" to "application/json",
                    "X-Requested-With" to "XMLHttpRequest",
                    "X-XSRF-TOKEN" to session.xsrfToken,
                    "Cookie" to session.cookieHeader,
                    "Referer" to referer,
                    "Origin" to mainUrl
                ),
                referer = referer
            )
            if (!response.isSuccessful) return null

            val root = mapper.readTree(response.text)

            // Error/plain responses are sometimes returned without encryption.
            if (root.path("v").asInt() != 1) {
                return root.takeIf { it.has("url") || it.has("mirrors") }
            }

            val serverPublicKey = base64UrlDecode(root.textOrNull("k") ?: return null)
            val nonce = base64UrlDecode(root.textOrNull("n") ?: return null)
            val cipherText = base64UrlDecode(root.textOrNull("c") ?: return null)
            if (serverPublicKey.size != 65) return null

            val curve = AlgorithmParameters.getInstance("EC").apply {
                init(ECGenParameterSpec("secp256r1"))
            }.getParameterSpec(ECParameterSpec::class.java)

            val serverPoint = ECPoint(
                BigInteger(1, serverPublicKey.copyOfRange(1, 33)),
                BigInteger(1, serverPublicKey.copyOfRange(33, 65))
            )
            val serverKey = KeyFactory.getInstance("EC")
                .generatePublic(ECPublicKeySpec(serverPoint, curve))

            val agreement = KeyAgreement.getInstance("ECDH").apply {
                init(keyPair.private)
                doPhase(serverKey, true)
            }
            val sharedSecret = agreement.generateSecret()

            val aesKey = hkdfSha256(
                ikm = sharedSecret,
                salt = publicKeyRaw,
                info = "$NAMESPACE-response-v1:$kind".toByteArray(Charsets.UTF_8),
                length = 32
            )

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(aesKey, "AES"),
                GCMParameterSpec(128, nonce)
            )
            cipher.updateAAD("v1:$kind".toByteArray(Charsets.UTF_8))

            mapper.readTree(cipher.doFinal(cipherText))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt

        mac.init(SecretKeySpec(actualSalt, "HmacSHA256"))
        val pseudoRandomKey = mac.doFinal(ikm)

        mac.init(SecretKeySpec(pseudoRandomKey, "HmacSHA256"))
        val output = ByteArray(length)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1

        while (offset < length) {
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()

            val size = minOf(previous.size, length - offset)
            previous.copyInto(output, offset, 0, size)
            offset += size
            counter++
        }

        return output
    }

    private fun base64UrlEncode(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun base64UrlDecode(value: String): ByteArray {
        val padded = value + "=".repeat((4 - value.length % 4) % 4)
        return Base64.decode(padded, Base64.URL_SAFE or Base64.NO_WRAP)
    }

    private fun parseCookie(value: String): Pair<String, String>? {
        val pair = value.substringBefore(';').trim()
        val separator = pair.indexOf('=')
        if (separator <= 0) return null
        return pair.substring(0, separator).trim() to pair.substring(separator + 1).trim()
    }

    private fun getType(type: String?): TvType = when {
        type == null -> TvType.Anime
        type.contains("Movie", ignoreCase = true) -> TvType.AnimeMovie
        type.contains("OVA", ignoreCase = true) ||
            type.contains("ONA", ignoreCase = true) ||
            type.contains("Special", ignoreCase = true) -> TvType.OVA
        else -> TvType.Anime
    }

    private fun getStatus(status: String?): ShowStatus? = when {
        status.equals("Ongoing", ignoreCase = true) -> ShowStatus.Ongoing
        status.equals("Completed", ignoreCase = true) -> ShowStatus.Completed
        else -> null
    }

    private fun parseDuration(value: String?): Int? {
        if (value.isNullOrBlank()) return null

        val hours = Regex("(\\d+)\\s*h", RegexOption.IGNORE_CASE)
            .find(value)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val minutes = Regex("(\\d+)\\s*m", RegexOption.IGNORE_CASE)
            .find(value)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val total = hours * 60 + minutes

        return total.takeIf { it > 0 } ?: value.toIntOrNull()
    }

    private fun qualityRank(label: String?): Int =
        label?.let {
            Regex("(\\d{3,4})").find(it)?.groupValues?.get(1)?.toIntOrNull()
        } ?: -1

    private fun episodeName(raw: String?, number: Int?, animeTitle: String): String? {
        var value = raw?.trim().orEmpty()
        if (value.isEmpty()) return number?.let { "Episode $it" }

        value = value.replace(Regex("(?i)\\s*subtitle\\s+indonesia\\s*$"), "").trim()
        if (animeTitle.isNotBlank()) {
            value = value.replace(Regex("(?i)^${Regex.escape(animeTitle)}\\s*"), "").trim()
        }

        return value.ifEmpty { number?.let { "Episode $it" } }
    }

    private fun JsonNode?.textOrNull(field: String): String? {
        val node = this?.get(field) ?: return null
        if (node.isNull || !node.isTextual) return null
        return node.asText().trim().takeIf { it.isNotEmpty() }
    }

    private fun JsonNode?.intOrNull(field: String): Int? {
        val node = this?.get(field) ?: return null
        return if (node.isNumber) node.asInt() else null
    }

    private fun JsonNode?.doubleOrNull(field: String): Double? {
        val node = this?.get(field) ?: return null
        return if (node.isNumber) node.asDouble() else null
    }

    private fun JsonNode?.arrayOrEmpty(): List<JsonNode> {
        val node = this ?: return emptyList()
        if (!node.isArray) return emptyList()
        return (0 until node.size()).map { node.get(it) }
    }

    private fun JsonNode?.labelList(field: String): List<String> =
        this?.get(field).arrayOrEmpty().mapNotNull { item ->
            when {
                item.isTextual -> item.asText().trim().takeIf { it.isNotEmpty() }
                item.isObject -> item.textOrNull("label")
                else -> null
            }
        }
}
