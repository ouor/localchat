package com.ouor.localchat.provider

import com.ouor.localchat.core.Clock
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI

class ModelsDevTest {

    @get:Rule val dir = TemporaryFolder()

    private val bundled = File("src/main/resources/model-catalog.tsv")

    private fun model(limit: Long, more: String = "") =
        """{"modalities":{"input":["text","image"],"output":["text"]},"limit":{"context":$limit,"output":10},"tool_call":true,"unknown":[1]$more}"""

    @Test
    fun `the maker's entry wins, else what most say`() {
        val api = """{
            "maker":{"id":"maker","models":{"Fresh.1":${model(300, ""","reasoning":true,"reasoning_options":[{"type":"effort","values":[null,"none","low","high"]}],"canonical_model_id":"maker/fresh.1"""")}}},
            "resale":{"models":{"x/fresh-1":${model(100)},"x/other":${model(7)},"pic":{"modalities":{"input":["text"],"output":["image"]}}}},
            "third":{"models":{"other":${model(8)},"y/other:free":${model(8)}}}}"""
        assertEquals(
            listOf("fresh-1\ttir\t300\t10\tlow,high", "other\tti\t8\t10\t"),
            ModelsDev.toTsv(api.byteInputStream()).lines().filter { it.isNotEmpty() && it[0] != '#' },
        )
    }

    @Test
    fun `a new list is fetched once a week, used at once, and a bad one changes nothing`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            var now = System.currentTimeMillis()
            val file = File(dir.root, "list.tsv")
            fun refresh(installedAt: Long = 0) = CatalogRefresh(OkHttpClient(), file, Clock { now }, server.url("/api.json").toString()) { installedAt }
            try {
                for (bad in listOf("<html>", """{"p":{"models":{"zz-test-new":${model(1)}}}}""")) {
                    server.enqueue(MockResponse.Builder().body(bad).build())
                    refresh().run()
                    assertFalse(file.exists())
                }
                val many = (1..1000).joinToString(",") { """"zz-filler$it":${model(5)}""" }
                server.enqueue(MockResponse.Builder().body("""{"p":{"models":{"zz-test-new":${model(12345)},$many}}}""").build())
                refresh().run()
                assertEquals(12345, KnownModels.find("zz-test-new", null)?.contextWindow)
                assertEquals(3, server.requestCount)
                now = System.currentTimeMillis() + 60_000 // later than the saved file

                refresh().run()
                assertEquals("the same week", 3, server.requestCount)

                now += 8L * 24 * 60 * 60_000
                server.enqueue(MockResponse.Builder().code(503).build())
                refresh().run()
                assertEquals("the next week", 4, server.requestCount)
                assertEquals("offline keeps the saved list", 12345, KnownModels.find("zz-test-new", null)?.contextWindow)

                now = System.currentTimeMillis()
                server.enqueue(MockResponse.Builder().code(503).build())
                refresh(installedAt = file.lastModified() + 1).run()
                assertEquals("an app update brings its own list", 5, server.requestCount)
            } finally {
                assertTrue(ModelCatalog.use(bundled.readText()))
            }
        }
    }

    /** Before a release: LOCALCHAT_UPDATE_CATALOG=1 ./gradlew :app:testDebugUnitTest --tests "*ModelsDevTest*" (or a saved api.json's path). */
    @Test
    fun `rebuild the bundled list`() {
        val from = System.getenv("LOCALCHAT_UPDATE_CATALOG")
        assumeTrue(!from.isNullOrEmpty())
        val tsv = ModelsDev.toTsv(if (from == "1") URI(ModelsDev.URL).toURL().openStream() else File(from!!).inputStream())
        assertTrue(ModelCatalog.use(tsv))
        bundled.writeText(tsv)
    }
}
