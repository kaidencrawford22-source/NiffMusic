package com.music.bitchord.data.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Where a Google access token comes from. The app asks Google Play services
 * for one before each sync (silent once access was given); the tests hand
 * out a fixed string, so they need no Google code.
 */
interface DriveTokenSource {
    /** A token for the drive.appdata scope; throws [RemoteStoreException] when there is none. */
    suspend fun token(): String

    /** Drops [token] from any cache after Drive refused it, so the next [token] is fresh. */
    suspend fun invalidate(token: String) {}
}

/**
 * Cloud Sync in Google Drive's hidden app data folder (`appDataFolder`): only
 * the drive.appdata scope, so NiffMusic can see its own files there and nothing
 * else in the user's Drive, and the user does not see them as clutter.
 *
 * Drive REST v3 over OkHttp. Names are unique by NiffMusic's own rule: the id is
 * looked up by name, and when two files share a name the newest is kept and
 * the others deleted.
 */
class GoogleDriveRemoteStore(
    private val tokens: DriveTokenSource,
    baseClient: OkHttpClient,
    private val api: HttpUrl = "https://www.googleapis.com/".toHttpUrl(),
) : RemoteStore {

    private val client = baseClient.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    private var token: String? = null

    /** Name to id, from the last listing. */
    private val ids = HashMap<String, String>()
    private var listed = false

    @Serializable
    private data class DriveFile(val id: String, val name: String, val size: String? = null, val modifiedTime: String? = null)

    @Serializable
    private data class FileList(val files: List<DriveFile> = emptyList(), val nextPageToken: String? = null)

    @Serializable
    data class About(val user: User? = null) {
        @Serializable
        data class User(val emailAddress: String? = null, val displayName: String? = null)
    }

    /** Runs a request with a token; one fresh token and one retry when Drive says it expired. */
    private suspend fun send(build: (Request.Builder) -> Request.Builder): Response {
        repeat(2) { attempt ->
            val current = token ?: tokens.token().also { token = it }
            val response = try {
                withContext(Dispatchers.IO) {
                    client.newCall(build(Request.Builder()).header("Authorization", "Bearer $current").build()).execute()
                }
            } catch (e: IOException) {
                throw WebDavRemoteStore.mapIo(e)
            }
            if (response.code != 401 || attempt == 1) return response
            response.close()
            tokens.invalidate(current)
            token = null
        }
        error("unreachable")
    }

    private fun check(response: Response, doing: String) {
        if (response.isSuccessful) return
        val body = runCatching { response.peekBody(4096).string() }.getOrDefault("")
        // Only the code and Google's reasons go to the log, never the body or the token.
        com.music.bitchord.data.TrackLog.i(
            GoogleDriveAuth.TAG,
            "Drive could not $doing: HTTP ${response.code}, reasons ${GoogleSignInErrors.reasons(body).ifEmpty { listOf("none") }.joinToString()}",
        )
        throw GoogleSignInErrors.driveError(response.code, body) ?: when (response.code) {
            404 -> RemoteStoreException(RemoteStoreException.Kind.NOT_FOUND, "Not found in Google Drive", code = 404)
            else -> RemoteStoreException(
                RemoteStoreException.Kind.OTHER,
                "Google Drive could not $doing (${response.code})",
                code = response.code,
            )
        }
    }

    private fun files(): HttpUrl.Builder = api.newBuilder().addPathSegments("drive/v3/files")

    override suspend fun list(): List<RemoteFile> {
        val all = mutableListOf<DriveFile>()
        var page: String? = null
        do {
            val url = files()
                .addQueryParameter("spaces", "appDataFolder")
                .addQueryParameter("fields", "nextPageToken,files(id,name,size,modifiedTime)")
                .addQueryParameter("pageSize", "1000")
                .apply { page?.let { addQueryParameter("pageToken", it) } }
                .build()
            val listing = send { it.url(url).get() }.use { response ->
                check(response, "list NiffMusic's files")
                json.decodeFromString(FileList.serializer(), response.body!!.string())
            }
            all += listing.files
            page = listing.nextPageToken
        } while (page != null)

        // One file per name: the newest stays, older twins go.
        ids.clear()
        val out = mutableListOf<RemoteFile>()
        all.groupBy { it.name }.forEach { (name, twins) ->
            val sorted = twins.sortedByDescending { modified(it) }
            ids[name] = sorted.first().id
            sorted.drop(1).forEach { twin -> runCatching { deleteId(twin.id) } }
            out += RemoteFile(name, sorted.first().size?.toLongOrNull() ?: 0L, modified(sorted.first()))
        }
        listed = true
        return out
    }

    private fun modified(file: DriveFile): Long =
        file.modifiedTime?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L

    private suspend fun idOf(name: String): String? {
        if (!listed || name !in ids) list()
        return ids[name]
    }

    override suspend fun read(name: String): ByteArray {
        val id = idOf(name) ?: throw RemoteStoreException(RemoteStoreException.Kind.NOT_FOUND, "$name is not in Google Drive")
        return send { it.url(files().addPathSegment(id).addQueryParameter("alt", "media").build()).get() }.use { response ->
            check(response, "read $name")
            response.body!!.bytes()
        }
    }

    override suspend fun write(name: String, bytes: ByteArray) {
        val existing = idOf(name)
        val upload = api.newBuilder().addPathSegments("upload/drive/v3/files")
        if (existing != null) {
            // files.update with new content.
            val url = upload.addPathSegment(existing).addQueryParameter("uploadType", "media").build()
            send { it.url(url).patch(bytes.toRequestBody(OCTET)) }.use { check(it, "update $name") }
            return
        }
        val metadata = buildJsonObject {
            put("name", name)
            put("parents", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("appDataFolder")) })
        }.toString()
        val body = MultipartBody.Builder().setType("multipart/related".toMediaType())
            .addPart(metadata.toRequestBody(JSON))
            .addPart(bytes.toRequestBody(OCTET))
            .build()
        val url = upload.addQueryParameter("uploadType", "multipart").addQueryParameter("fields", "id,name").build()
        val created = send { it.url(url).post(body) }.use { response ->
            check(response, "upload $name")
            json.decodeFromString(DriveFile.serializer(), response.body!!.string())
        }
        ids[name] = created.id
    }

    override suspend fun delete(name: String) {
        val id = idOf(name) ?: return
        deleteId(id)
        ids.remove(name)
    }

    private suspend fun deleteId(id: String) {
        send { it.url(files().addPathSegment(id).build()).delete() }.use { response ->
            if (response.code != 404) check(response, "delete a file")
        }
    }

    /** The signed-in account, where this scope may read it; null when it may not. */
    suspend fun about(): About? = runCatching {
        val url = api.newBuilder().addPathSegments("drive/v3/about")
            .addQueryParameter("fields", "user(emailAddress,displayName),storageQuota").build()
        send { it.url(url).get() }.use { response ->
            if (!response.isSuccessful) return@use null
            json.decodeFromString(About.serializer(), response.body!!.string())
        }
    }.getOrNull()

    /** Deletes every file NiffMusic has in its Drive folder. */
    suspend fun deleteEverything() {
        list()
        ids.values.toList().forEach { deleteId(it) }
        ids.clear()
    }

    companion object {
        const val SCOPE = "https://www.googleapis.com/auth/drive.appdata"
        private val OCTET = "application/octet-stream".toMediaType()
        private val JSON = "application/json; charset=UTF-8".toMediaType()
    }
}
