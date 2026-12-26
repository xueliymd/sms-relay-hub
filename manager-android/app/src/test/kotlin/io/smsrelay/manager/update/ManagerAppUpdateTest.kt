package io.smsrelay.manager.update

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ManagerAppUpdateTest {
    private lateinit var server: MockWebServer
    private lateinit var tempDir: File
    private lateinit var client: ManagerAppUpdateClient

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
        tempDir = Files.createTempDirectory("manager-update-test").toFile()
        client = ManagerAppUpdateClient(OkHttpClient())
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    @Test
    fun parsesManagerLatestJsonAndResolvesRelativeDownloadUrl() {
        val baseUrl = server.url("/").toString()
        val sha256 = sha256Hex(byteArrayOf(1, 2, 3))
        val signerSha256 = "ab".repeat(32)
        server.enqueue(
            jsonResponse(
                """
                {
                  "update_available": true,
                  "release": {
                    "platform": "manager",
                    "channel": "stable",
                    "version_code": 17,
                    "version_name": "1.0.16",
                    "published_at": "2026-12-26T08:00:00Z",
                    "min_sdk": 26,
                    "mandatory": false,
                    "notes": "自更新测试",
                    "size_bytes": 3,
                    "sha256": "$sha256",
                    "signer_sha256": "$signerSha256",
                    "download_url": "/assets/releases/manager/17/Relay-Hub-Manager-1.0.16.apk"
                  }
                }
                """.trimIndent(),
            ),
        )

        val check = client.check(baseUrl, currentVersionCode = 16)
        val release = assertNotNull(check.release)
        val request = server.takeRequest()

        assertEquals("/api/v1/releases/manager/latest?channel=stable&current_version_code=16", request.path)
        assertEquals("GET", request.method)
        assertEquals(null, request.getHeader("X-Admin-Token"))
        assertTrue(check.updateAvailable)
        assertEquals(17L, release.versionCode)
        assertEquals("1.0.16", release.versionName)
        assertEquals(3L, release.sizeBytes)
        assertEquals(sha256, release.sha256)
        assertEquals(signerSha256, release.signerSha256)
        assertEquals(26, release.minSdk)
        assertEquals(
            "${baseUrl}assets/releases/manager/17/Relay-Hub-Manager-1.0.16.apk",
            ManagerUpdatePolicy.resolveDownloadUrl(baseUrl, release.downloadUrl),
        )

        server.enqueue(
            jsonResponse(
                """
                {
                  "updateAvailable": true,
                  "release": {
                    "platform": "manager",
                    "versionCode": 18,
                    "versionName": "1.0.17",
                    "sizeBytes": 0,
                    "sha256": "${sha256.uppercase()}",
                    "signerSha256": "$signerSha256",
                    "downloadUrl": "assets/releases/manager/18/manager.apk"
                  }
                }
                """.trimIndent(),
            ),
        )
        val camelCase = client.check(baseUrl, currentVersionCode = 17).release!!
        assertEquals(18L, camelCase.versionCode)
        assertEquals("1.0.17", camelCase.versionName)
        assertEquals(0L, camelCase.sizeBytes)
        assertEquals(
            "${baseUrl}assets/releases/manager/18/manager.apk",
            ManagerUpdatePolicy.resolveDownloadUrl(baseUrl, camelCase.downloadUrl),
        )

        server.enqueue(
            jsonResponse(
                """
                {
                  "update_available": false,
                  "release": {
                    "platform": "manager",
                    "version_code": 16,
                    "version_name": "1.0.15",
                    "size_bytes": 100,
                    "sha256": "$sha256",
                    "signer_sha256": null,
                    "download_url": "/assets/releases/manager/16/manager.apk"
                  }
                }
                """.trimIndent(),
            ),
        )
        val latest = client.check(baseUrl, currentVersionCode = 16)
        assertFalse(latest.updateAvailable)
        assertEquals("1.0.15", latest.release?.versionName)
        assertNull(latest.release?.signerSha256)
    }

    @Test
    fun streamsDownloadWithCorrectSha256SizeAndReusesVerifiedFile() {
        val baseUrl = server.url("/").toString()
        val payload = ByteArray(256 * 1024 + 37) { index -> (index % 251).toByte() }
        val sha256 = sha256Hex(payload)
        val release = ManagerAppRelease(
            versionCode = 17L,
            versionName = "1.0.16",
            sizeBytes = payload.size.toLong(),
            sha256 = sha256,
            signerSha256 = null,
            downloadUrl = "/assets/releases/manager/17/manager.apk",
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(payload)))

        val progress = mutableListOf<Pair<Long, Long>>()
        val downloaded = client.download(baseUrl, release, tempDir) { copied, total ->
            progress.add(copied to total)
        }

        assertEquals(File(tempDir, "manager-17.apk").canonicalFile, downloaded.canonicalFile)
        assertTrue(downloaded.isFile)
        assertEquals(payload.size.toLong(), downloaded.length())
        assertEquals(sha256, sha256Hex(downloaded.readBytes()))
        assertFalse(File(tempDir, "manager-17.apk.part").exists())
        assertEquals(payload.size.toLong() to payload.size.toLong(), progress.last())
        assertEquals("/assets/releases/manager/17/manager.apk", server.takeRequest().path)

        val reused = client.download(baseUrl, release, tempDir)
        assertEquals(downloaded.canonicalFile, reused.canonicalFile)
        assertEquals(1, server.requestCount)

        downloaded.writeBytes(byteArrayOf(9, 9, 9))
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(payload)))
        val redownloaded = client.download(baseUrl, release, tempDir)
        assertEquals(sha256, sha256Hex(redownloaded.readBytes()))
        assertEquals(2, server.requestCount)
        assertEquals("/assets/releases/manager/17/manager.apk", server.takeRequest().path)
    }

    @Test
    fun sha256MismatchThrowsAndLeavesNoFinalOrPartFile() {
        val baseUrl = server.url("/").toString()
        val payload = "corrupted-apk-bytes".toByteArray()
        val release = ManagerAppRelease(
            versionCode = 18L,
            versionName = "1.0.17",
            sizeBytes = payload.size.toLong(),
            sha256 = sha256Hex("expected-apk-bytes".toByteArray()),
            signerSha256 = null,
            downloadUrl = "/assets/releases/manager/18/manager.apk",
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(payload)))

        val error = assertFailsWith<ManagerUpdateException> {
            client.download(baseUrl, release, tempDir)
        }

        assertTrue(error.message.orEmpty().contains("SHA-256"))
        assertFalse(File(tempDir, "manager-18.apk").exists())
        assertFalse(File(tempDir, "manager-18.apk.part").exists())
    }

    @Test
    fun http404And500ProduceReadableErrors() {
        val baseUrl = server.url("/").toString()
        val release = ManagerAppRelease(
            versionCode = 19L,
            versionName = "1.0.18",
            sizeBytes = 10L,
            sha256 = sha256Hex("0123456789".toByteArray()),
            signerSha256 = null,
            downloadUrl = "/assets/releases/manager/19/manager.apk",
        )

        server.enqueue(MockResponse().setResponseCode(404).setBody("missing"))
        val check404 = assertFailsWith<ManagerUpdateException> { client.check(baseUrl, 16) }
        assertTrue(check404.message.orEmpty().contains("404"))
        assertTrue(check404.message.orEmpty().contains("检查更新失败"))

        server.enqueue(MockResponse().setResponseCode(500).setBody("server error"))
        val check500 = assertFailsWith<ManagerUpdateException> { client.check(baseUrl, 16) }
        assertTrue(check500.message.orEmpty().contains("500"))
        assertTrue(check500.message.orEmpty().contains("服务器更新服务暂时不可用"))

        server.enqueue(MockResponse().setResponseCode(404).setBody("missing apk"))
        val download404 = assertFailsWith<ManagerUpdateException> {
            client.download(baseUrl, release, tempDir)
        }
        assertTrue(download404.message.orEmpty().contains("HTTP 404"))

        server.enqueue(MockResponse().setResponseCode(500).setBody("server error"))
        val download500 = assertFailsWith<ManagerUpdateException> {
            client.download(baseUrl, release, tempDir)
        }
        assertTrue(download500.message.orEmpty().contains("HTTP 500"))
        assertFalse(File(tempDir, "manager-19.apk").exists())
        assertFalse(File(tempDir, "manager-19.apk.part").exists())
    }

    private fun jsonResponse(body: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
