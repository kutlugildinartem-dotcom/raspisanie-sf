package ru.uust.schedule.data.repo

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import ru.uust.schedule.data.local.AppDatabase
import ru.uust.schedule.data.local.DayEntity
import ru.uust.schedule.data.local.AttachmentEntity
import ru.uust.schedule.data.local.GroupEntity
import ru.uust.schedule.data.local.LessonRecordEntity
import ru.uust.schedule.data.local.RecordKey
import ru.uust.schedule.data.local.key
import ru.uust.schedule.data.local.SubjectNoteEntity
import ru.uust.schedule.data.prefs.SettingsStore
import ru.uust.schedule.data.remote.ScheduleApi
import ru.uust.schedule.data.remote.ScheduleException
import ru.uust.schedule.domain.DaySchedule
import ru.uust.schedule.domain.FACULTIES
import ru.uust.schedule.domain.Group
import ru.uust.schedule.domain.HomeworkItem
import ru.uust.schedule.domain.Lesson
import ru.uust.schedule.domain.ScheduleCategory
import ru.uust.schedule.domain.ScheduleEntry
import java.io.IOException
import java.time.LocalDate
import java.time.YearMonth
import java.util.concurrent.ConcurrentHashMap
import java.time.temporal.ChronoUnit

class ScheduleRepository(
    context: Context,
    private val api: ScheduleApi = ScheduleApi(),
) {
    private val db = AppDatabase.get(context)
    private val appContext = context.applicationContext
    private val settings = SettingsStore.get(context)
    private val json = Json { ignoreUnknownKeys = true }
    private val lessonsSerializer = ListSerializer(Lesson.serializer())

    private val syncLocks = ConcurrentHashMap<Int, Mutex>()

    // --- чтение ---

    /** Кешированный день. Сети не касается — этим пользуются виджеты. */
    suspend fun cachedDay(groupId: Int, date: LocalDate): DaySchedule? =
        withContext(Dispatchers.IO) {
            db.scheduleDao().day(groupId, date.toString())?.toDomain()
        }

    fun weekFlow(groupId: Int, monday: LocalDate): Flow<List<DaySchedule>> =
        db.scheduleDao()
            .daysBetweenFlow(groupId, monday.toString(), monday.plusDays(6).toString())
            .map { list -> list.map { it.toDomain() } }
            .distinctUntilChanged()

    suspend fun cachedWeek(groupId: Int, monday: LocalDate): List<DaySchedule> =
        withContext(Dispatchers.IO) {
            db.scheduleDao()
                .daysBetween(groupId, monday.toString(), monday.plusDays(6).toString())
                .map { it.toDomain() }
        }

    /**
     * Предметы группы: найденные в расписании плюс заведённые вручную.
     *
     * Ручные предметы остаются в списке, даже когда их нет ни в одной неделе
     * кеша — иначе заметка к редкому предмету исчезала бы вместе с ним.
     */
    suspend fun subjectsOf(groupId: Int): List<SubjectSummary> = withContext(Dispatchers.IO) {
        val days = db.scheduleDao().daysBetween(groupId, "0000-00-00", "9999-99-99")
        val fromSchedule = days.flatMap { it.toDomain().realLessons }
            .groupBy { it.subject }
            .map { (subject, lessons) ->
                SubjectSummary(
                    subject = subject,
                    teachers = lessons.mapNotNull { it.teacher.ifBlank { null } }.distinct(),
                    types = lessons.mapNotNull { it.type.ifBlank { null } }.distinct(),
                    rooms = lessons.mapNotNull { it.room.ifBlank { null } }.distinct(),
                    lessonCount = lessons.size,
                    custom = false,
                )
            }

        val notes = db.noteDao().notes(groupId)
        val hidden = notes.filter { it.hidden }.mapTo(mutableSetOf()) { it.subject }

        val known = fromSchedule.mapTo(mutableSetOf()) { it.subject }
        val manual = notes
            .filter { it.custom && !it.hidden && it.subject !in known }
            .map { note ->
                SubjectSummary(
                    subject = note.subject,
                    teachers = emptyList(),
                    types = emptyList(),
                    rooms = emptyList(),
                    lessonCount = 0,
                    custom = true,
                )
            }

        (fromSchedule + manual)
            .filter { it.subject !in hidden }
            .sortedBy { it.subject.lowercase() }
    }

    /**
     * Сколько пар в каждый день диапазона — для тепловой карты календаря.
     * Дни, которых нет в кеше, в карту не попадают: «нет данных» и «нет пар»
     * это разные вещи, и красить их одинаково нельзя.
     */
    suspend fun lessonCounts(groupId: Int, from: LocalDate, to: LocalDate): Map<LocalDate, Int> =
        withContext(Dispatchers.IO) {
            db.scheduleDao().daysBetween(groupId, from.toString(), to.toString())
                .mapNotNull { entity ->
                    val date = runCatching { LocalDate.parse(entity.isoDate) }.getOrNull()
                        ?: return@mapNotNull null
                    date to entity.toDomain().realLessons.size
                }
                .toMap()
        }

    /** Заводит предмет вручную. Возвращает false, если такой уже есть. */
    suspend fun addCustomSubject(groupId: Int, subject: String): Boolean =
        withContext(Dispatchers.IO) {
            val name = subject.trim()
            if (name.isEmpty()) return@withContext false
            if (db.noteDao().note(groupId, name) != null) return@withContext false
            db.noteDao().upsert(
                SubjectNoteEntity(
                    groupId = groupId,
                    subject = name,
                    custom = true,
                    updatedAt = System.currentTimeMillis(),
                )
            )
            true
        }

    // --- синхронизация ---

    suspend fun syncWeeks(
        groupId: Int,
        offsets: List<Int> = listOf(0, 1),
        entry: ScheduleEntry? = null,
    ): SyncResult =
        withContext(Dispatchers.IO) {
            if (groupId == 0) return@withContext SyncResult(0, emptyList(), emptySet())
            var saved = 0
            val changed = mutableSetOf<LocalDate>()
            val weekPublished = mutableSetOf<Int>()
            var failure: IOException? = null
            var scheduleFailure: ScheduleException? = null
            val lock = syncLocks.getOrPut(groupId) { Mutex() }

            for (offset in offsets.distinct()) {
                try {
                    lock.withLock {
                        val week = api.getWeek(entry?.id ?: groupId, offset, entry?.type ?: 2)
                        if (week.days.isEmpty()) {
                            throw ScheduleException("Сайт не вернул расписание")
                        }

                        val rows = week.days.map { day ->
                            DayEntity(
                                groupId = groupId,
                                isoDate = day.isoDate,
                                dayName = day.dayName,
                                lessonsJson = json.encodeToString(lessonsSerializer, day.lessons),
                                fetchedAt = System.currentTimeMillis(),
                            )
                        }
                        db.withTransaction {
                            val before = db.scheduleDao().daysBetween(
                                groupId, rows.minOf { it.isoDate }, rows.maxOf { it.isoDate },
                            ).associate { it.isoDate to it.toDomain().realLessons }
                            val firstPublication = before.isNotEmpty() &&
                                before.values.all { it.isEmpty() } &&
                                week.days.any { it.realLessons.isNotEmpty() }
                            db.scheduleDao().upsertDays(rows)
                            if (firstPublication && offset == 1) weekPublished += offset
                            else week.days.forEach { day ->
                                val previous = before[day.isoDate]
                                if (previous != null && previous != day.realLessons) {
                                    changed += LocalDate.parse(day.isoDate)
                                }
                            }
                        }
                        saved += rows.size
                    }
                } catch (error: IOException) {
                    failure = error
                    // Если соединения нет, следующие недели его не восстановят.
                    break
                } catch (error: ScheduleException) {
                    scheduleFailure = error
                }
            }

            val result = SyncResult(saved, changed.sorted(), weekPublished)
            if (entry == null) reportChanges(groupId, result)
            db.scheduleDao().pruneOlderThan(LocalDate.now().minusDays(30).toString())
            failure?.let { throw it }
            if (saved == 0) scheduleFailure?.let { throw it }
            result
        }

    private suspend fun reportChanges(groupId: Int, result: SyncResult) {
        if (result.changedDates.isEmpty() && result.weekPublishedOffsets.isEmpty()) return
        val s = settings.current()
        if (groupId != s.groupId) return
        val today = LocalDate.now()
        val upcoming = result.changedDates.filter { it >= today }
        if (s.notifyScheduleChanges && upcoming.isNotEmpty()) {
            ru.uust.schedule.work.LessonNotifier.showScheduleChanged(appContext, upcoming)
        }
        if (s.notifyNextWeekAdded && 1 in result.weekPublishedOffsets) {
            ru.uust.schedule.work.LessonNotifier.showNextWeekAdded(appContext)
        }
    }

    /** Догружает неделю, если её нет в кеше. */
    suspend fun ensureWeekLoaded(groupId: Int, monday: LocalDate, entry: ScheduleEntry?) {
        if (groupId == 0 || cachedWeek(groupId, monday).isNotEmpty()) return
        syncWeeks(groupId, listOf(weekOffset(monday)), entry)
    }

    /** Догружает недели для тепловой карты календаря. */
    suspend fun ensureMonthLoaded(groupId: Int, anyDayOfMonth: LocalDate, entry: ScheduleEntry?) {
        if (groupId == 0) return
        val month = YearMonth.from(anyDayOfMonth)
        val missing = generateSequence(mondayOf(month.atDay(1))) { it.plusWeeks(1) }
            .takeWhile { it <= month.atEndOfMonth() }
            .toList()
            .filter { cachedWeek(groupId, it).isEmpty() }
            .map(::weekOffset)
        if (missing.isNotEmpty()) syncWeeks(groupId, missing, entry)
    }

    suspend fun directory(category: ScheduleCategory): List<ScheduleEntry> = withContext(Dispatchers.IO) {
        val sections = api.getDirectorySections(category)
        val requests = Semaphore(4)
        coroutineScope {
            sections.map { (id, label) ->
                async { requests.withPermit { api.getDirectoryEntries(category, id, label) } }
            }.awaitAll().flatten().distinctBy { it.cacheId }.sortedBy { it.name.lowercase() }
        }
    }

    // --- справочник групп ---

    suspend fun ensureGroupsLoaded(force: Boolean = false) = withContext(Dispatchers.IO) {
        if (!force && db.groupDao().count() > 0) return@withContext
        val all = FACULTIES.flatMap { f ->
            runCatching { api.getGroups(f.id, f.name) }.getOrDefault(emptyList())
        }
        if (all.isNotEmpty()) {
            db.groupDao().insertAll(all.map { GroupEntity(it.id, it.name, it.facultyId, it.facultyName) })
        }
    }

    suspend fun allGroups(): List<Group> = withContext(Dispatchers.IO) {
        db.groupDao().all().map { Group(it.id, it.name, it.facultyId, it.facultyName) }
    }

    /** Учебные дни диапазона — для ленты, сетки и таймлайна. */
    suspend fun daysBetween(groupId: Int, from: LocalDate, to: LocalDate): List<DaySchedule> =
        withContext(Dispatchers.IO) {
            if (groupId == 0) return@withContext emptyList()
            db.scheduleDao().daysBetween(groupId, from.toString(), to.toString())
                .map { it.toDomain() }
        }

    // --- домашка и оценки ---

    suspend fun recordsFor(groupId: Int, date: LocalDate): Map<RecordKey, LessonRecordEntity> =
        withContext(Dispatchers.IO) {
            db.recordDao().forDate(groupId, date.toString()).associateBy { it.key }
        }

    suspend fun recordsBetween(
        groupId: Int,
        from: LocalDate,
        to: LocalDate,
    ): Map<RecordKey, LessonRecordEntity> = withContext(Dispatchers.IO) {
        db.recordDao().between(groupId, from.toString(), to.toString()).associateBy { it.key }
    }

    fun pendingHomeworkFlow(groupId: Int): Flow<List<LessonRecordEntity>> =
        db.recordDao().pendingFlow(groupId, LocalDate.now().toString())

    /**
     * Сохраняет домашку и оценку. Пустая запись удаляется, а не хранится:
     * иначе таблица копила бы строки от каждого открытого и закрытого окна.
     */
    suspend fun saveRecord(record: LessonRecordEntity) = withContext(Dispatchers.IO) {
        // Запись могла прийти из старой базы с номером 0 — уберём её, чтобы
        // не осталось призрака, который подхватывается запасным поиском.
        db.recordDao().delete(record.groupId, record.isoDate, record.subject, 0)
        if (record.isEmpty) {
            db.recordDao().delete(record.groupId, record.isoDate, record.subject, record.lessonNumber)
        } else {
            db.recordDao().upsert(record.copy(updatedAt = System.currentTimeMillis()))
        }
    }

    // --- список заданий и вложения ---

    /**
     * Все задания группы со сроками, отсортированные по сроку.
     *
     * Срок по умолчанию — следующая пара по этому же предмету после дня, когда
     * задали: именно так его и понимают, а заставлять выбирать дату каждый раз
     * значит мешать там, где ответ очевиден.
     */
    suspend fun homework(groupId: Int): List<HomeworkItem> = withContext(Dispatchers.IO) {
        if (groupId == 0) return@withContext emptyList()

        val records = db.recordDao().between(groupId, "0000-00-00", "9999-99-99")
            .filter { it.homework.isNotBlank() }
        if (records.isEmpty()) return@withContext emptyList()

        val attachmentCounts = db.attachmentDao().all(groupId)
            .groupingBy { RecordKey(it.isoDate, it.subject, it.lessonNumber) }
            .eachCount()

        val days = db.scheduleDao().daysBetween(groupId, "0000-00-00", "9999-99-99")
            .mapNotNull { entity ->
                val date = runCatching { LocalDate.parse(entity.isoDate) }.getOrNull()
                    ?: return@mapNotNull null
                date to entity.toDomain()
            }

        records.mapNotNull { record ->
            val lessonDate = runCatching { LocalDate.parse(record.isoDate) }.getOrNull()
                ?: return@mapNotNull null

            val due = record.dueDate.takeIf { it.isNotBlank() }
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
                ?: nextLessonDate(days, record.subject, lessonDate)
                ?: lessonDate.plusDays(7)

            HomeworkItem(
                subject = record.subject,
                text = record.homework,
                lessonDate = lessonDate,
                lessonNumber = record.lessonNumber,
                due = due,
                done = record.homeworkDone,
                attachments = attachmentCounts[record.key] ?: 0,
            )
        }.sortedWith(compareBy({ it.done }, { it.due }))
    }

    /** Ближайшая пара по предмету после [after] — естественный срок сдачи. */
    private fun nextLessonDate(
        days: List<Pair<LocalDate, DaySchedule>>,
        subject: String,
        after: LocalDate,
    ): LocalDate? = days
        .filter { (date, day) ->
            date > after && day.realLessons.any { it.subject == subject }
        }
        .minByOrNull { it.first }
        ?.first

    /**
     * Две ближайшие даты пары по предмету после [after] — «к следующей паре»
     * и «через пару» (то есть пропустив одну). Кеш смотрит на 60 дней вперёд:
     * этого хватает даже для предметов раз в две недели, а искать дальше
     * означало бы синхронно поднимать недели, которых ещё нет.
     */
    /**
     * Пара, к которой привязать домашку, добавленную из «Предметов»: последняя
     * по предмету не позже [today] (задание обычно дают на прошедшей паре),
     * а если их ещё не было — ближайшая следующая.
     */
    suspend fun referenceLesson(
        groupId: Int,
        subject: String,
        today: LocalDate,
    ): Pair<LocalDate, Lesson>? = withContext(Dispatchers.IO) {
        val days = db.scheduleDao().daysBetween(groupId, "0000-00-00", "9999-99-99")
            .mapNotNull { entity ->
                val date = runCatching { LocalDate.parse(entity.isoDate) }.getOrNull()
                    ?: return@mapNotNull null
                val lessons = entity.toDomain().realLessons.filter { it.subject == subject }
                if (lessons.isEmpty()) null else date to lessons
            }
        days.filter { it.first <= today }.maxByOrNull { it.first }
            ?.let { (date, lessons) -> date to lessons.last() }
            ?: days.filter { it.first > today }.minByOrNull { it.first }
                ?.let { (date, lessons) -> date to lessons.first() }
    }

    suspend fun upcomingLessonDates(
        groupId: Int,
        subject: String,
        after: LocalDate,
    ): List<LocalDate> = withContext(Dispatchers.IO) {
        db.scheduleDao().daysBetween(groupId, after.toString(), after.plusDays(60).toString())
            .mapNotNull { entity ->
                val date = runCatching { LocalDate.parse(entity.isoDate) }.getOrNull()
                    ?: return@mapNotNull null
                if (date <= after) return@mapNotNull null
                if (entity.toDomain().realLessons.none { it.subject == subject }) return@mapNotNull null
                date
            }
            .sorted()
            .take(2)
    }

    suspend fun attachments(
        groupId: Int,
        date: LocalDate,
        subject: String,
        lessonNumber: Int,
    ): List<AttachmentEntity> = withContext(Dispatchers.IO) {
        db.attachmentDao().forLesson(groupId, date.toString(), subject, lessonNumber)
    }

    suspend fun addAttachment(attachment: AttachmentEntity) = withContext(Dispatchers.IO) {
        db.attachmentDao().upsert(attachment.copy(addedAt = System.currentTimeMillis()))
    }

    suspend fun removeAttachment(groupId: Int, uri: String) = withContext(Dispatchers.IO) {
        db.attachmentDao().delete(groupId, uri)
    }

    // --- заметки ---

    fun notesFlow(groupId: Int): Flow<Map<String, SubjectNoteEntity>> =
        db.noteDao().notesFlow(groupId).map { list -> list.associateBy { it.subject } }

    suspend fun note(groupId: Int, subject: String): SubjectNoteEntity? =
        withContext(Dispatchers.IO) { db.noteDao().note(groupId, subject) }

    suspend fun notes(groupId: Int): Map<String, SubjectNoteEntity> =
        withContext(Dispatchers.IO) { db.noteDao().notes(groupId).associateBy { it.subject } }

    suspend fun saveNote(note: SubjectNoteEntity) = withContext(Dispatchers.IO) {
        db.noteDao().upsert(note.copy(updatedAt = System.currentTimeMillis()))
    }

    /**
     * Убирает предмет из списка.
     *
     * Заведённый вручную удаляется совсем, пришедший с сайта помечается
     * скрытым: удалить его по-настоящему нельзя, он вернётся с ближайшей
     * синхронизацией.
     */
    suspend fun removeSubject(groupId: Int, subject: String) = withContext(Dispatchers.IO) {
        val existing = db.noteDao().note(groupId, subject)
        if (existing != null && existing.custom) {
            db.noteDao().delete(groupId, subject)
        } else {
            db.noteDao().upsert(
                SubjectNoteEntity(
                    groupId = groupId,
                    subject = subject,
                    hidden = true,
                    updatedAt = System.currentTimeMillis(),
                )
            )
        }
    }

    suspend fun deleteNote(groupId: Int, subject: String) = withContext(Dispatchers.IO) {
        db.noteDao().delete(groupId, subject)
    }

    private fun DayEntity.toDomain() = DaySchedule(
        isoDate = isoDate,
        dayName = dayName,
        lessons = runCatching { json.decodeFromString(lessonsSerializer, lessonsJson) }
            .getOrDefault(emptyList()),
    )

    companion object {
        fun mondayOf(date: LocalDate): LocalDate =
            date.minusDays((date.dayOfWeek.value - 1).toLong())

        fun weekOffset(date: LocalDate): Int =
            ChronoUnit.WEEKS.between(mondayOf(LocalDate.now()), mondayOf(date)).toInt()

        @Volatile private var instance: ScheduleRepository? = null

        fun get(context: Context): ScheduleRepository = instance ?: synchronized(this) {
            instance ?: ScheduleRepository(context.applicationContext).also { instance = it }
        }
    }
}

/**
 * Итог одного [ScheduleRepository.syncWeeks].
 *
 * [changedDates] — дни, где расписание было и раньше, но стало другим (реальная
 * правка сайтом). [weekPublishedOffsets] — недели, которые были в кеше пустыми
 * и в этот раз впервые получили пары (первая публикация, не правка).
 */
data class SyncResult(
    val savedDays: Int,
    val changedDates: List<LocalDate>,
    val weekPublishedOffsets: Set<Int>,
)

data class SubjectSummary(
    val subject: String,
    val teachers: List<String>,
    val types: List<String>,
    val rooms: List<String>,
    val lessonCount: Int,
    /** Заведён вручную: такой предмет можно удалить насовсем. */
    val custom: Boolean = false,
)
