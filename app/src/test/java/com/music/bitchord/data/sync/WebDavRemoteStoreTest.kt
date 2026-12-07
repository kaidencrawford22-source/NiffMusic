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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/** A small WebDAV server in memory, enough for what the store asks of one. */
class WebDavRemoteStoreTest {

    private lateinit var server: MockWebServer
    private val files = ConcurrentHashMap<String, ByteArray>()
    private var dialExists = false
    private var allowMove = true
    private var requireAuth = "Basic dXNlcjpwYXNz" // user:pass
    private var answerFor: ((RecordedRequest) -> MockResponse?)? = null
    private val methods = mutableListOf<String>()

    @Before
    fun start() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                methods += "${request.method} ${request.path}"
                answerFor?.invoke(request)?.let { return it }
                if (request.getHeader("Authorization") != requireAuth) return MockResponse().setResponseCode(401)
                val path = request.path!!
                return when (request.method) {
                    "PROPFIND" -> when {
                        path == "/dav/NiffMusic/" && !dialExists -> MockResponse().setResponseCode(404)
                        path == "/dav/NiffMusic/" && request.getHeader("Depth") == "0" -> MockResponse().setResponseCode(207).setBody(multistatus(emptyMap()))
                        path == "/dav/NiffMusic/" -> MockResponse().setResponseCode(207).setBody(multistatus(files))
                        else -> MockResponse().setResponseCode(404)
                    }
                    "MKCOL" -> {
                        dialExists = true
                        MockResponse().setResponseCode(201)
                    }
                    "PUT" -> {
                        files[path.removePrefix("/dav/NiffMusic/")] = request.body.readByteArray()
                        MockResponse().setResponseCode(201)
                    }
                    "MOVE" -> if (!allowMove) {
                        MockResponse().setResponseCode(405)
                    } else {
                        val from = path.removePrefix("/dav/NiffMusic/")
                        val to = request.getHeader("Destination")!!.substringAfter("/dav/NiffMusic/")
                        files[to] = files.remove(from)!!
                        MockResponse().setResponseCode(201)
                    }
                    "GET" -> files[path.removePrefix("/dav/NiffMusic/")]?.let { MockResponse().setBody(okio.Buffer().write(it)) }
                        ?: MockResponse().setResponseCode(404)
                    "DELETE" -> {
                        files.remove(path.removePrefix("/dav/NiffMusic/"))
                        MockResponse().setResponseCode(204)
                    }
                    else -> MockResponse().setResponseCode(405)
                }
            }
        }
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    private fun multistatus(entries: Map<String, ByteArray>): String = buildString {
        append("""<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">""")
        append("""<d:response><d:href>/dav/NiffMusic/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>""")
        entries.forEach { (name, bytes) ->
            append("""<d:response><d:href>/dav/NiffMusic/$name</d:href><d:propstat><d:prop><d:resourcetype/>""")
            append("""<d:getcontentlength>${bytes.size}</d:getcontentlength>""")
            append("""<d:getlastmodified>Fri, 04 Dec 2026 10:00:00 GMT</d:getlastmodified></d:prop></d:propstat></d:response>""")
        }
        append("</d:multistatus>")
    }

    private fun store(user: String = "user", pass: String = "pass") =
        WebDavRemoteStore(server.url("/dav").toString(), user, pass, OkHttpClient())

    @Test
    fun connectMakesTheFolderAndCleansUpItsProbe() = runBlocking {
        store().connect()
        assertTrue(dialExists)
        assertTrue(methods.any { it.startsWith("MKCOL /dav/NiffMusic/") })
        assertTrue(files.isEmpty())
    }

    @Test
    fun writeListReadDeleteRoundTrip() = runBlocking {
        val s = store()
        val bytes = "hello".encodeToByteArray()
        s.write("device-abc.json.gz", bytes)
        assertTrue(methods.any { it.startsWith("MOVE /dav/NiffMusic/.tmp-") })
        val listed = s.list()
        assertEquals(listOf("device-abc.json.gz"), listed.map { it.name })
        assertEquals(5L, listed.single().size)
        assertTrue(listed.single().modifiedAt > 0)
        assertArrayEquals(bytes, s.read("device-abc.json.gz"))
        s.delete("device-abc.json.gz")
        assertTrue(s.list().isEmpty())
        s.delete("device-abc.json.gz") // a 404 is fine
    }

    @Test
    fun aServerWithoutMoveGetsAPlainPut() = runBlocking {
        allowMove = false
        val s = store()
        s.write("a.json.gz", byteArrayOf(1))
        s.write("b.json.gz", byteArrayOf(2))
        assertEquals(setOf("a.json.gz", "b.json.gz"), files.keys)
        assertEquals(1, methods.count { it.startsWith("MOVE") })
    }

    @Test
    fun theSyncEngineRunsOverIt() = runBlocking {
        val time = longArrayOf(5_000)
        val a = FakeDevice("00000001-aaaa-bbbb-cccc-000000000001", "A") { ++time[0] }
        val b = FakeDevice("00000002-aaaa-bbbb-cccc-000000000002", "B") { ++time[0] }
        a.play("2026-11", 1_000)
        a.set(SyncPolicy.SETTINGS_FILE, "theme_mode", "DARK")
        SyncEngine(store(), a).sync(SyncOptions())
        SyncEngine(store(), b).sync(SyncOptions(), FirstSync.FROM_CLOUD)
        assertEquals(1_000L, b.totalMs())
        assertEquals("DARK", b.get(SyncPolicy.SETTINGS_FILE, "theme_mode"))
    }

    @Test
    fun errorsSayWhatIsWrong() = runBlocking {
        expect(RemoteStoreException.Kind.NEEDS_SIGN_IN) { store(pass = "wrong").list() }
        answerFor = { MockResponse().setResponseCode(507) }
        expect(RemoteStoreException.Kind.NO_SPACE) { store().write("x.json.gz", byteArrayOf(1)) }
        answerFor = { MockResponse().setResponseCode(405) }
        expect(RemoteStoreException.Kind.NOT_FOUND) { store().list() }
        answerFor = null
        val dead = WebDavRemoteStore("https://nothing.invalid/dav", "u", "p", OkHttpClient())
        expect(RemoteStoreException.Kind.NETWORK) { dead.list() }
    }

    @Test
    fun redirectsStayOnTheSameServer() = runBlocking {
        answerFor = { request ->
            if (request.path == "/dav/NiffMusic/") MockResponse().setResponseCode(302).setHeader("Location", "https://elsewhere.example/dav/NiffMusic/") else null
        }
        try {
            store().list()
            fail("followed a redirect to another host")
        } catch (e: RemoteStoreException) {
            assertTrue(e.message!!.contains("elsewhere.example"))
        }
        // Same server, other path: followed, with the password.
        answerFor = { request ->
            if (request.path == "/old/NiffMusic/") MockResponse().setResponseCode(301).setHeader("Location", "/dav/NiffMusic/") else null
        }
        dialExists = true
        val moved = WebDavRemoteStore(server.url("/old").toString(), "user", "pass", OkHttpClient())
        assertTrue(moved.list().isEmpty())
    }

    @Test
    fun addressesAreNormalised() {
        assertEquals("https://cloud.example.com/remote.php/dav/files/me/", WebDavRemoteStore.normalize("cloud.example.com/remote.php/dav/files/me")!!.toString())
        assertTrue(WebDavRemoteStore.isPlainHttp("http://nas.local:5005"))
        assertFalse(WebDavRemoteStore.isPlainHttp("webdav.pcloud.com"))
        assertNull(WebDavRemoteStore.normalize("  "))
    }

    private suspend fun expect(kind: RemoteStoreException.Kind, block: suspend () -> Unit) {
        try {
            block()
            fail("expected $kind")
        } catch (e: RemoteStoreException) {
            assertEquals(e.message, kind, e.kind)
        }
    }
}
