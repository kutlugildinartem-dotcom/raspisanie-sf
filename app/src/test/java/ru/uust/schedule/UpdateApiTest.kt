package ru.uust.schedule

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import ru.uust.schedule.data.remote.UpdateApi

class UpdateApiTest {
    private val sha256 = "a".repeat(64)

    @Test
    fun readsOnlyTheUpdateChannelForThisPackage() = withServer { server, api ->
        server.enqueue(MockResponse().setBody(manifest()))
        val release = checkNotNull(api.latestRelease())

        assertEquals("/updates/manifest.json", server.takeRequest().path)
        assertEquals("1.29", release.versionName)
        assertEquals(31, release.versionCode)
        assertEquals(1024L, release.sizeBytes)
        assertEquals(sha256, release.apkSha256)
        assertEquals(server.url("/updates/RaspisanieSF-Next-1.29.apk").toString(), release.apkUrl)
    }

    @Test
    fun rejectsTheLegacyPackage() = withServer { server, api ->
        server.enqueue(MockResponse().setBody(manifest(packageName = "ru.uust.schedule")))
        assertThrows(IllegalArgumentException::class.java) { api.latestRelease() }
    }

    @Test
    fun acceptsAnOptionalDeltaForTheSameChannel() = withServer { server, api ->
        server.enqueue(MockResponse().setBody(
            manifest(extra = ""","patch":{"fromVersion":"1.28","baseSha256":"${"b".repeat(64)}","size":512}"""),
        ))
        val patch = checkNotNull(api.latestRelease()?.patch)
        assertEquals("1.28", patch.fromVersion)
        assertEquals(sha256, patch.resultSha256)
        assertEquals(server.url("/updates/RaspisanieSF-Next-1.29-patch.bin").toString(), patch.url)
    }

    @Test
    fun anEmptyChannelDoesNotOfferAnUpdate() = withServer { server, api ->
        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(api.latestRelease())
    }

    private fun manifest(packageName: String = "ru.uust.schedule.next", extra: String = "") =
        """
        {"packageName":"$packageName","version":"1.29","versionCode":31,"apkSize":1024,
         "apkSha256":"$sha256","notes":"Обновление"$extra}
        """.trimIndent()

    private fun withServer(test: (MockWebServer, UpdateApi) -> Unit) {
        MockWebServer().use { server ->
            val url = server.url("/updates/manifest.json").toString()
            test(server, UpdateApi(OkHttpClient(), url, "ru.uust.schedule.next"))
        }
    }
}
