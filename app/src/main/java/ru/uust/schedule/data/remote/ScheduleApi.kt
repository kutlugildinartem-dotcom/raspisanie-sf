package ru.uust.schedule.data.remote

import okhttp3.FormBody
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import ru.uust.schedule.domain.DaySchedule
import ru.uust.schedule.domain.Group
import ru.uust.schedule.domain.Lesson
import ru.uust.schedule.domain.ScheduleCategory
import ru.uust.schedule.domain.ScheduleEntry
import ru.uust.schedule.domain.WeekSchedule
import java.util.concurrent.TimeUnit

/**
 * Клиент внутреннего API edu.str.uust.ru.
 *
 * Сайт отдаёт HTML-фрагменты, а не JSON, поэтому ответы разбираются Jsoup.
 * Разметка стабильная: каждый день — div.day, внутри ровно 8 слотов li.lesson,
 * пустой слот содержит только div.number с пробелом.
 */
class ScheduleApi(
    private val client: OkHttpClient = defaultClient(),
    private val base: String = BASE,
) {

    /** Расписание группы на неделю. [weekOffset]: 0 — текущая, -1 — прошлая, 1 — следующая. */
    fun getWeek(groupId: Int, weekOffset: Int, type: Int = 2): WeekSchedule {
        val html = post(
            "$base/php/getShedule.php",
            mapOf("type" to type.toString(), "id" to groupId.toString(), "week" to weekOffset.toString()),
        )
        return WeekSchedule(groupId, weekOffset, parseDays(html, withGroups = type != 2))
    }

    /** Справочники разбиты на буквы фамилий и учебные корпуса. */
    fun getDirectorySections(category: ScheduleCategory): List<Pair<Int, String>> {
        val parameter = when (category) {
            ScheduleCategory.Teachers -> "prepList"
            ScheduleCategory.Rooms -> "korpuses"
        }
        val html = get("$base/php/getList.php?$parameter=1")
        return Jsoup.parse(html).select("[onclick]").mapNotNull { element ->
            val id = SECTION_CALL.find(element.attr("onclick"))?.groupValues?.get(1)
                ?.toIntOrNull() ?: return@mapNotNull null
            val label = element.text().ifBlank { return@mapNotNull null }
            id to label
        }.distinctBy { it.first }.ifEmpty {
            throw ScheduleException("Сайт не вернул список: ${category.title.lowercase()}")
        }
    }

    fun getDirectoryEntries(category: ScheduleCategory, sectionId: Int, section: String): List<ScheduleEntry> {
        val parameter = when (category) {
            ScheduleCategory.Teachers -> "letter"
            ScheduleCategory.Rooms -> "korpus"
        }
        val html = get("$base/php/getList.php?$parameter=$sectionId")
        return Jsoup.parse(html).select("[onclick]").mapNotNull { element ->
            val match = SCHEDULE_CALL.find(element.attr("onclick")) ?: return@mapNotNull null
            val type = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val id = match.groupValues[2].toIntOrNull()?.takeIf { it in 1..Int.MAX_VALUE / 2 }
                ?: return@mapNotNull null
            val name = element.text().ifBlank { return@mapNotNull null }
            ScheduleEntry(id, name, type, category, section)
        }.distinctBy { it.id }
    }

    /** Справочник групп факультета. */
    fun getGroups(facultyId: Int, facultyName: String): List<Group> {
        val html = get("$base/php/getList.php?faculty=$facultyId")
        return Jsoup.parse(html).select("li").mapNotNull { li ->
            val a = li.selectFirst("a") ?: return@mapNotNull null
            val name = a.text().trim()
            // id лежит в скрытом div рядом со ссылкой, а также в onClick — берём первое доступное
            val id = li.selectFirst("div")?.text()?.trim()?.toIntOrNull()
                ?: SCHEDULE_CALL.find(a.attr("onClick"))?.groupValues?.get(2)?.toIntOrNull()
                ?: return@mapNotNull null
            if (name.isEmpty() || id <= 0) null
            else Group(id = id, name = name, facultyId = facultyId, facultyName = facultyName)
        }.distinctBy { it.id }
    }

    /** Поиск id группы по точному имени. Возвращает null, если сайт ответил 0. */
    fun findGroupId(groupName: String): Int? =
        post("$base/php/getIdGroup.php", mapOf("group_name" to groupName))
            .trim().toIntOrNull()?.takeIf { it > 0 }

    // --- разбор HTML ---

    private fun parseDays(html: String, withGroups: Boolean): List<DaySchedule> =
        Jsoup.parse(html).select("div.day").mapNotNull { day ->
            val header = day.selectFirst("h2")?.text()?.trim().orEmpty()
            val m = DAY_HEADER.find(header) ?: return@mapNotNull null
            val dayName = m.groupValues[1]
            val (d, mo, y) = m.destructured.toList().drop(1)
            val iso = "%04d-%02d-%02d".format(y.toInt(), mo.toInt(), d.toInt())
            DaySchedule(
                isoDate = iso,
                dayName = dayName.replaceFirstChar { it.uppercase() },
                lessons = day.select("li.lesson").map { parseLesson(it, withGroups) },
            )
        }

    private fun parseLesson(li: Element, withGroups: Boolean): Lesson {
        val number = li.selectFirst("div.number")?.text()?.trim()
            ?.removeSuffix(".")?.toIntOrNull() ?: 0
        val subject = li.selectFirst("div.name")?.text()?.trim().orEmpty()
        if (subject.isEmpty()) return Lesson(0, "", "", "", "")

        // div.type содержит вложенный скрытый div с id занятия — нужен только собственный текст
        val type = li.selectFirst("div.type")?.ownText()?.trim().orEmpty()
        val room = li.select("div.cab li").joinToString(" / ") { cleanRoom(it.text()) }
        val teacherLinks = li.select("div.prep a")
        val teacher = teacherLinks.joinToString(" / ") { it.text().trim() }
        val teacherId = teacherLinks.firstOrNull()
            ?.let { SCHEDULE_CALL.find(it.attr("onClick"))?.groupValues?.get(2)?.toIntOrNull() }
        val (start, end) = Lesson.parseTime(li.selectFirst("div.time")?.text().orEmpty())
        val groups = if (withGroups) {
            li.select("[onclick]").filter { element ->
                SCHEDULE_CALL.find(element.attr("onclick"))?.groupValues?.get(1) == "2"
            }.joinToString(" / ") { it.text() }
        } else ""

        return Lesson(number, type, subject, room, teacher, teacherId, start, end, groups)
    }

    /** Сайт дописывает к аудитории эмодзи-пиктограммы (🖥️ и т.п.) — они мешают в узком виджете. */
    private fun cleanRoom(raw: String): String =
        raw.replace(Regex("""[\p{So}\p{Cn}️]"""), "").trim()

    // --- транспорт ---

    private fun get(url: String): String = execute(Request.Builder().url(url).build())

    private fun post(url: String, fields: Map<String, String>): String {
        val body = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
        return execute(Request.Builder().url(url).post(body).build())
    }

    private fun execute(request: Request): String =
        client.newCall(request.newBuilder().header("User-Agent", UA)
            .cacheControl(CacheControl.FORCE_NETWORK).build()).execute().use { r ->
            if (!r.isSuccessful) throw ScheduleException("Сервер ответил ${r.code}")
            r.body?.string().orEmpty()
        }

    companion object {
        const val BASE = "https://edu.str.uust.ru"
        private const val UA = "UustSchedule/1.0 (Android)"
        private val DAY_HEADER = Regex("""([А-Яа-яЁё]+)\s+(\d{2})/(\d{2})/(\d{4})""")
        private val SECTION_CALL = Regex("""\b\w+\(\s*['"]?(\d+)['"]?\s*\)""")
        private val SCHEDULE_CALL = Regex("""getShedule\(\s*['"]?\d+['"]?\s*,\s*['"]?(\d+)['"]?\s*,\s*['"]?(\d+)""")

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}

class ScheduleException(message: String, cause: Throwable? = null) : Exception(message, cause)
