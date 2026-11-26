package ru.uust.schedule

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.uust.schedule.data.local.LessonRecordEntity
import ru.uust.schedule.data.local.RecordKey
import ru.uust.schedule.data.local.key
import ru.uust.schedule.ui.screens.weekRangeLabel
import ru.uust.schedule.data.remote.ScheduleApi
import ru.uust.schedule.data.remote.VersionCompare
import ru.uust.schedule.domain.DayLogic
import ru.uust.schedule.domain.HomeworkBucket
import ru.uust.schedule.domain.HomeworkItem
import ru.uust.schedule.domain.DaySchedule
import ru.uust.schedule.ui.screens.headerIndices
import ru.uust.schedule.domain.Lesson
import ru.uust.schedule.domain.ScheduleCategory
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * Парсер проверяется на HTML, снятом с живого edu.str.uust.ru,
 * а не на выдуманной разметке — иначе тест разошёлся бы с реальностью сайта.
 */
class ScheduleParsingTest {

    private lateinit var server: MockWebServer
    private lateinit var api: ScheduleApi

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream(name)!!.bufferedReader().readText()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = ScheduleApi(OkHttpClient(), server.url("/").toString().trimEnd('/'))
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `разбирает неделю из шести учебных дней`() {
        server.enqueue(MockResponse().setBody(fixture("schedule_pmi21.html")))

        val week = api.getWeek(groupId = 13, weekOffset = 0)

        assertEquals(6, week.days.size)
        assertEquals("2026-09-21", week.days.first().isoDate)
        assertEquals("2026-09-26", week.days.last().isoDate)
        assertEquals("Понедельник", week.days.first().dayName)
        // Сайт всегда отдаёт восемь слотов на день, включая пустые.
        assertTrue(week.days.all { it.lessons.size == 8 })
    }

    @Test
    fun `разбирает поля пары полностью`() {
        server.enqueue(MockResponse().setBody(fixture("schedule_pmi21.html")))

        val monday = api.getWeek(13, 0).days.first()
        val first = monday.realLessons.first()

        assertEquals(2, first.number)
        assertEquals("Базы данных", first.subject)
        assertEquals("Лек", first.type)
        assertEquals("Хусаинова Г.Я.", first.teacher)
        assertEquals(10 * 60 + 10, first.startMin)
        assertEquals(11 * 60 + 40, first.endMin)
        assertEquals("10:10 - 11:40", first.timeRange)
    }

    @Test
    fun `убирает эмодзи-пиктограммы из номера аудитории`() {
        server.enqueue(MockResponse().setBody(fixture("schedule_pmi21.html")))

        val rooms = api.getWeek(13, 0).days
            .flatMap { it.realLessons }
            .map { it.room }
            .filter { it.isNotBlank() }

        assertTrue(rooms.isNotEmpty())
        // В исходном HTML аудитории приходят как "206-ФМИТ &#128421;&#65039;".
        assertTrue(rooms.any { it == "206-ФМИТ" })
        assertFalse(rooms.any { it.contains("🖥") || it.contains("️") })
    }

    @Test
    fun `пустые слоты не попадают в список пар`() {
        server.enqueue(MockResponse().setBody(fixture("schedule_pmi21.html")))

        val monday = api.getWeek(13, 0).days.first()

        assertEquals(8, monday.lessons.size)
        assertEquals(4, monday.realLessons.size)
        assertTrue(monday.realLessons.all { it.subject.isNotBlank() && it.number > 0 })
    }

    @Test
    fun `разбирает справочник групп с идентификаторами`() {
        server.enqueue(MockResponse().setBody(fixture("groups_fac7.html")))

        val groups = api.getGroups(facultyId = 7, facultyName = "ФМиИТ")

        assertTrue(groups.size > 10)
        val pmi21 = groups.firstOrNull { it.name == "ПМИ21" }
        assertNotNull(pmi21)
        assertEquals(13, pmi21!!.id)
        assertEquals(7, pmi21.facultyId)
        assertTrue(groups.all { it.id > 0 && it.name.isNotBlank() })
    }

