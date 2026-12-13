package cn.edu.xmu.plus.network

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class HomeworkUploadTest {

    @Test
    fun `resolveUploadStrategy dispatches all TronClass storage modes accurately`() {
        assertEquals(
            UploadTargetStrategy.CC_VIDEO,
            resolveUploadStrategy(
                isCcVideo = true,
                storageType = "S3",
                transcoder = "WRPC",
                uploadUrl = "https://lnt.xmu.edu.cn/api/uploads/1",
            ),
        )
        assertEquals(
            UploadTargetStrategy.S3_WRPC,
            resolveUploadStrategy(
                isCcVideo = false,
                storageType = "S3",
                transcoder = "WRPC",
                uploadUrl = "https://oss.example.com/put",
            ),
        )
        assertEquals(
            UploadTargetStrategy.QINIU,
            resolveUploadStrategy(
                isCcVideo = false,
                storageType = "QINIU",
                transcoder = "",
                uploadUrl = "https://upload.qiniup.com",
            ),
        )
        assertEquals(
            UploadTargetStrategy.DIRECT_MULTIPART,
            resolveUploadStrategy(
                isCcVideo = false,
                storageType = "LOCAL",
                transcoder = "",
                uploadUrl = "https://lnt.xmu.edu.cn/api/uploads/1/blob",
            ),
        )
    }

    @Test
    fun `uploadHomeworkFile sends files over 4MB in a single complete multipart POST without Content-Range truncation`() {
        val payloadSize = 5 * 1024 * 1024 + 321
        val expectedBytes = createSyntheticMp4Bytes(payloadSize)
        val tempVideo = File.createTempFile("xmu_upload_test_", ".mp4").apply {
            writeBytes(expectedBytes)
            deleteOnExit()
        }

        val directPostCount = AtomicInteger(0)
        val contentRangeSeen = AtomicReference<String?>(null)
        val uploadedNotifyCount = AtomicInteger(0)
        val videoMetaPosted = AtomicBoolean(false)
        val receivedFileBytes = AtomicReference<ByteArray?>(null)

        MiniHttpServer { req ->
            when {
                req.path == "/api/uploads" && req.method == "POST" -> {
                    val json = """{"id":99123,"key":"vid_k","storage_type":"LOCAL","transcoder":"","upload_url":"/direct-upload"}"""
                    MiniHttpResponse(200, json.toByteArray(Charsets.UTF_8), "application/json")
                }
                req.path == "/api/uploads/99123/uploaded" -> {
                    uploadedNotifyCount.incrementAndGet()
                    MiniHttpResponse(200, ByteArray(0))
                }
                req.path == "/api/uploads/99123/videos" && req.method == "POST" -> {
                    val metaBody = req.body.toString(Charsets.UTF_8)
                    videoMetaPosted.set(metaBody.contains("ORIGINAL") && metaBody.contains("1920"))
                    MiniHttpResponse(200, """{"ok":true}""".toByteArray(Charsets.UTF_8))
                }
                req.path == "/direct-upload" -> {
                    directPostCount.incrementAndGet()
                    contentRangeSeen.set(req.headers["content-range"])
                    val contentType = req.headers["content-type"].orEmpty()
                    receivedFileBytes.set(extractMultipartFileBytes(req.body, contentType))
                    MiniHttpResponse(200, """{"status":"ok"}""".toByteArray(Charsets.UTF_8))
                }
                else -> MiniHttpResponse(404, ByteArray(0))
            }
        }.use { server ->
            val api = TronClassApi(
                baseUrl = "http://127.0.0.1:${server.port}",
                apiClient = OkHttpClient(),
            )
            val result = runBlocking {
                api.uploadHomeworkFile(
                    fileName = "lecture_clip.mp4",
                    mimeType = "video/mp4",
                    file = tempVideo,
                    videoMetadata = VideoUploadMetadata(durationSeconds = 12.5, width = 1920, height = 1080),
                )
            }

            assertTrue("Expected upload success: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(99123L, result.getOrThrow().id)
            assertEquals(payloadSize.toLong(), result.getOrThrow().sizeBytes)
            assertEquals(1, directPostCount.get())
            assertNull(contentRangeSeen.get())
            assertEquals(0, uploadedNotifyCount.get())
            assertTrue(videoMetaPosted.get())
            val actualBytes = receivedFileBytes.get()
            assertEquals(expectedBytes.size, actualBytes?.size)
            assertArrayEquals(expectedBytes, actualBytes)
        }
        tempVideo.delete()
    }

    @Test
    fun `uploadHomeworkFile uses clean S3 PUT without auth headers and falls back to internal callback`() {
        val payloadSize = 5 * 1024 * 1024 + 77
        val expectedBytes = createSyntheticMp4Bytes(payloadSize)
        val tempVideo = File.createTempFile("xmu_s3_test_", ".mp4").apply {
            writeBytes(expectedBytes)
            deleteOnExit()
        }

        val leakedHeader = AtomicBoolean(false)
        val receivedPutBytes = AtomicReference<ByteArray?>(null)
        val primaryCallbackHit = AtomicBoolean(false)
        val internalCallbackHit = AtomicBoolean(false)

        MiniHttpServer { req ->
            if (req.path == "/s3-presigned" && req.method == "PUT") {
                if (req.headers.containsKey("cookie") ||
                    req.headers.containsKey("x-session-id") ||
                    req.headers.containsKey("x-requested-with")
                ) {
                    leakedHeader.set(true)
                }
                receivedPutBytes.set(req.body)
                MiniHttpResponse(200, ByteArray(0))
            } else {
                MiniHttpResponse(404, ByteArray(0))
            }
        }.use { storageServer ->
            MiniHttpServer { req ->
                when (req.path) {
                    "/api/uploads" -> {
                        val putUrl = "http://127.0.0.1:${storageServer.port}/s3-presigned"
                        val json = """{"id":8811,"key":"s3_k","storage_type":"S3","transcoder":"WRPC","upload_url":"$putUrl"}"""
                        MiniHttpResponse(200, json.toByteArray(Charsets.UTF_8), "application/json")
                    }
                    "/api/uploads/8811/callback" -> {
                        primaryCallbackHit.set(true)
                        MiniHttpResponse(404, ByteArray(0))
                    }
                    "/internal-api/upload/callback/8811" -> {
                        val body = req.body.toString(Charsets.UTF_8)
                        internalCallbackHit.set(body.contains("8811"))
                        MiniHttpResponse(200, """{"ok":true}""".toByteArray(Charsets.UTF_8))
                    }
                    else -> MiniHttpResponse(404, ByteArray(0))
                }
            }.use { lmsServer ->
                val authSimClient = OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val req = chain.request().newBuilder()
                            .header("Cookie", "session=SECRET")
                            .header("x-session-id", "SECRET")
                            .header("X-Requested-With", "XMLHttpRequest")
                            .build()
                        chain.proceed(req)
                    }
                    .build()

                val api = TronClassApi(
                    baseUrl = "http://127.0.0.1:${lmsServer.port}",
                    apiClient = authSimClient,
                )
                val result = runBlocking {
                    api.uploadHomeworkFile(
                        fileName = "s3_video.mp4",
                        mimeType = "video/mp4",
                        file = tempVideo,
                    )
                }

                assertTrue("Expected S3 upload success: ${result.exceptionOrNull()}", result.isSuccess)
                assertFalse("Auth headers must not be sent to external S3 URL", leakedHeader.get())
                assertTrue(primaryCallbackHit.get())
                assertTrue(internalCallbackHit.get())
                assertArrayEquals(expectedBytes, receivedPutBytes.get())
            }
        }
        tempVideo.delete()
    }

    @Test
    fun `downloadUrlToFile fails instead of keeping a truncated file when stream ends early`() {
        val destFile = File.createTempFile("xmu_dl_test_", ".mp4").apply { delete() }
        MiniHttpServer { req ->
            if (req.path == "/truncated.mp4") {
                MiniHttpResponse(
                    code = 200,
                    body = ByteArray(1024) { 0x42 },
                    contentType = "video/mp4",
                    declaredContentLength = 10_000L,
                )
            } else {
                MiniHttpResponse(404, ByteArray(0))
            }
        }.use { server ->
            val api = TronClassApi(
                baseUrl = "http://127.0.0.1:${server.port}",
                apiClient = OkHttpClient(),
            )
            val result = runBlocking {
                api.downloadUrlToFile("http://127.0.0.1:${server.port}/truncated.mp4", destFile)
            }

            assertTrue("Expected truncated download to fail", result.isFailure)
            assertFalse("Truncated destination file must not remain on disk", destFile.exists())
        }
        destFile.delete()
    }

    private fun createSyntheticMp4Bytes(size: Int): ByteArray {
        val bytes = ByteArray(size) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val header = byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70, 0x6D, 0x70, 0x34, 0x32)
        header.copyInto(bytes, 0)
        return bytes
    }

    private fun extractMultipartFileBytes(rawBody: ByteArray, contentType: String): ByteArray {
        val boundary = Regex("boundary=([^;\\s]+)").find(contentType)?.groupValues?.get(1)
            ?: error("Missing boundary in $contentType")
        val headerEndMarker = "\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        val startIdx = indexOfBytes(rawBody, headerEndMarker, 0)
        require(startIdx >= 0) { "Multipart header delimiter not found" }
        val dataStart = startIdx + headerEndMarker.size

        val tailMarker = "\r\n--$boundary".toByteArray(Charsets.ISO_8859_1)
        val dataEnd = indexOfBytes(rawBody, tailMarker, dataStart)
        require(dataEnd >= dataStart) { "Multipart closing boundary not found" }

        val out = ByteArrayOutputStream(dataEnd - dataStart)
        out.write(rawBody, dataStart, dataEnd - dataStart)
        return out.toByteArray()
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, fromIndex: Int): Int {
        outer@ for (i in fromIndex..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private data class MiniHttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private data class MiniHttpResponse(
        val code: Int,
        val body: ByteArray,
        val contentType: String = "application/json",
        val declaredContentLength: Long = body.size.toLong(),
    )

    private class MiniHttpServer(
        private val handler: (MiniHttpRequest) -> MiniHttpResponse,
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int = serverSocket.localPort
        @Volatile
        private var closed = false

        init {
            thread(isDaemon = true, name = "mini-http-$port") {
                while (!closed) {
                    val socket = runCatching { serverSocket.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) {
                        handleSocket(socket)
                    }
                }
            }
        }

        private fun handleSocket(socket: Socket) {
            socket.use { sock ->
                val input = sock.getInputStream()
                val rawHeaders = readHeaderBlock(input) ?: return
                val lines = rawHeaders.split("\r\n")
                val reqParts = lines.firstOrNull()?.split(" ") ?: return
                if (reqParts.size < 2) return
                val method = reqParts[0].uppercase()
                val path = reqParts[1].substringBefore('?')
                val headers = LinkedHashMap<String, String>()
                lines.drop(1).forEach { line ->
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase()] =
                            line.substring(colon + 1).trim()
                    }
                }
                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                val body = if (contentLength > 0) readExact(input, contentLength) else ByteArray(0)
                val resp = handler(MiniHttpRequest(method, path, headers, body))

                val out = sock.getOutputStream()
                val headerText = buildString {
                    append("HTTP/1.1 ${resp.code} OK\r\n")
                    append("Content-Type: ${resp.contentType}\r\n")
                    append("Content-Length: ${resp.declaredContentLength}\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(headerText.toByteArray(Charsets.ISO_8859_1))
                if (resp.body.isNotEmpty()) {
                    out.write(resp.body)
                }
                out.flush()
            }
        }

        private fun readHeaderBlock(input: InputStream): String? {
            val buf = ByteArrayOutputStream()
            var state = 0
            while (true) {
                val b = input.read()
                if (b < 0) return if (buf.size() == 0) null else buf.toString(Charsets.ISO_8859_1.name())
                buf.write(b)
                state = when {
                    b == '\r'.code && (state == 0 || state == 2) -> state + 1
                    b == '\n'.code && (state == 1 || state == 3) -> state + 1
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (state == 4) break
            }
            return buf.toString(Charsets.ISO_8859_1.name()).removeSuffix("\r\n\r\n")
        }

        private fun readExact(input: InputStream, total: Int): ByteArray {
            val out = ByteArray(total)
            var offset = 0
            while (offset < total) {
                val read = input.read(out, offset, total - offset)
                if (read < 0) break
                offset += read
            }
            return if (offset == total) out else out.copyOf(offset)
        }

        override fun close() {
            closed = true
            runCatching { serverSocket.close() }
        }
    }
}
