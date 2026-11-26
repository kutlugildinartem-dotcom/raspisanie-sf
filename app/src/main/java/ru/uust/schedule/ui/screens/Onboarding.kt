package ru.uust.schedule.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.School
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.activity.compose.BackHandler
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import ru.uust.schedule.domain.FACULTIES
import ru.uust.schedule.domain.Group
import ru.uust.schedule.domain.ScheduleCategory
import ru.uust.schedule.domain.ScheduleEntry
import ru.uust.schedule.ui.ScheduleViewModel
import ru.uust.schedule.ui.components.Card
import ru.uust.schedule.ui.theme.LocalPalette

private const val RECENT_GROUPS = 0

@Composable
fun OnboardingScreen(vm: ScheduleViewModel) {
    val palette = LocalPalette.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val external by vm.externalSchedule.collectAsStateWithLifecycle()
    BackHandler(enabled = settings.groupId != 0 || external != null, onBack = vm::dismissPicker)

    val currentGroup = settings.groupId.takeIf { it != 0 }?.let {
        Group(it, settings.groupName, RECENT_GROUPS, "")
    }
    val recent = settings.recentGroups.ifEmpty { listOfNotNull(currentGroup) }
    var query by remember { mutableStateOf("") }
    var facultyId by remember { mutableStateOf(
        if (recent.isEmpty()) FACULTIES.first().id else RECENT_GROUPS,
    ) }
    var category by remember { mutableStateOf<ScheduleCategory?>(null) }
    var groups by remember { mutableStateOf(emptyList<Group>()) }
    var directory by remember { mutableStateOf(emptyList<ScheduleEntry>()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf(false) }
    var request by remember { mutableStateOf(0) }

    val selectedCategory = category
    LaunchedEffect(selectedCategory, request) {
        loading = true
        error = false
        directory = emptyList()
        try {
            if (selectedCategory == null) groups = vm.groups()
            else directory = vm.directory(selectedCategory)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = true
        } finally {
            loading = false
        }
    }

    val search = query.trim()
    val visibleGroups = when {
        selectedCategory != null -> emptyList()
        search.isNotEmpty() -> groups.filter { it.name.contains(search, ignoreCase = true) }
        facultyId == RECENT_GROUPS -> recent
        else -> groups.filter { it.facultyId == facultyId }
    }
    val visibleEntries = directory.filter {
        it.category == selectedCategory && it.name.contains(search, ignoreCase = true)
    }
    val showLoading = loading && !(category == null && facultyId == RECENT_GROUPS && search.isEmpty())

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp)
            .padding(top = 64.dp, bottom = 16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.tint(0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.School, null, tint = palette.accent, modifier = Modifier.size(24.dp))
            }
            Spacer(Modifier.width(14.dp))
            Column {
                Text(
                    if (settings.groupId == 0) "Какая у вас группа?" else "Выбор расписания",
                    style = MaterialTheme.typography.displaySmall,
                    color = palette.textPrimary,
                )
                Text(
                    "Расписание СФ УУНиТ",
                    style = MaterialTheme.typography.bodyMedium,
                    color = palette.textMuted,
                )
            }
        }

        Spacer(Modifier.height(22.dp))

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth(),
            placeholder = {
                val hint = when (selectedCategory) {
                    ScheduleCategory.Teachers -> "Фамилия преподавателя"
                    ScheduleCategory.Rooms -> "Номер кабинета"
                    null -> "Например, ПМИ21"
                }
                Text(hint, color = palette.textMuted)
            },
            leadingIcon = { Icon(Icons.Rounded.Search, null, tint = palette.accent) },
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = palette.accent,
                unfocusedBorderColor = palette.divider,
                focusedContainerColor = palette.surface,
                unfocusedContainerColor = palette.surface,
                focusedTextColor = palette.textPrimary,
                unfocusedTextColor = palette.textPrimary,
                cursorColor = palette.accent,
            ),
        )

        if (search.isEmpty()) {
            Spacer(Modifier.height(14.dp))
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (recent.isNotEmpty()) {
                    item {
                        FacultyChip("Недавние", selectedCategory == null && facultyId == RECENT_GROUPS) {
                            category = null
                            facultyId = RECENT_GROUPS
                        }
                    }
                }
                items(ScheduleCategory.entries) { directoryType ->
                    FacultyChip(directoryType.title, selectedCategory == directoryType) {
                        category = directoryType
                    }
                }
                items(FACULTIES) { faculty ->
                    FacultyChip(faculty.name, selectedCategory == null && faculty.id == facultyId) {
                        category = null
                        facultyId = faculty.id
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        when {
            showLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = palette.accent)
            }

            visibleGroups.isEmpty() && visibleEntries.isEmpty() ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        if (error) "Не удалось загрузить список · нажмите, чтобы повторить"
                        else if (search.isEmpty()) "Список пуст" else "Ничего не нашлось",
                        modifier = if (error) Modifier.clickable { request += 1 } else Modifier,
                        style = MaterialTheme.typography.bodyLarge,
                        color = palette.textMuted,
                    )
                }

            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(visibleGroups, key = { it.id }) { group ->
                    val detail = group.facultyName.takeIf { search.isNotEmpty() }
                    PickerRow(group.name, detail) { vm.chooseGroup(group) }
                }
                items(visibleEntries, key = { it.cacheId }) { entry ->
                    val detail = entry.section.takeIf { entry.category == ScheduleCategory.Rooms }
                    PickerRow(entry.name, detail) { vm.chooseSchedule(entry) }
                }
            }
        }
    }
}

@Composable
private fun FacultyChip(name: String, selected: Boolean, onClick: () -> Unit) {
    val palette = LocalPalette.current
    Box(
        Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) palette.tint(0.18f) else palette.surface)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp)
    ) {
        Text(
            name,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) palette.accent else palette.textSecondary,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
        )
    }
}

@Composable
private fun PickerRow(name: String, detail: String?, onClick: () -> Unit) {
    val palette = LocalPalette.current
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        corner = 16.dp,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    name,
                    style = MaterialTheme.typography.titleMedium,
                    color = palette.textPrimary,
                )
                if (!detail.isNullOrBlank()) {
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.textMuted,
                    )
                }
            }
            Text("›", style = MaterialTheme.typography.titleLarge, color = palette.accent)
        }
    }
}