    @Test
    fun `следующая неделя разбирается той же разметкой`() {
        server.enqueue(MockResponse().setBody(fixture("schedule_week1.html")))

        val week = api.getWeek(13, 1)

        assertEquals(6, week.days.size)
        assertEquals("2026-09-28", week.days.first().isoDate)
        assertEquals("2026-10-03", week.days.last().isoDate)
    }

    @Test
    fun `преподаватели и кабинеты используют свои параметры справочника и расписания`() {
        server.enqueue(MockResponse().setBody("""<div onclick="getTeachers(5)">Д</div>"""))
        server.enqueue(MockResponse().setBody(
            """<div class="prep_name" onclick="getShedule(1,1,22,0)">Денисова А.В.</div>""",
        ))
        server.enqueue(MockResponse().setBody("""<div onclick="getRooms(7)">Главный корпус</div>"""))
        server.enqueue(MockResponse().setBody(
            """<div class="prep_name" onclick="getShedule(1,3,22,0)">205</div>""",
        ))

        val teacherSection = api.getDirectorySections(ScheduleCategory.Teachers).single()
        val teacher = api.getDirectoryEntries(ScheduleCategory.Teachers, teacherSection.first, teacherSection.second).single()
        val roomSection = api.getDirectorySections(ScheduleCategory.Rooms).single()
        val room = api.getDirectoryEntries(ScheduleCategory.Rooms, roomSection.first, roomSection.second).single()

        assertEquals("/php/getList.php?prepList=1", server.takeRequest().path)
        assertEquals("/php/getList.php?letter=5", server.takeRequest().path)
        assertEquals("/php/getList.php?korpuses=1", server.takeRequest().path)
        assertEquals("/php/getList.php?korpus=7", server.takeRequest().path)
        assertEquals("Денисова А.В.", teacher.name)
        assertEquals("Главный корпус", room.section)
        assertTrue(teacher.cacheId != room.cacheId)

        for (entry in listOf(teacher, room)) {
            server.enqueue(MockResponse().setBody(fixture("schedule_pmi21.html")))
            assertEquals(6, api.getWeek(entry.id, 0, entry.type).days.size)
            val request = server.takeRequest()
            assertEquals("type=${entry.type}&id=22&week=0", request.body.readUtf8())
            assertEquals("no-cache", request.getHeader("Cache-Control"))
        }
    }

    @Test
    fun `время пары разбирается из разных тире`() {
        assertEquals(610 to 700, Lesson.parseTime("10:10 - 11:40"))
        assertEquals(610 to 700, Lesson.parseTime("10:10–11:40"))
        assertEquals(-1 to -1, Lesson.parseTime("по расписанию"))
    }
}

class DayLogicTest {

    @Test
    fun `до часа переключения показывается сегодня`() {
        val now = LocalDateTime.of(2026, 9, 21, 9, 30) // понедельник
        assertEquals(LocalDate.of(2026, 9, 21), DayLogic.defaultDate(now, switchHour = 17))
    }

    @Test
    fun `после часа переключения показывается завтра`() {
        val now = LocalDateTime.of(2026, 9, 21, 17, 0)
        assertEquals(LocalDate.of(2026, 9, 22), DayLogic.defaultDate(now, switchHour = 17))
    }

    @Test
    fun `вечер субботы перескакивает через воскресенье на понедельник`() {
        val saturdayEvening = LocalDateTime.of(2026, 9, 26, 19, 0)
        assertEquals(LocalDate.of(2026, 9, 28), DayLogic.defaultDate(saturdayEvening, 17))
    }

    @Test
    fun `воскресенье само по себе показывает понедельник`() {
        val sundayMorning = LocalDateTime.of(2026, 9, 27, 8, 0)
        assertEquals(LocalDate.of(2026, 9, 28), DayLogic.defaultDate(sundayMorning, 17))
    }

    @Test
    fun `листание вперёд пропускает воскресенье`() {
        val saturday = LocalDate.of(2026, 9, 26)
        assertEquals(LocalDate.of(2026, 9, 28), DayLogic.shift(saturday, 1))
    }

    @Test
    fun `листание назад пропускает воскресенье`() {
        val monday = LocalDate.of(2026, 9, 28)
        assertEquals(LocalDate.of(2026, 9, 26), DayLogic.shift(monday, -1))
    }

