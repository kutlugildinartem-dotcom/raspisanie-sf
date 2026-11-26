package ru.uust.schedule

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import ru.uust.schedule.ui.ScheduleViewModel
import ru.uust.schedule.ui.components.AppBackground
import ru.uust.schedule.ui.screens.NavBar
import ru.uust.schedule.ui.screens.HomeworkScreen
import ru.uust.schedule.ui.screens.OnboardingScreen
import ru.uust.schedule.ui.screens.ScheduleScreen
import ru.uust.schedule.ui.screens.SettingsScreen
import ru.uust.schedule.ui.screens.SubjectsScreen
import ru.uust.schedule.ui.screens.Tab
import ru.uust.schedule.ui.theme.UustTheme
import ru.uust.schedule.work.SyncScheduler

class MainActivity : ComponentActivity() {

    private val vm: ScheduleViewModel by viewModels()

    /**
     * На Android 13+ уведомления требуют разрешения во время работы.
     * Спрашиваем один раз при старте, а не в момент включения тумблера:
     * иначе диалог всплывал бы поверх настроек и сбивал прокрутку.
     */
    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        SyncScheduler.schedule(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        handleHomeworkIntent(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    vm.refresh(silent = true)
                    delay(45_000L)
                }
            }
        }

        setContent {
            val settings by vm.settings.collectAsStateWithLifecycle()
            val pickerOpen by vm.pickerOpen.collectAsStateWithLifecycle()
            val external by vm.externalSchedule.collectAsStateWithLifecycle()

            UustTheme(theme = settings.theme) {
                Box(Modifier.fillMaxSize()) {
                    AppBackground {
                        when {
                            pickerOpen -> OnboardingScreen(vm)
                            settings.groupId != 0 -> MainShell(vm)
                            external != null -> ScheduleScreen(vm)
                            else -> OnboardingScreen(vm)
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        handleHomeworkIntent(intent)
    }

    /** Нажатие на напоминание о домашке открывает окно этого задания. */
    private fun handleHomeworkIntent(intent: android.content.Intent?) {
        intent?.getStringExtra(ru.uust.schedule.work.LessonNotifier.EXTRA_OPEN_DATE)
            ?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() }
            ?.let { date ->
                vm.openDateFromNotification(date)
                intent.removeExtra(ru.uust.schedule.work.LessonNotifier.EXTRA_OPEN_DATE)
                return
            }
        val subject = intent?.getStringExtra(ru.uust.schedule.work.HomeworkReminder.EXTRA_SUBJECT) ?: return
        val date = intent.getStringExtra(ru.uust.schedule.work.HomeworkReminder.EXTRA_LESSON_DATE)
            ?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() } ?: return
        val number = intent.getIntExtra(ru.uust.schedule.work.HomeworkReminder.EXTRA_LESSON_NUMBER, 0)
        vm.requestOpenHomework(ScheduleViewModel.HomeworkTarget(subject, date, number))
        // Иначе при повороте экрана то же окно открывалось бы снова.
        intent.removeExtra(ru.uust.schedule.work.HomeworkReminder.EXTRA_SUBJECT)
    }

    override fun onResume() {
        super.onResume()
        vm.checkForUpdates(silent = true)
        ru.uust.schedule.widget.WidgetUpdater.updateAll(this)
    }
}

@Composable
private fun MainShell(vm: ScheduleViewModel) {
    var tab by remember { mutableStateOf(Tab.Schedule) }
    val openHomework by vm.openHomework.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(openHomework) {
        if (openHomework != null) tab = Tab.Homework
    }
    val openScheduleRequests by vm.openScheduleRequests.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(openScheduleRequests) {
        if (openScheduleRequests > 0) tab = Tab.Schedule
    }

    Scaffold(
        containerColor = Color.Transparent,
        contentColor = Color.Transparent,
        bottomBar = { NavBar(current = tab, onSelect = { tab = it }) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(bottom = padding.calculateBottomPadding())) {
            AnimatedVisibility(
                visible = tab == Tab.Schedule,
                enter = fadeIn() + slideInVertically { it / 12 },
                exit = fadeOut() + slideOutVertically { -it / 12 },
            ) { ScheduleScreen(vm) }

            AnimatedVisibility(
                visible = tab == Tab.Homework,
                enter = fadeIn() + slideInVertically { it / 12 },
                exit = fadeOut() + slideOutVertically { -it / 12 },
            ) { HomeworkScreen(vm) }

            AnimatedVisibility(
                visible = tab == Tab.Subjects,
                enter = fadeIn() + slideInVertically { it / 12 },
                exit = fadeOut() + slideOutVertically { -it / 12 },
            ) { SubjectsScreen(vm) }

            AnimatedVisibility(
                visible = tab == Tab.Settings,
                enter = fadeIn() + slideInVertically { it / 12 },
                exit = fadeOut() + slideOutVertically { -it / 12 },
            ) { SettingsScreen(vm) }
        }
    }
}
