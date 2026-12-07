package com.music.bitchord.data.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.w3c.dom.Element
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Cloud Sync on a WebDAV server: one collection named `NiffMusic` under the address
 * the user gave, created with MKCOL when it is not there.
 *
 * Basic auth. Redirects are followed by hand and only within the same scheme,
 * host and port, so the password is never sent anywhere the user did not type.
 * Writes go to a temporary name and are MOVEd over the real one where the
 * server allows it, so a reader never sees half a file; a server that refuses
 * MOVE gets a plain PUT.
 */
class WebDavRemoteStore(
    address: String,
    private val user: String,
    private val password: String,
    baseClient: OkHttpClient,
) : RemoteStore {

    private val client = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    /** The address the user gave, normalised. */
    val base: HttpUrl = normalize(address)
        ?: throw RemoteStoreException(RemoteStoreException.Kind.NOT_FOUND, "That is not a web address")

    /** The `NiffMusic` collection under it. */
    val collection: HttpUrl = base.newBuilder().addPathSegment(FOLDER).addPathSegment("").build()

    private var moveWorks = true
    private var collectionReady = false

    private fun fileUrl(name: String): HttpUrl {
        require(SAFE_NAME.matches(name)) { "Bad file name" }
        return collection.newBuilder().addPathSegment(name).build()
    }

    private fun request(url: HttpUrl) = Request.Builder().url(url)
        .header("Authorization", Credentials.basic(user, password, Charsets.UTF_8))
        .header("User-Agent", "NiffMusic")

    /** Runs [build] against [url], following redirects that stay on the same server. */
    private fun call(url: HttpUrl, build: (Request.Builder) -> Request.Builder): Response {
        var target = url
        repeat(MAX_REDIRECTS) {
            val response = try {
                client.newCall(build(request(target)).build()).execute()
            } catch (e: IOException) {
                throw mapIo(e)
            }
            if (response.code !in REDIRECTS) return response
            val location = response.header("Location")
            response.close()
            val next = location?.let { target.resolve(it) }
                ?: throw RemoteStoreException(RemoteStoreException.Kind.OTHER, "The server answered with a redirect to nowhere")
            if (next.scheme != target.scheme || next.host != target.host || next.port != target.port) {
                throw RemoteStoreException(
                    RemoteStoreException.Kind.NOT_FOUND,
                    "The server sends NiffMusic to another address (${next.host}). Use that address instead.",
                )
            }
            target = next
        }
        throw RemoteStoreException(RemoteStoreException.Kind.OTHER, "Too many redirects")
    }

    /** Checks the server and the account, and makes the `NiffMusic` folder; for "Test and connect". */
    suspend fun connect() = withContext(Dispatchers.IO) {
        ensureCollection()
        // Can this account write here? A small file, then gone.
        val probe = ".NiffMusic-probe-${UUID.randomUUID().toString().take(8)}"
        call(fileUrl(probe)) { it.put(ByteArray(1).toRequestBody(OCTET)) }.use { check(it, "write a test file") }
        call(fileUrl(probe)) { it.delete() }.close()
        Unit
    }

    private fun ensureCollection() {
        if (collectionReady) return
        call(collection) { it.method("PROPFIND", PROPFIND_BODY.toRequestBody(XML)).header("Depth", "0") }.use { response ->
            when (response.code) {
                207, in 200..299 -> {
                    collectionReady = true
                    return
                }
                404 -> Unit
                else -> check(response, "open the server")
            }
        }
        call(collection) { it.method("MKCOL", null) }.use { response ->
            when (response.code) {
                in 200..299, 405 -> collectionReady = true // 405: already there
                409 -> throw RemoteStoreException(
                    RemoteStoreException.Kind.NOT_FOUND,
                    "That address was not found on the server. Check the path after the server name.",
                )
                else -> check(response, "make the NiffMusic folder")
            }
        }
    }

    override suspend fun list(): List<RemoteFile> = withContext(Dispatchers.IO) {
        ensureCollection()
        call(collection) { it.method("PROPFIND", PROPFIND_BODY.toRequestBody(XML)).header("Depth", "1") }.use { response ->
            check(response, "list the NiffMusic folder")
            parse(response.body?.string().orEmpty(), collection)
        }
    }

    override suspend fun read(name: String): ByteArray = withContext(Dispatchers.IO) {
        call(fileUrl(name)) { it.get() }.use { response ->
            check(response, "read $name")
            response.body?.bytes() ?: ByteArray(0)
        }
    }

    override suspend fun write(name: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
        ensureCollection()
        if (moveWorks) {
            val temporary = ".tmp-${UUID.randomUUID().toString().take(8)}-$name"
            call(fileUrl(temporary)) { it.put(bytes.toRequestBody(OCTET)) }.use { check(it, "upload $name") }
            val moved = call(fileUrl(temporary)) {
                it.method("MOVE", null)
                    .header("Destination", fileUrl(name).toString())
                    .header("Overwrite", "T")
            }.use { it.code in 200..299 }
            if (moved) return@withContext
            moveWorks = false
            runCatching { call(fileUrl(temporary)) { it.delete() }.close() }
        }
        call(fileUrl(name)) { it.put(bytes.toRequestBody(OCTET)) }.use { check(it, "upload $name") }
        Unit
    }

    override suspend fun delete(name: String) = withContext(Dispatchers.IO) {
        call(fileUrl(name)) { it.delete() }.use { response ->
            if (response.code != 404) check(response, "delete $name")
        }
    }

    private fun check(response: Response, doing: String) {
        val code = response.code
        if (code in 200..299 || code == 207) return
        throw when (code) {
            401 -> RemoteStoreException(RemoteStoreException.Kind.NEEDS_SIGN_IN, "Wrong user name or password")
            403 -> RemoteStoreException(RemoteStoreException.Kind.OTHER, "The server does not let this account $doing")
            404, 405, 501 -> RemoteStoreException(
                RemoteStoreException.Kind.NOT_FOUND,
                "No WebDAV server at that address (it answered $code)",
            )
            507 -> RemoteStoreException(RemoteStoreException.Kind.NO_SPACE, "The server has no space left")
            else -> RemoteStoreException(RemoteStoreException.Kind.OTHER, "Could not $doing (the server answered $code)")
        }
    }

    companion object {
        const val FOLDER = "NiffMusic"
        private const val MAX_REDIRECTS = 5
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private val XML = "application/xml; charset=utf-8".toMediaType()
        private val OCTET = "application/octet-stream".toMediaType()
        private val SAFE_NAME = Regex("""[A-Za-z0-9._-]{1,200}""")

        private const val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>"""

        /**
         * The address as typed, made a URL: `https://` when no scheme was typed,
         * and a trailing slash so it reads as a folder. Null when it is not one.
         */
        fun normalize(address: String): HttpUrl? {
            val trimmed = address.trim()
            if (trimmed.isEmpty()) return null
            val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
            val url = withScheme.toHttpUrlOrNull() ?: return null
            return if (url.encodedPath.endsWith("/")) url else url.newBuilder().addPathSegment("").build()
        }

        /** Whether [address] would be used over plain http (a warning in the window). */
        fun isPlainHttp(address: String): Boolean = normalize(address)?.scheme == "http"

        fun mapIo(e: IOException): RemoteStoreException = when (e) {
            is RemoteStoreException -> e
            is javax.net.ssl.SSLPeerUnverifiedException,
            is javax.net.ssl.SSLHandshakeException,
            -> RemoteStoreException(
                RemoteStoreException.Kind.CERTIFICATE,
                "The server's certificate is not trusted by this device",
                e,
            )
            // OkHttp's answer to http:// where the app's network security
            // config allows only https (all hosts but this device itself).
            is java.net.UnknownServiceException -> RemoteStoreException(
                RemoteStoreException.Kind.NOT_FOUND,
                "NiffMusic only connects to WebDAV servers over https. Use the server's https address.",
                e,
            )
            is java.net.UnknownHostException -> RemoteStoreException(
                RemoteStoreException.Kind.NETWORK,
                "Could not find that server. Check the address and the connection.",
                e,
            )
            else -> RemoteStoreException(RemoteStoreException.Kind.NETWORK, "Could not reach the server", e)
        }

        /** The files (not folders) of a PROPFIND answer for [folder]. */
        fun parse(xml: String, folder: HttpUrl): List<RemoteFile> {
            if (xml.isBlank()) return emptyList()
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { isExpandEntityReferences = false }
            }
            val doc = factory.newDocumentBuilder().parse(xml.byteInputStream())
            val responses = doc.getElementsByTagNameNS("DAV:", "response")
            val folderPath = folder.encodedPath.trimEnd('/')
            val out = mutableListOf<RemoteFile>()
            for (i in 0 until responses.length) {
                val response = responses.item(i) as Element
                val href = response.firstText("href") ?: continue
                val url = folder.resolve(href) ?: continue
                if (url.encodedPath.trimEnd('/') == folderPath) continue
                if (response.getElementsByTagNameNS("DAV:", "collection").length > 0) continue
                val name = url.pathSegments.lastOrNull { it.isNotEmpty() } ?: continue
                val size = response.firstText("getcontentlength")?.trim()?.toLongOrNull() ?: 0L
                val modified = response.firstText("getlastmodified")?.let {
                    runCatching { ZonedDateTime.parse(it.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
                        .getOrNull()
                } ?: 0L
                if (name.startsWith(".tmp-") || name.startsWith(".NiffMusic-probe")) continue
                out += RemoteFile(name, size, modified)
            }
            return out
        }

        private fun Element.firstText(local: String): String? =
            getElementsByTagNameNS("DAV:", local).takeIf { it.length > 0 }?.item(0)?.textContent
    }
}
