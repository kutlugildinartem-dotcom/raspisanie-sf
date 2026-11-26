package ru.uust.schedule.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import ru.uust.schedule.data.local.AttachmentEntity
import ru.uust.schedule.data.local.LessonRecordEntity
import ru.uust.schedule.data.local.RecordKey
import ru.uust.schedule.data.local.SubjectNoteEntity
import ru.uust.schedule.data.prefs.AppSettings
import ru.uust.schedule.data.prefs.AppTheme
import ru.uust.schedule.data.prefs.ScheduleLayout
import ru.uust.schedule.data.prefs.SettingsStore
import ru.uust.schedule.data.repo.ScheduleRepository
import ru.uust.schedule.data.remote.ReleaseInfo
import ru.uust.schedule.data.repo.SubjectSummary
import ru.uust.schedule.data.update.UpdateManager
import ru.uust.schedule.data.update.UpdateState
import ru.uust.schedule.domain.DayLogic
import ru.uust.schedule.domain.DaySchedule
import ru.uust.schedule.domain.Group
import ru.uust.schedule.domain.HomeworkItem
import ru.uust.schedule.domain.ScheduleCategory
import ru.uust.schedule.domain.ScheduleEntry
import ru.uust.schedule.widget.WidgetUpdater
import ru.uust.schedule.work.SyncScheduler
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth

class ScheduleViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = ScheduleRepository.get(app)
    private val store = SettingsStore.get(app)

    val settings: StateFlow<AppSettings> = store.settings
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    private val _selectedDate = MutableStateFlow(LocalDate.now())
    val selectedDate: StateFlow<LocalDate> = _selectedDate.asStateFlow()

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val _externalSchedule = MutableStateFlow<ScheduleEntry?>(null)
    val externalSchedule = _externalSchedule.asStateFlow()
    private val _pickerOpen = MutableStateFlow(false)
    val pickerOpen = _pickerOpen.asStateFlow()

    private var dateInitialized = false
    private var refreshJob: Job? = null
    private var refreshingId = 0
    private var calendarJob: Job? = null
    private val directories = mutableMapOf<ScheduleCategory, List<ScheduleEntry>>()

    init {
        viewModelScope.launch {
            settings.collect { s ->
                if (!dateInitialized && s.groupId != 0) {
                    dateInitialized = true
                    if (_externalSchedule.value == null) {
                        _selectedDate.value = DayLogic.defaultDate(LocalDateTime.now(), s.switchHour)
                        refresh(silent = true)
                    }
                }
            }
        }
        viewModelScope.launch {
            val groupIds = settings.map { it.groupId }.distinctUntilChanged()
            combine(groupIds, _selectedDate, _externalSchedule) { groupId, date, entry ->
                Triple(entry?.cacheId ?: groupId, date, entry)
            }.collectLatest { (id, date, entry) ->
                if (id == 0) return@collectLatest
                val monday = ScheduleRepository.mondayOf(date)
                loadDay(id, date)
                coroutineScope {
                    launch {
                        try {
                            repo.ensureWeekLoaded(id, monday, entry)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            if (_ui.value.weekDays.isEmpty()) {
                                _ui.value = _ui.value.copy(error = "Не удалось загрузить расписание")
                            }
                        }
                    }
                    repo.weekFlow(id, monday).collect { days ->
                        _ui.value = _ui.value.copy(
                            day = days.firstOrNull { it.isoDate == date.toString() },
                            weekDays = days,
                        )
                        if (_ui.value.calendarOpen) loadCounts(id, _ui.value.calendarMonth)
                    }
                }
            }
        }
    }

    private suspend fun loadDay(id: Int, date: LocalDate) {
        if (id == 0) return
        val monday = ScheduleRepository.mondayOf(date)
        val days = repo.cachedWeek(id, monday)
        val notes = if (id > 0) repo.notes(id) else emptyMap()
        val records = if (id > 0) repo.recordsFor(id, date) else emptyMap()
        val rangeRecords = if (id > 0) {
            repo.recordsBetween(id, monday.minusWeeks(1), monday.plusWeeks(2))
        } else emptyMap()
        if (id != visibleScheduleId() || date != _selectedDate.value) return
        _ui.value = _ui.value.copy(
            day = days.firstOrNull { it.isoDate == date.toString() },
            notes = notes,
            records = records,
            weekMonday = monday,
            weekDays = days,
            rangeRecords = rangeRecords,
        )
    }

    private fun visibleScheduleId(): Int = _externalSchedule.value?.cacheId ?: settings.value.groupId

    /**
     * Листание недели в «Ленте» и «Двух колонках».
     *
     * Двигает саму [_selectedDate], а не отдельное поле недели: раньше неделя
     * хранилась параллельно и любое сохранение (оценка, ДЗ, заметка) вызывало
     * [loadDay] от устаревшей даты и откатывало экран на прошлую неделю.
     * Одна дата — один источник правды, откатывать больше нечему.
     */
    fun shiftWeek(delta: Int) {
        _selectedDate.value = DayLogic.skipSunday(_selectedDate.value.plusWeeks(delta.toLong()))
    }

    fun shiftDay(delta: Int) {
        _selectedDate.value = DayLogic.shift(_selectedDate.value, delta)
    }

    fun jumpToDefault() {
        _selectedDate.value = DayLogic.defaultDate(LocalDateTime.now(), settings.value.switchHour)
    }

    fun selectDate(date: LocalDate) {
        _selectedDate.value = date
    }

    fun pickCalendarDate(date: LocalDate) {
        selectDate(date)
        _ui.value = _ui.value.copy(
            calendarOpen = false,
            dateScrollRequest = _ui.value.dateScrollRequest + 1,
        )
    }

    private val _openScheduleRequests = kotlinx.coroutines.flow.MutableStateFlow(0)
    /** Растёт на 1 при каждом переходе на дату из уведомления — экран переключается на расписание. */
    val openScheduleRequests: StateFlow<Int> = _openScheduleRequests

    /**
     * Открыть расписание на [date] по нажатию на уведомление. Дата помечается
     * выбранной, иначе при холодном старте её перезаписал бы день по умолчанию,
     * который ставится, когда подгружаются настройки.
     */
    fun openDateFromNotification(date: LocalDate) {
        dateInitialized = true
        _externalSchedule.value = null
        _pickerOpen.value = false
        pickCalendarDate(date)
        _openScheduleRequests.value += 1
    }

    fun refresh(silent: Boolean = false) =
        refreshSchedule(visibleScheduleId(), _externalSchedule.value, silent)

    private fun refreshSchedule(id: Int, entry: ScheduleEntry?, silent: Boolean) {
        if (id == 0 || (refreshingId == id && refreshJob?.isActive == true)) return
        refreshJob?.cancel()
        refreshingId = id
        refreshJob = viewModelScope.launch {
            val showLoading = !silent || _ui.value.weekDays.isEmpty()
            _ui.value = _ui.value.copy(loading = showLoading, error = null)
            try {
                val visibleWeek = ScheduleRepository.weekOffset(_selectedDate.value)
                repo.syncWeeks(id, listOf(visibleWeek, 0, 1), entry)
                if (entry == null) {
                    WidgetUpdater.updateAll(getApplication())
                    if (store.current().notificationsEnabled) {
                        ru.uust.schedule.work.LessonNotifier.rescheduleToday(getApplication())
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!silent || _ui.value.weekDays.isEmpty()) {
                    _ui.value = _ui.value.copy(error = error.message ?: "Не удалось загрузить расписание")
                }
            } finally {
                if (refreshingId == id) _ui.value = _ui.value.copy(loading = false)
            }
        }
    }

    // --- выбор расписания ---

    suspend fun groups(): List<Group> {
        repo.ensureGroupsLoaded()
        return repo.allGroups()
    }

    suspend fun directory(category: ScheduleCategory): List<ScheduleEntry> =
        directories[category] ?: repo.directory(category).also { directories[category] = it }

    fun chooseGroup(group: Group) {
        viewModelScope.launch {
            store.update { current ->
                val previous = current.groupId.takeIf { it != 0 }?.let {
                    Group(it, current.groupName, 0, "")
                }
                val recent = (listOf(group) + current.recentGroups + listOfNotNull(previous))
                    .distinctBy { it.id }.take(8)
                current.copy(groupId = group.id, groupName = group.name, onboarded = true, recentGroups = recent)
            }
            dateInitialized = true
            _externalSchedule.value = null
            resetVisibleSchedule(settings.value.switchHour)
            _pickerOpen.value = false
            refreshSchedule(group.id, entry = null, silent = true)
            SyncScheduler.schedule(getApplication())
        }
    }

    fun chooseSchedule(entry: ScheduleEntry) {
        dateInitialized = true
        _externalSchedule.value = entry
        resetVisibleSchedule(settings.value.switchHour)
        _pickerOpen.value = false
        refresh(silent = true)
    }

    private fun resetVisibleSchedule(switchHour: Int) {
        calendarJob?.cancel()
        _ui.value = UiState()
        _selectedDate.value = DayLogic.defaultDate(LocalDateTime.now(), switchHour)
    }

    // --- обновления ---

    val updateState: StateFlow<UpdateState> = UpdateManager.state

    /** Тихая проверка при запуске: баннер появляется, только если версия новее. */
    fun checkForUpdates(silent: Boolean = true) {
        viewModelScope.launch { UpdateManager.check(getApplication(), silent) }
    }

    fun installUpdate(release: ReleaseInfo) {
        viewModelScope.launch { UpdateManager.downloadAndInstall(getApplication(), release) }
    }

    fun dismissUpdate() = UpdateManager.dismiss(getApplication())

    fun changeGroup() { _pickerOpen.value = true }

    fun dismissPicker() { _pickerOpen.value = false }

    // --- тема ---

    fun updateTheme(theme: AppTheme) {
        viewModelScope.launch {
            store.update { it.copy(theme = theme) }
            WidgetUpdater.updateAll(getApplication())
        }
    }

    fun updateSwitchHour(hour: Int) {
        viewModelScope.launch {
            store.update { it.copy(switchHour = hour.coerceIn(0, 23)) }
            WidgetUpdater.updateAll(getApplication())
        }
    }

    fun updateNotifications(enabled: Boolean, minutesBefore: Int) {
        viewModelScope.launch {
            store.update { it.copy(notificationsEnabled = enabled, notifyMinutesBefore = minutesBefore) }
            SyncScheduler.schedule(getApplication())
            // Без этого включение тумблера ставило будильники только на следующий
            // тик фоновой задачи (до получаса) — сегодняшние пары могли остаться без напоминания.
            ru.uust.schedule.work.LessonNotifier.rescheduleToday(getApplication())
        }
    }

    fun updateHomeworkReminder(enabled: Boolean, hour: Int) {
        viewModelScope.launch {
            store.update { it.copy(homeworkReminder = enabled, homeworkReminderHour = hour.coerceIn(0, 23)) }
            ru.uust.schedule.work.HomeworkReminder.scheduleNow(getApplication())
        }
    }

    /** Включает или выключает напоминание за [days] дней до срока (1, 2 или 3). */
    fun toggleHomeworkReminderDays(days: Int) {
        viewModelScope.launch {
            store.update { s ->
                val set = s.homeworkReminderDays.toMutableSet()
                if (!set.add(days)) set.remove(days)
                // Совсем без вариантов напоминание теряет смысл — для этого есть тумблер.
                if (set.isEmpty()) s else s.copy(homeworkReminderDays = set.sorted())
            }
        }
    }

    fun updateShowTimeRange(show: Boolean) {
        viewModelScope.launch {
            store.update { it.copy(showTimeRange = show) }
            WidgetUpdater.updateAll(getApplication())
        }
    }

    /** Задание, которое нужно открыть по нажатию на уведомление. */
    data class HomeworkTarget(val subject: String, val lessonDate: LocalDate, val lessonNumber: Int)

    private val _openHomework = kotlinx.coroutines.flow.MutableStateFlow<HomeworkTarget?>(null)
    val openHomework: kotlinx.coroutines.flow.StateFlow<HomeworkTarget?> = _openHomework

    fun requestOpenHomework(target: HomeworkTarget) {
        _openHomework.value = target
    }

    fun consumeOpenHomework() {
        _openHomework.value = null
    }

    fun updateExtraNotifications(scheduleChanges: Boolean, nextWeekAdded: Boolean) {
        viewModelScope.launch {
            store.update {
                it.copy(notifyScheduleChanges = scheduleChanges, notifyNextWeekAdded = nextWeekAdded)
            }
        }
    }

    // --- предметы и заметки ---

    fun loadSubjects(onResult: (List<SubjectSummary>) -> Unit) {
        viewModelScope.launch { onResult(repo.subjectsOf(settings.value.groupId)) }
    }

    fun notesFlow() = repo.notesFlow(settings.value.groupId)

    fun saveNote(
        subject: String,
        text: String,
        hue: Int,
        custom: Boolean = false,
        teacherFull: String = "",
    ) {
        viewModelScope.launch {
            repo.saveNote(
                SubjectNoteEntity(
                    groupId = settings.value.groupId,
                    subject = subject,
                    note = text,
                    hue = hue,
                    custom = custom,
                    teacherFull = teacherFull,
                )
            )
            loadDay(settings.value.groupId, _selectedDate.value)
            WidgetUpdater.updateAll(getApplication())
        }
    }

    fun addSubject(name: String, onDone: () -> Unit) {
        viewModelScope.launch {
            repo.addCustomSubject(settings.value.groupId, name)
            onDone()
        }
    }

    fun deleteSubject(subject: String, onDone: () -> Unit) {
        viewModelScope.launch {
            repo.removeSubject(settings.value.groupId, subject)
            loadDay(settings.value.groupId, _selectedDate.value)
            WidgetUpdater.updateAll(getApplication())
            onDone()
        }
    }

    // --- домашка и оценки ---

    fun saveRecord(
        date: LocalDate,
        subject: String,
        lessonNumber: Int,
        homework: String,
        done: Boolean,
        grade: Int,
        dueDate: String = "",
    ) {
        viewModelScope.launch {
            repo.saveRecord(
                LessonRecordEntity(
                    groupId = settings.value.groupId,
                    isoDate = date.toString(),
                    subject = subject,
                    lessonNumber = lessonNumber,
                    homework = homework,
                    homeworkDone = done,
                    grade = grade,
                    dueDate = dueDate,
                )
            )
            loadDay(settings.value.groupId, _selectedDate.value)
            WidgetUpdater.updateAll(getApplication())
        }
    }

    fun loadHomework(onResult: (List<HomeworkItem>) -> Unit) {
        viewModelScope.launch { onResult(repo.homework(settings.value.groupId)) }
    }

    /** Галочка в списке заданий: меняем только признак выполнения, остальное не трогаем. */
    fun toggleHomeworkDone(item: HomeworkItem, onDone: () -> Unit) {
        viewModelScope.launch {
            val groupId = settings.value.groupId
            val existing = repo.recordsFor(groupId, item.lessonDate)[
                RecordKey(item.lessonDate.toString(), item.subject, item.lessonNumber)
            ] ?: return@launch

            repo.saveRecord(existing.copy(homeworkDone = !existing.homeworkDone))
            loadDay(groupId, _selectedDate.value)
            WidgetUpdater.updateAll(getApplication())
            onDone()
        }
    }

    /** Даты двух ближайших пар по предмету — для подсказок «к следующей» / «через пару». */
    /**
     * Куда записать новое задание по предмету из вкладки «Предметы».
     *
     * Обычно — на последнюю прошедшую пару. Если там уже есть задание, новое
     * не должно его затирать: тогда берём отдельную запись на сегодня
     * (номер 0 — «без пары»), она так же попадает в «Задания» и под сегодняшнюю
     * пару по этому предмету, если она есть.
     */
    fun openSubjectHomework(
        subject: String,
        onResult: (LocalDate, ru.uust.schedule.domain.Lesson, LessonRecordEntity?) -> Unit,
    ) {
        viewModelScope.launch {
            val groupId = settings.value.groupId
            val today = LocalDate.now()
            val ref = repo.referenceLesson(groupId, subject, today)

            if (ref != null) {
                val (date, lesson) = ref
                val records = repo.recordsFor(groupId, date)
                val existing = records[RecordKey(date.toString(), subject, lesson.number)]
                    ?: records[RecordKey(date.toString(), subject, 0)]
                if (existing == null || existing.homework.isBlank()) {
                    onResult(date, lesson, existing)
                    return@launch
                }
            }

            val blank = ru.uust.schedule.domain.Lesson(
                number = 0, type = "", subject = subject, room = "", teacher = "",
            )
            val todayRecord = repo.recordsFor(groupId, today)[RecordKey(today.toString(), subject, 0)]
            onResult(today, blank, todayRecord)
        }
    }

    fun loadUpcomingLessonDates(subject: String, after: LocalDate, onResult: (List<LocalDate>) -> Unit) {
        viewModelScope.launch {
            onResult(repo.upcomingLessonDates(settings.value.groupId, subject, after))
        }
    }

    fun loadAttachments(date: LocalDate, subject: String, lessonNumber: Int) {
        viewModelScope.launch {
            _ui.value = _ui.value.copy(
                attachments = repo.attachments(settings.value.groupId, date, subject, lessonNumber),
            )
        }
    }

    fun attachFile(
        date: LocalDate,
        subject: String,
        lessonNumber: Int,
        uri: String,
        name: String,
    ) {
        viewModelScope.launch {
            repo.addAttachment(
                AttachmentEntity(
                    groupId = settings.value.groupId,
                    isoDate = date.toString(),
                    subject = subject,
                    lessonNumber = lessonNumber,
                    uri = uri,
                    name = name,
                )
            )
            loadAttachments(date, subject, lessonNumber)
        }
    }

    fun detachFile(date: LocalDate, subject: String, lessonNumber: Int, uri: String) {
        viewModelScope.launch {
            repo.removeAttachment(settings.value.groupId, uri)
            loadAttachments(date, subject, lessonNumber)
        }
    }

    fun updateWidgetTextScale(scale: Float) {
        viewModelScope.launch {
            store.update { it.copy(widgetTextScale = scale) }
            WidgetUpdater.updateAll(getApplication())
        }
    }

    fun updateLayout(layout: ScheduleLayout) {
        viewModelScope.launch { store.update { it.copy(layout = layout) } }
    }

    // --- календарь ---

    /** Открыть или закрыть месяц. При открытии догружаются недостающие недели. */
    fun toggleCalendar() {
        val opening = !_ui.value.calendarOpen
        _ui.value = _ui.value.copy(calendarOpen = opening)
        if (opening) showMonth(YearMonth.from(_selectedDate.value))
    }

    fun showMonth(month: YearMonth) {
        _ui.value = _ui.value.copy(calendarMonth = month)
        val id = visibleScheduleId()
        if (id == 0) return
        val entry = _externalSchedule.value
        calendarJob?.cancel()
        calendarJob = viewModelScope.launch {
            loadCounts(id, month)
            try {
                repo.ensureMonthLoaded(id, month.atDay(1), entry)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Keep the previously loaded days available if the site is unreachable.
            }
            loadCounts(id, month)
        }
    }

    private suspend fun loadCounts(id: Int, month: YearMonth) {
        val counts = repo.lessonCounts(id, month.atDay(1), month.atEndOfMonth())
        if (id != visibleScheduleId() || month != _ui.value.calendarMonth) return
        _ui.value = _ui.value.copy(lessonCounts = counts)
    }

    data class UiState(
        val day: DaySchedule? = null,
        val notes: Map<String, SubjectNoteEntity> = emptyMap(),
        val loading: Boolean = false,
        val error: String? = null,
        val records: Map<RecordKey, LessonRecordEntity> = emptyMap(),
        val weekDays: List<DaySchedule> = emptyList(),
        val weekMonday: LocalDate = ScheduleRepository.mondayOf(LocalDate.now()),
        val rangeRecords: Map<RecordKey, LessonRecordEntity> = emptyMap(),
        val attachments: List<AttachmentEntity> = emptyList(),
        val calendarOpen: Boolean = false,
        val dateScrollRequest: Int = 0,
        val calendarMonth: YearMonth = YearMonth.now(),
        val lessonCounts: Map<LocalDate, Int> = emptyMap(),
    )
}
