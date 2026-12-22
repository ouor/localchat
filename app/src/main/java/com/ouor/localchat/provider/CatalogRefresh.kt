package com.ouor.localchat.provider

import android.content.Context
import com.ouor.localchat.core.Clock
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Keeps [ModelCatalog] current without an app update: one plain download a week, at app start. Failing is harmless. */
@Singleton
class CatalogRefresh internal constructor(
    private val http: OkHttpClient,
    private val file: File,
    private val clock: Clock,
    private val url: String,
    /** A list from before this app version is older than the bundled one. */
    private val installedAt: () -> Long,
) {
    @Inject constructor(http: OkHttpClient, @ApplicationContext context: Context, clock: Clock) : this(
        http, File(context.filesDir, "model-catalog.tsv"), clock, ModelsDev.URL,
        { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime },
    )

    suspend fun run() = withContext(Dispatchers.IO) {
        try {
            val savedAt = file.lastModified()
            val saved = savedAt > installedAt() && ModelCatalog.use(file.readText())
            if (saved && clock.now() - savedAt in 0 until WEEK_MS) return@withContext
            http.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) return@withContext
                val tsv = ModelsDev.toTsv(response.body.byteStream())
                if (!ModelCatalog.use(tsv)) return@withContext
                val part = File(file.path + ".part")
                part.writeText(tsv)
                part.renameTo(file)
                log.info("model list refreshed")
            }
        } catch (e: Exception) {
            log.info("model list not refreshed: ${e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val WEEK_MS = 7 * 24 * 60 * 60_000L
        val log: java.util.logging.Logger = java.util.logging.Logger.getLogger("localchat")
    }
}