    @Test
    fun `листание на несколько дней остаётся в учебной неделе`() {
        val monday = LocalDate.of(2026, 9, 21)
        // 6 учебных дней от понедельника — это следующий понедельник, а не воскресенье.
        assertEquals(LocalDate.of(2026, 9, 28), DayLogic.shift(monday, 6))
    }

    @Test
    fun `обратный отсчёт до пары читается по-русски`() {
        assertEquals("через 45 мин", DayLogic.formatCountdown(45))
        assertEquals("через 1 ч", DayLogic.formatCountdown(60))
        assertEquals("через 2 ч 15 мин", DayLogic.formatCountdown(135))
        assertEquals("идёт", DayLogic.formatCountdown(-5))
    }
}

/**
 * Сравнение версий: строковое сравнение здесь даёт неверный результат,
 * поэтому проверяем именно числовую логику по сегментам.
 */
class VersionCompareTest {

    @Test
    fun `большая минорная версия новее`() {
        assertTrue(VersionCompare.isNewer("1.1", "1.0"))
        assertFalse(VersionCompare.isNewer("1.0", "1.1"))
    }

    @Test
    fun `двузначный сегмент не проигрывает однозначному`() {
        // Лексикографически "1.10" < "1.9", численно — наоборот.
        assertTrue(VersionCompare.isNewer("1.10", "1.9"))
        assertFalse(VersionCompare.isNewer("1.9", "1.10"))
    }

    @Test
    fun `одинаковые версии не считаются новее`() {
        assertFalse(VersionCompare.isNewer("1.0", "1.0"))
        assertFalse(VersionCompare.isNewer("v1.0", "1.0"))
    }

    @Test
    fun `недостающие сегменты считаются нулями`() {
        assertFalse(VersionCompare.isNewer("1.0", "1.0.0"))
        assertTrue(VersionCompare.isNewer("1.0.1", "1.0"))
        assertTrue(VersionCompare.isNewer("2", "1.9.9"))
    }

    @Test
    fun `префикс v игнорируется`() {
        assertTrue(VersionCompare.isNewer("v2.0", "1.9"))
    }
}

/** Подписи дня в заголовке приложения и виджета. */
class DayTitleTest {

    private val monday = LocalDate.of(2026, 9, 21)

    @Test
    fun `ближайшие дни называются словами`() {
        assertEquals("Сегодня", DayLogic.title(monday, monday))
        assertEquals("Завтра", DayLogic.title(monday.plusDays(1), monday))
        assertEquals("Послезавтра", DayLogic.title(monday.plusDays(2), monday))
        assertEquals("Вчера", DayLogic.title(monday.minusDays(1), monday))
    }

    @Test
    fun `дальние дни называются днём недели`() {
        // На «через четыре дня» относительные слова уже заставляют считать в уме.
        assertEquals("Пятница", DayLogic.title(monday.plusDays(4), monday))
        assertEquals("Суббота", DayLogic.title(monday.plusDays(5), monday))
    }

    @Test
    fun `полное имя дня в нижнем регистре для подзаголовка`() {
        assertEquals("понедельник", DayLogic.fullDay(monday))
        assertEquals("четверг", DayLogic.fullDay(monday.plusDays(3)))
    }
}

/**
 * Пустая запись домашки не должна храниться: репозиторий удаляет её,
 * опираясь именно на этот признак.
 */
class LessonRecordTest {

    private fun record(
        homework: String = "",
        done: Boolean = false,
        grade: Int = 0,
    ) = LessonRecordEntity(
        groupId = 13,
        isoDate = "2026-09-21",
        subject = "Базы данных",
        lessonNumber = 2,
        homework = homework,
        homeworkDone = done,
        grade = grade,
    )

    @Test
    fun `запись без домашки и оценки считается пустой`() {
        assertTrue(record().isEmpty)
    }

    @Test
    fun `домашка делает запись непустой`() {
        assertFalse(record(homework = "Глава 3").isEmpty)
        assertTrue(record(homework = "Глава 3").hasHomework)
    }

    @Test
    fun `оценка без домашки тоже сохраняется`() {
        assertFalse(record(grade = 4).isEmpty)
        assertFalse(record(grade = 4).hasHomework)
    }

