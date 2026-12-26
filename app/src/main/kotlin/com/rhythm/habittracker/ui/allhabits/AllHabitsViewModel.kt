package com.rhythm.habittracker.ui.allhabits

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.rhythm.habittracker.data.HabitRepository
import com.rhythm.habittracker.domain.CadenceEvaluator
import com.rhythm.habittracker.domain.model.Habit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

data class AllHabitFilterChip(
    val key: String,
    val label: String,
    val count: Int,
)

data class AllHabitListItem(
    val habit: Habit,
    val streakDays: Int,
    val scheduleSummary: String,
    val isPausedToday: Boolean = false,
    val pauseStatusLabel: String? = null,
    val isDiscontinued: Boolean = false,
    val endStatusLabel: String? = null,
)

data class AllHabitsUiState(
    val isLoading: Boolean = true,
    val totalHabits: Int = 0,
    val totalActiveHabits: Int = 0,
    val totalDiscontinuedHabits: Int = 0,
    val meanStreakDays: Int = 0,
    val completionRatePercent: Int = 0,
    val searchQuery: String = "",
    val selectedDomainKey: String = "ALL",
    val filterChips: List<AllHabitFilterChip> = emptyList(),
    val filteredActiveHabits: List<AllHabitListItem> = emptyList(),
    val filteredDiscontinuedHabits: List<AllHabitListItem> = emptyList(),
    val filteredHabits: List<AllHabitListItem> = emptyList(),
)

