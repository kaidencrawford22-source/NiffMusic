package com.music.bitchord.data.sync

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** Drive's REST answers, as far as the store uses them, in memory. */
class GoogleDriveRemoteStoreTest {

    private lateinit var server: MockWebServer
    private data class F(val id: String, val name: String, var bytes: ByteArray, val modified: String)
    private val files = mutableListOf<F>()
    private var nextId = 1
    private val seen = mutableListOf<RecordedRequest>()
    private var validToken = "t1"
    private var quotaFull = false

    @Before
    fun start() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request
                if (request.getHeader("Authorization") != "Bearer $validToken") return MockResponse().setResponseCode(401)
                val url = request.requestUrl!!
                val path = url.encodedPath
                return when {
                    request.method == "GET" && path == "/drive/v3/files" -> {
                        assertEquals("appDataFolder", url.queryParameter("spaces"))
                        MockResponse().setBody(
                            """{"files":[${files.joinToString(",") { """{"id":"${it.id}","name":"${it.name}","size":"${it.bytes.size}","modifiedTime":"${it.modified}"}""" }}]}""",
                        )
                    }
                    request.method == "GET" && path.startsWith("/drive/v3/files/") -> {
                        val id = path.removePrefix("/drive/v3/files/")
                        files.firstOrNull { it.id == id }?.let { MockResponse().setBody(okio.Buffer().write(it.bytes)) }
                            ?: MockResponse().setResponseCode(404)
                    }
                    request.method == "POST" && path == "/upload/drive/v3/files" -> {
                        if (quotaFull) return MockResponse().setResponseCode(403).setBody("""{"error":{"errors":[{"reason":"storageQuotaExceeded"}]}}""")
                        assertEquals("multipart", url.queryParameter("uploadType"))
                        val body = request.body.readString(Charsets.ISO_8859_1)
                        assertTrue(body.contains("\"parents\":[\"appDataFolder\"]"))
                        val name = Regex("\"name\":\"([^\"]+)\"").find(body)!!.groupValues[1]
                        val boundary = request.getHeader("Content-Type")!!.substringAfter("boundary=")
                        val content = body.split("--$boundary")[2].substringAfter("\r\n\r\n").removeSuffix("\r\n")
                        val f = F("id${nextId++}", name, content.toByteArray(Charsets.ISO_8859_1), "2026-12-04T10:00:0${nextId % 10}Z")
                        files += f
                        MockResponse().setBody("""{"id":"${f.id}","name":"$name"}""")
                    }
                    request.method == "PATCH" && path.startsWith("/upload/drive/v3/files/") -> {
                        val id = path.removePrefix("/upload/drive/v3/files/")
                        files.first { it.id == id }.bytes = request.body.readByteArray()
                        MockResponse().setBody("""{"id":"$id"}""")
                    }
                    request.method == "DELETE" -> {
                        files.removeAll { it.id == path.removePrefix("/drive/v3/files/") }
                        MockResponse().setResponseCode(204)
                    }
                    path == "/drive/v3/about" -> MockResponse().setBody("""{"user":{"emailAddress":"me@example.com","displayName":"Me"}}""")
                    else -> MockResponse().setResponseCode(400)
                }
            }
        }
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    private val tokens = object : DriveTokenSource {
        var handed = 0
        var invalidated = mutableListOf<String>()
        override suspend fun token(): String = if (handed++ == 0) "stale" else validToken
        override suspend fun invalidate(token: String) {
            invalidated += token
        }
    }

    private fun store() = GoogleDriveRemoteStore(tokens, OkHttpClient(), server.url("/"))

    @Test
    fun createReplaceReadAndDeleteInTheAppDataFolder() = runBlocking {
        val s = store()
        s.write("device-a.json.gz", "one".encodeToByteArray())
        assertEquals(listOf("stale"), tokens.invalidated) // a refused token is dropped and a fresh one asked for
        s.write("device-a.json.gz", "two".encodeToByteArray())
        assertEquals(1, files.size)
        assertTrue(seen.any { it.method == "PATCH" })
        assertArrayEquals("two".encodeToByteArray(), s.read("device-a.json.gz"))
        assertEquals(listOf("device-a.json.gz"), s.list().map { it.name })
        s.delete("device-a.json.gz")
        assertTrue(files.isEmpty())
        assertEquals("me@example.com", s.about()?.user?.emailAddress)
    }

    @Test
    fun twinsByNameKeepTheNewest() = runBlocking {
        validToken = "stale"
        files += F("old", "x.json.gz", "old".encodeToByteArray(), "2026-01-01T00:00:00Z")
        files += F("new", "x.json.gz", "new".encodeToByteArray(), "2026-06-01T00:00:00Z")
        val s = store()
        assertEquals(1, s.list().size)
        assertEquals(listOf("new"), files.map { it.id })
        assertArrayEquals("new".encodeToByteArray(), s.read("x.json.gz"))
    }

    @Test
    fun aFullDriveSaysSo() = runBlocking {
        validToken = "stale"
        quotaFull = true
        try {
            store().write("y.json.gz", byteArrayOf(1))
            fail()
        } catch (e: RemoteStoreException) {
            assertEquals(RemoteStoreException.Kind.NO_SPACE, e.kind)
        }
    }

    @Test
    fun aTokenThatKeepsFailingMeansSignInAgain() = runBlocking {
        val refused = object : DriveTokenSource {
            override suspend fun token() = "refused"
        }
        try {
            GoogleDriveRemoteStore(refused, OkHttpClient(), server.url("/")).list()
            fail()
        } catch (e: RemoteStoreException) {
            assertEquals(RemoteStoreException.Kind.NEEDS_SIGN_IN, e.kind)
        }
    }

    @Test
    fun theSyncEngineRunsOverIt() = runBlocking {
        validToken = "stale"
        val time = longArrayOf(9_000)
        val a = FakeDevice("00000001-aaaa-bbbb-cccc-000000000001", "A") { ++time[0] }
        val b = FakeDevice("00000002-aaaa-bbbb-cccc-000000000002", "B") { ++time[0] }
        a.play("2026-11", 2_500)
        a.set(SyncPolicy.SETTINGS_FILE, "custom_speed_dial_pins", """[{"id":"VL1"},{"id":"VL2"}]""")
        SyncEngine(store(), a).sync(SyncOptions())
        val names = files.map { it.name }
        assertEquals(names.toString(), 2, names.size)
        files.forEach { f -> runCatching { SyncFiles.gunzip(f.bytes) }.onFailure { fail("${f.name} does not unpack: $it (${f.bytes.size} bytes)") } }
        SyncEngine(store(), b).sync(SyncOptions(), FirstSync.FROM_CLOUD)
        assertEquals(2_500L, b.totalMs())
        assertEquals("""[{"id":"VL1"},{"id":"VL2"}]""", b.get(SyncPolicy.SETTINGS_FILE, "custom_speed_dial_pins"))
    }
}