    @Test
    fun `отметка о выполнении удерживает запись`() {
        // Иначе снятие текста домашки стирало бы и факт, что её сделали.
        assertFalse(record(done = true).isEmpty)
    }

    @Test
    fun `пробелы не считаются домашкой`() {
        assertFalse(record(homework = "   ").hasHomework)
    }
}

/**
 * Один предмет может стоять дважды в день — например, две лекции подряд.
 * Записи таких пар обязаны быть независимыми.
 */
class RecordKeyTest {

    private fun record(number: Int, grade: Int) = LessonRecordEntity(
        groupId = 13,
        isoDate = "2026-09-21",
        subject = "Базы данных",
        lessonNumber = number,
        grade = grade,
    )

    @Test
    fun `две пары одного предмета не делят одну запись`() {
        val byKey = listOf(record(2, 5), record(3, 3)).associateBy { it.key }

        assertEquals(2, byKey.size)
        assertEquals(5, byKey[RecordKey("2026-09-21", "Базы данных", 2)]?.grade)
        assertEquals(3, byKey[RecordKey("2026-09-21", "Базы данных", 3)]?.grade)
    }

    @Test
    fun `ключ различает дни`() {
        val monday = record(2, 5).key
        val tuesday = record(2, 5).copy(isoDate = "2026-09-22").key
        assertTrue(monday != tuesday)
    }
}

/** Подпись недельного диапазона в режимах «лента» и «две колонки». */
class WeekRangeTest {

    @Test
    fun `неделя внутри месяца не повторяет название месяца`() {
        assertEquals("14 — 20 сентября", weekRangeLabel(LocalDate.of(2026, 9, 14)))
    }

    @Test
    fun `неделя на стыке месяцев называет оба`() {
        assertEquals(
            "28 сентября — 4 октября",
            weekRangeLabel(LocalDate.of(2026, 9, 28)),
        )
    }
}

/**
 * Механизм дельта-обновлений целиком: bsdiff считает патч, bspatch применяет
 * его и должен восстановить исходные байты один в один.
 *
 * Это единственная проверка, которая ловит баг в самом патчере до того, как
 * он окажется на телефоне и попытается собрать APK из установленного плюс
 * патча — здесь его дешевле поймать, чем там.
 */
class BinaryPatchTest {

    private fun sha256(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    @Test
    fun `патч восстанавливает исходные байты один в один`() {
        val old = ByteArray(50_000) { (it % 251).toByte() }
        val new = old.copyOf().also { bytes ->
            // Меняем небольшой кусок в середине — имитация правки в исходниках,
            // из-за которой сдвигается часть скомпилированного байткода.
            for (i in 20_000 until 20_500) bytes[i] = ((bytes[i] + 7) % 128).toByte()
        }

        val patch = java.io.ByteArrayOutputStream()
        io.sigpipe.jbsdiff.Diff.diff(old, new, patch)

        val result = java.io.ByteArrayOutputStream()
        io.sigpipe.jbsdiff.Patch.patch(old, patch.toByteArray(), result)

        assertEquals(sha256(new), sha256(result.toByteArray()))
        assertTrue(result.toByteArray().contentEquals(new))
    }

    @Test
    fun `патч для непохожих файлов не ломается, просто получается большим`() {
        val old = ByteArray(10_000) { it.toByte() }
        val new = ByteArray(10_000) { (255 - it).toByte() }

        val patch = java.io.ByteArrayOutputStream()
        io.sigpipe.jbsdiff.Diff.diff(old, new, patch)

        val result = java.io.ByteArrayOutputStream()
        io.sigpipe.jbsdiff.Patch.patch(old, patch.toByteArray(), result)

        assertEquals(sha256(new), sha256(result.toByteArray()))
    }

    @Test
    fun `патч к чужой базе не проходит проверку контрольной суммы`() {
        val old = ByteArray(5_000) { it.toByte() }
        val new = old.copyOf().also { it[100] = 99 }
        val wrongBase = ByteArray(5_000) { (it + 1).toByte() }

        // Патч посчитан для old, а не для wrongBase — контрольная сумма базы
        // не совпадёт, и клиент обязан откатиться на полную загрузку, а не
        // пытаться накатить патч на неподходящие байты.
        assertTrue(sha256(old) != sha256(wrongBase))

        val patch = java.io.ByteArrayOutputStream()
        io.sigpipe.jbsdiff.Diff.diff(old, new, patch)

        val result = java.io.ByteArrayOutputStream()
        io.sigpipe.jbsdiff.Patch.patch(wrongBase, patch.toByteArray(), result)

        // bspatch применится без исключения, но результат будет мусором —
        // именно поэтому в UpdateManager результат ещё раз проверяется по sha256
        // ПЕРЕД тем, как попасть в сессию установки.
        assertTrue(sha256(result.toByteArray()) != sha256(new))
    }
}

/**
 * Группировка заданий по сроку: именно она определяет, что человек увидит
 * первым, когда сядет делать домашку.
 */
class HomeworkDeadlineTest {

