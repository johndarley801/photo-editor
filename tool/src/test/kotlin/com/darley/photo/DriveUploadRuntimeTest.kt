package com.darley.photo

import okhttp3.OkHttpClient
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Release-dependency compatibility check, not a mocked-behavior test.
 *
 * The photostudio-tests module pins okhttp 4.12.0 on its unit-test classpath
 * so MockWebServer (compiled against okhttp 4 internals) can run there. This
 * module (the app itself) applies no such pin: its test runtime classpath
 * resolves the same okhttp version the release APK bundles - okhttp 5.x,
 * pulled in by the Light SDK's ktor-client-okhttp (see the CI step
 * "Show dependency versions (test and release classpaths)" for the exact
 * number per run). This test drives DriveUpload's entire okhttp surface -
 * OkHttpClient, FormBody POST, authorized GET with query parameters, JSON
 * POST, streaming MultipartBody, response code and body parsing - against
 * that resolved version through a real local HTTP server.
 *
 * The server is a raw java.net.ServerSocket (java.net is part of android.jar,
 * unlike com.sun.net.httpserver which android modules cannot compile against,
 * and MockWebServer is not on the Light SDK's allowed-dependency list for this
 * module). Every request here carries a Content-Length: FormBody always sets
 * one and MultipartBody's length is known because both parts are in-memory.
 *
 * What it still does not prove: Google's real OAuth device flow and Drive
 * endpoints (CI has no network egress and no paired account; the first real
 * pairing on device is the only E2E check), and LightOS runtime behavior.
 */
class DriveUploadRuntimeTest {

    private lateinit var server: ServerSocket
    private lateinit var client: OkHttpClient
    private lateinit var base: String
    private lateinit var thread: Thread

    @Volatile
    private var running = true

    private val captured = ConcurrentHashMap<String, ByteArray>()

    @BeforeTest
    fun setUp() {
        server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        base = "http://127.0.0.1:${server.localPort}"
        client = OkHttpClient()
        DriveUpload.tokenUrl = "$base/token"
        DriveUpload.filesUrl = "$base/files"
        DriveUpload.uploadUrl = "$base/upload"
        thread = Thread {
            while (running) {
                try {
                    handle(server.accept())
                } catch (e: Exception) {
                    if (running) throw e
                }
            }
        }
        thread.isDaemon = true
        thread.start()
    }

    @AfterTest
    fun tearDown() {
        DriveUpload.tokenUrl = "https://oauth2.googleapis.com/token"
        DriveUpload.filesUrl = "https://www.googleapis.com/drive/v3/files"
        DriveUpload.uploadUrl =
            "https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,name,size"
        running = false
        server.close()
    }

    private fun readLine(inp: java.io.InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val c = inp.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun handle(sock: Socket) {
        sock.soTimeout = 10000
        sock.use { s ->
            val inp = s.getInputStream()
            val requestLine = readLine(inp)
            val path = requestLine.split(' ').getOrElse(1) { "" }.substringBefore('?')
            var contentLength = 0
            while (true) {
                val line = readLine(inp)
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(':').trim().toInt()
                }
            }
            val body = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = inp.read(body, read, contentLength - read)
                if (n < 0) break
                read += n
            }
            val resp = when (path) {
                "/token" -> {
                    captured["token"] = body
                    """{"access_token":"rt-access","expires_in":3600}"""
                }
                "/files" -> """{"files":[{"id":"folder-42"}]}"""
                "/upload" -> {
                    captured["upload"] = body
                    """{"id":"runtime-file-99","name":"rt.jpg","size":"7"}"""
                }
                else -> null
            }
            write(s.getOutputStream(), if (resp == null) 404 else 200, resp ?: "{}")
        }
    }

    private fun write(out: OutputStream, code: Int, body: String) {
        val b = body.toByteArray(StandardCharsets.UTF_8)
        val head = "HTTP/1.1 $code OK\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${b.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(StandardCharsets.US_ASCII))
        out.write(b)
        out.flush()
    }

    @Test
    fun refreshFolderAndUploadRunOnResolvedOkhttp() {
        val tokens = DriveUpload.refreshAccessToken(client, "fake-refresh")
        assertEquals("rt-access", tokens.accessToken)

        val folderId = DriveUpload.findOrCreateFolder(client, tokens.accessToken)
        assertEquals("folder-42", folderId)

        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3)
        val fileId = DriveUpload.uploadJpeg(client, tokens.accessToken, folderId, "rt.jpg", jpeg)
        assertEquals("runtime-file-99", fileId)

        // The refresh POST carried the refresh-token grant form fields.
        val tokenBody = String(captured.getValue("token"), StandardCharsets.UTF_8)
        assertTrue(tokenBody.contains("grant_type=refresh_token"), tokenBody)
        assertTrue(tokenBody.contains("refresh_token=fake-refresh"), tokenBody)

        // The multipart upload carried both the metadata JSON and the JPEG bytes.
        // ISO_8859_1 keeps a 1:1 char-to-byte mapping so binary content survives the scan.
        val upText = String(captured.getValue("upload"), StandardCharsets.ISO_8859_1)
        assertTrue(upText.contains("\"name\":\"rt.jpg\""), upText.take(400))
        assertTrue(upText.contains("\"parents\":[\"folder-42\"]"), upText.take(400))
        val jpegText = String(jpeg, StandardCharsets.ISO_8859_1)
        assertTrue(upText.contains(jpegText), "jpeg bytes not found in multipart body")
    }
}