class AllHabitsViewModel(
    private val repository: HabitRepository,
    private val clockTodayProvider: () -> LocalDate = { LocalDate.now() },
) : ViewModel() {

    private val searchQueryFlow = MutableStateFlow("")
    private val selectedDomainKeyFlow = MutableStateFlow("ALL")

    val uiState: StateFlow<AllHabitsUiState> = combine(
        repository.observeHabits(),
        repository.observeCompletedInstancesByDate(),
        searchQueryFlow,
        selectedDomainKeyFlow,
    ) { habits, completedInstancesByDate, searchQuery, selectedDomainKey ->
        buildUiState(
            habits = habits,
            completedInstancesByDate = completedInstancesByDate,
            today = clockTodayProvider(),
            searchQuery = searchQuery,
            selectedDomainKey = selectedDomainKey,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = AllHabitsUiState(isLoading = true),
    )

    fun onSearchQueryChanged(query: String) {
        searchQueryFlow.value = query
    }

    fun clearSearch() {
        searchQueryFlow.value = ""
    }

    fun selectDomain(key: String) {
        selectedDomainKeyFlow.value = key
    }

    fun resetFilters() {
        searchQueryFlow.value = ""
        selectedDomainKeyFlow.value = "ALL"
    }

    private fun buildUiState(
        habits: List<Habit>,
        completedInstancesByDate: Map<LocalDate, Map<Long, Set<Int>>>,
        today: LocalDate,
        searchQuery: String,
        selectedDomainKey: String,
    ): AllHabitsUiState {
        val sortedHabits = habits.sortedBy { it.sortOrder }
        val habitById = sortedHabits.associateBy { it.id }

        val completionsByDate: Map<LocalDate, Set<Long>> = completedInstancesByDate.mapValues { (_, habitMap) ->
            habitMap.filterValues { it.isNotEmpty() }.keys
        }

        val fullyCompletedByHabit: Map<Long, Set<LocalDate>> = buildMap<Long, MutableSet<LocalDate>> {
            completedInstancesByDate.forEach { (date, habitMap) ->
                habitMap.forEach { (id, instances) ->
                    val target = habitById[id]?.scheduleForDate(date)?.dailyTargetCount ?: 1
                    if (instances.size >= target) {
                        getOrPut(id) { mutableSetOf() }.add(date)
                    }
                }
            }
        }

        val dateFmt = DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH)
        val dateWithYearFmt = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH)
        val items = sortedHabits.map { habit ->
            val completedDates = fullyCompletedByHabit[habit.id].orEmpty()
            val isDiscontinued = habit.isDiscontinued(today)
            val activePause = if (isDiscontinued) null else habit.activePause(today)
            val nextPause = if (isDiscontinued) null else habit.nextScheduledPause(today)
            val pauseLabel = when {
                activePause != null -> "PAUSED UNTIL ${activePause.endDate.format(dateFmt).uppercase(Locale.ENGLISH)}"
                nextPause != null -> if (nextPause.startDate == nextPause.endDate) {
                    "PAUSES ${nextPause.startDate.format(dateFmt).uppercase(Locale.ENGLISH)}"
                } else {
                    "PAUSES ${nextPause.startDate.format(dateFmt).uppercase(Locale.ENGLISH)}–${nextPause.endDate.format(dateFmt).uppercase(Locale.ENGLISH)}"
                }
                else -> null
            }
            val endLabel = habit.endedAfterDate?.let { endAfter ->
                val fmt = if (endAfter.year == today.year) dateFmt else dateWithYearFmt
                when {
                    isDiscontinued -> "ENDED AFTER ${endAfter.format(fmt).uppercase(Locale.ENGLISH)}"
                    endAfter == today -> "ENDS AFTER TODAY"
                    else -> "ENDS AFTER ${endAfter.format(fmt).uppercase(Locale.ENGLISH)}"
                }
            }
            AllHabitListItem(
                habit = habit,
                streakDays = CadenceEvaluator.calculateStreak(
                    habit = habit,
                    completedDates = completedDates,
                    referenceDate = today,
                ),
                scheduleSummary = CadenceEvaluator.formatHabitScheduleSummary(habit.latestSchedule),
                isPausedToday = activePause != null,
                pauseStatusLabel = pauseLabel,
                isDiscontinued = isDiscontinued,
                endStatusLabel = endLabel,
            )
        }

        val activeItems = items.filter { !it.isDiscontinued }
        val discontinuedItems = items.filter { it.isDiscontinued }
        val streakSource = activeItems.ifEmpty { items }
        val meanStreakDays = if (streakSource.isNotEmpty()) {
            streakSource.map { it.streakDays }.average().roundToInt()
        } else {
            0
        }

        val matrix = CadenceEvaluator.buildCadenceMatrix(
            habits = sortedHabits,
            completionsByDate = completionsByDate,
            today = today,
            weeks = 14,
            completedInstancesByDate = completedInstancesByDate,
        )

        val countsByDomainKey = linkedMapOf<String, Int>()
        sortedHabits.forEach { habit ->
            val domainKey = habit.domain.trim().uppercase(Locale.ENGLISH)
            if (domainKey.isNotEmpty()) {
                countsByDomainKey[domainKey] = (countsByDomainKey[domainKey] ?: 0) + 1
            }
        }

        val filterChips = buildList {
            add(
                AllHabitFilterChip(
                    key = "ALL",
                    label = "ALL (${sortedHabits.size})",
                    count = sortedHabits.size,
                ),
            )
            countsByDomainKey.forEach { (domainKey, count) ->
                add(
                    AllHabitFilterChip(
                        key = domainKey,
                        label = "$domainKey ($count)",
                        count = count,
                    ),
                )
            }
        }

        val effectiveDomainKey = if (filterChips.any { it.key == selectedDomainKey }) {
            selectedDomainKey
        } else {
            "ALL"
        }

        val query = searchQuery.trim().lowercase(Locale.ENGLISH)
        val matchingItems = items.filter { item ->
            val matchesDomain = effectiveDomainKey == "ALL" ||
                item.habit.domain.trim().uppercase(Locale.ENGLISH) == effectiveDomainKey
            val matchesQuery = query.isEmpty() ||
                item.habit.title.lowercase(Locale.ENGLISH).contains(query) ||
                item.habit.description.lowercase(Locale.ENGLISH).contains(query) ||
                item.habit.domain.lowercase(Locale.ENGLISH).contains(query) ||
                item.habit.subTag.orEmpty().lowercase(Locale.ENGLISH).contains(query) ||
                item.habit.latestSchedule.cadenceType.label.lowercase(Locale.ENGLISH).contains(query) ||
                item.scheduleSummary.lowercase(Locale.ENGLISH).contains(query) ||
                item.pauseStatusLabel.orEmpty().lowercase(Locale.ENGLISH).contains(query) ||
                item.endStatusLabel.orEmpty().lowercase(Locale.ENGLISH).contains(query) ||
                (item.isPausedToday && "paused".contains(query)) ||
                (item.isDiscontinued && ("discontinued".contains(query) || "ended".contains(query))) ||
                (item.endStatusLabel != null && !item.isDiscontinued && "ending".contains(query))
            matchesDomain && matchesQuery
        }

        val filteredActiveHabits = matchingItems.filter { !it.isDiscontinued }
        val filteredDiscontinuedHabits = matchingItems.filter { it.isDiscontinued }

        return AllHabitsUiState(
            isLoading = false,
            totalHabits = sortedHabits.size,
            totalActiveHabits = activeItems.size,
            totalDiscontinuedHabits = discontinuedItems.size,
            meanStreakDays = meanStreakDays,
            completionRatePercent = matrix.consistencyPercent,
            searchQuery = searchQuery,
            selectedDomainKey = effectiveDomainKey,
            filterChips = filterChips,
            filteredActiveHabits = filteredActiveHabits,
            filteredDiscontinuedHabits = filteredDiscontinuedHabits,
            filteredHabits = filteredActiveHabits + filteredDiscontinuedHabits,
        )
    }

    class Factory(
        private val repository: HabitRepository,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return AllHabitsViewModel(repository) as T
        }
    }
}