    private val today = LocalDate.of(2026, 9, 23)

    private fun item(due: LocalDate, done: Boolean = false) = HomeworkItem(
        subject = "Базы данных",
        text = "Глава 3",
        lessonDate = today.minusDays(2),
        lessonNumber = 2,
        due = due,
        done = done,
        attachments = 0,
    )

    @Test
    fun `просроченное идёт в свою корзину, даже если срок был вчера`() {
        assertEquals(HomeworkBucket.Overdue, item(today.minusDays(1)).bucket(today))
    }

    @Test
    fun `сегодня, завтра и неделя разведены по корзинам`() {
        assertEquals(HomeworkBucket.Today, item(today).bucket(today))
        assertEquals(HomeworkBucket.Tomorrow, item(today.plusDays(1)).bucket(today))
        assertEquals(HomeworkBucket.ThisWeek, item(today.plusDays(5)).bucket(today))
        assertEquals(HomeworkBucket.Later, item(today.plusDays(20)).bucket(today))
    }

    @Test
    fun `сделанное уходит вниз независимо от срока`() {
        // Даже просроченное, но выполненное, не должно кричать красным.
        assertEquals(HomeworkBucket.Done, item(today.minusDays(5), done = true).bucket(today))
    }

    @Test
    fun `подпись срока склоняет дни по-русски`() {
        assertEquals("сегодня", item(today).dueLabel(today))
        assertEquals("завтра", item(today.plusDays(1)).dueLabel(today))
        assertEquals("через 2 дня", item(today.plusDays(2)).dueLabel(today))
        assertEquals("через 5 дней", item(today.plusDays(5)).dueLabel(today))
        assertEquals("просрочено на 1 день", item(today.minusDays(1)).dueLabel(today))
    }
}

/**
 * Индекс заголовка дня в плоском списке ленты/сетки — от него зависит,
 * докуда именно проскроллит автопрокрутка «открылись сразу на сегодня».
 */
class HeaderIndicesTest {

    private fun day(iso: String, lessonCount: Int) = DaySchedule(
        isoDate = iso,
        dayName = "",
        lessons = List(lessonCount) { i ->
            Lesson(number = i + 1, type = "Пр", subject = "Предмет", room = "101", teacher = "")
        },
    )

    @Test
    fun `индекс второго дня равен числу элементов первого плюс его собственный заголовок`() {
        val days = listOf(day("2026-09-21", lessonCount = 3), day("2026-09-22", lessonCount = 2))
        val indices = headerIndices(days)

        assertEquals(0, indices[LocalDate.of(2026, 9, 21)])
        // 1 заголовок + 3 пары первого дня = 4.
        assertEquals(4, indices[LocalDate.of(2026, 9, 22)])
    }

    @Test
    fun `день без пар не искажает индексы соседей`() {
        val days = listOf(
            day("2026-09-21", lessonCount = 2),
            day("2026-09-22", lessonCount = 0),
            day("2026-09-23", lessonCount = 1),
        )
        val indices = headerIndices(days)

        assertEquals(0, indices[LocalDate.of(2026, 9, 21)])
        assertEquals(3, indices[LocalDate.of(2026, 9, 22)])
        // Пустой день — заголовок и строка «Занятий нет»: 3 + 2 = 5.
        assertEquals(5, indices[LocalDate.of(2026, 9, 23)])
    }
}
