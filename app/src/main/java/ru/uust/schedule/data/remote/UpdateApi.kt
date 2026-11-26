package ru.uust.schedule.data.remote

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import ru.uust.schedule.BuildConfig

/**
 * Бинарный патч на этот релиз: применяется к уже установленному APK
 * предыдущей версии и восстанавливает новый APK без скачивания его целиком.
 */
data class PatchInfo(
    /** Версия, от которой посчитан патч. Патч годится только для неё. */
    val fromVersion: String,
    /** SHA-256 APK версии [fromVersion] — проверка, что на телефоне ровно та же сборка. */
    val baseSha256: String,
    val url: String,
    val sizeBytes: Long,
    /** SHA-256 APK, который должен получиться после применения патча. */
    val resultSha256: String,
) {
    val sizeMb: String get() = "%.2f МБ".format(sizeBytes / 1024.0 / 1024.0)
}

/** Релиз, найденный на GitHub. */
data class ReleaseInfo(
    val versionName: String,
    val versionCode: Int,
    val notes: String,
    val apkUrl: String,
    val sizeBytes: Long,
    val apkSha256: String,
    /** null, если патча нет — первый релиз с этой системой или сайт вернул неполные данные. */
    val patch: PatchInfo? = null,
) {
    val sizeMb: String get() = "%.1f МБ".format(sizeBytes / 1024.0 / 1024.0)
}

/** Стабильный адрес манифеста RUUNIT+, отдельный от GitHub Releases старого приложения. */
class UpdateApi(
    private val client: OkHttpClient = ScheduleApi.defaultClient(),
    manifestUrl: String = BuildConfig.UPDATE_MANIFEST_URL,
    private val packageName: String = BuildConfig.APPLICATION_ID,
) {
    private val manifestUrl = manifestUrl.toHttpUrl()
    private val json = Json { ignoreUnknownKeys = true }

    fun latestRelease(): ReleaseInfo? {
        val request = Request.Builder()
            .url(manifestUrl)
            .header("Cache-Control", "no-cache")
            .build()

        val body = client.newCall(request).execute().use { response ->
            if (response.code == 404) return null
            if (!response.isSuccessful) throw ScheduleException("GitHub ответил ${response.code}")
            response.body?.string().orEmpty()
        }

        val dto = json.decodeFromString<ManifestDto>(body)
        require(dto.packageName == packageName) { "Обновление предназначено для другого приложения" }
        require(VERSION.matches(dto.version) && dto.versionCode > 0 && dto.apkSize > 0 &&
            SHA256.matches(dto.apkSha256)
        ) { "Некорректные данные обновления" }

        return ReleaseInfo(
            versionName = dto.version,
            versionCode = dto.versionCode,
            notes = dto.notes.trim(),
            apkUrl = assetUrl("RaspisanieSF-Next-${dto.version}.apk"),
            sizeBytes = dto.apkSize,
            apkSha256 = dto.apkSha256,
            patch = dto.patch?.takeIf { patch ->
                VERSION.matches(patch.fromVersion) && patch.size > 0 &&
                    SHA256.matches(patch.baseSha256)
            }?.let { patch ->
                PatchInfo(
                    fromVersion = patch.fromVersion,
                    baseSha256 = patch.baseSha256,
                    url = assetUrl("RaspisanieSF-Next-${dto.version}-patch.bin"),
                    sizeBytes = patch.size,
                    resultSha256 = dto.apkSha256,
                )
            },
        )
    }

    private fun assetUrl(filename: String): String = checkNotNull(manifestUrl.resolve(filename)).toString()

    @Serializable
    private data class ManifestDto(
        val packageName: String,
        val version: String,
        val versionCode: Int,
        val apkSize: Long,
        val apkSha256: String,
        val notes: String = "",
        val patch: PatchDto? = null,
    )

    @Serializable
    private data class PatchDto(
        val fromVersion: String,
        val baseSha256: String,
        val size: Long,
    )

    private companion object {
        val VERSION = Regex("""\d+(\.\d+)+""")
        val SHA256 = Regex("[a-f0-9]{64}")
    }
}

/**
 * Сравнение версий вида «1.2.3» по числовым сегментам.
 *
 * Строковое сравнение здесь не годится: "1.10" лексикографически меньше "1.9",
 * хотя версия новее.
 */
object VersionCompare {

    fun isNewer(candidate: String, current: String): Boolean =
        compare(candidate, current) > 0

    fun compare(a: String, b: String): Int {
        val left = segments(a)
        val right = segments(b)
        val size = maxOf(left.size, right.size)
        for (i in 0 until size) {
            val l = left.getOrElse(i) { 0 }
            val r = right.getOrElse(i) { 0 }
            if (l != r) return l.compareTo(r)
        }
        return 0
    }

    private fun segments(version: String): List<Int> =
        version.trim().removePrefix("v")
            .split('.', '-', '+')
            .mapNotNull { part -> part.takeWhile { it.isDigit() }.toIntOrNull() }
}
