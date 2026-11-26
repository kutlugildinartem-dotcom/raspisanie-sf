package ru.uust.schedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.uust.schedule.domain.DaySchedule
import ru.uust.schedule.domain.Lesson
import ru.uust.schedule.ui.screens.fullWeek
import java.time.LocalDate

class FullWeekTest {

    private val monday = LocalDate.of(2026, 10, 19)

    private fun day(date: LocalDate, lessonCount: Int) = DaySchedule(
        isoDate = date.toString(),
        dayName = "",
        lessons = List(lessonCount) { i ->
            Lesson(number = i + 1, type = "Пр", subject = "Предмет", room = "101", teacher = "")
        },
    )

    @Test
    fun missingWeekdaysAreFilledAsEmpty() {
        val week = fullWeek(listOf(day(monday, 2), day(monday.plusDays(2), 1)), monday)

        assertEquals((0..5).map { monday.plusDays(it.toLong()).toString() }, week.map { it.isoDate })
        assertTrue(week[1].realLessons.isEmpty())
        assertEquals(2, week[0].realLessons.size)
    }

    @Test
    fun sundayShownOnlyWithLessons() {
        val sunday = monday.plusDays(6)
        assertEquals(6, fullWeek(listOf(day(monday, 1)), monday).size)
        assertEquals(sunday.toString(), fullWeek(listOf(day(monday, 1), day(sunday, 1)), monday).last().isoDate)
    }

    @Test
    fun selectedSundayIsShownEvenWithoutLessons() {
        val sunday = monday.plusDays(6)
        val week = fullWeek(listOf(day(monday, 1)), monday, includeDay = sunday)

        assertEquals(sunday.toString(), week.last().isoDate)
        assertTrue(week.last().realLessons.isEmpty())
    }

    @Test
    fun notLoadedWeekStaysEmpty() {
        assertTrue(fullWeek(emptyList(), monday).isEmpty())
    }
}
