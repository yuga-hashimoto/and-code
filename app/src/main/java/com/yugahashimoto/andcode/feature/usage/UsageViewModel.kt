package com.yugahashimoto.andcode.feature.usage

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yugahashimoto.andcode.data.repository.ChatUsage
import com.yugahashimoto.andcode.data.repository.RuntimeSessionRef
import com.yugahashimoto.andcode.data.repository.UsageRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class UsageUiState(
    val range: UsageRange = UsageRange.MONTH,
    val report: UsageReport? = null,
    val read: Int = 0,
    val total: Int = 0,
) {
    val loading: Boolean get() = read < total
}

/**
 * The usage page: reads every chat's turns through [UsageRepository] and sums them for the chosen
 * range. The report is rebuilt as chats arrive, so the numbers climb while the page fills in.
 */
class UsageViewModel(
    private val repository: UsageRepository,
    private val activeChats: () -> List<RuntimeSessionRef>,
    private val now: () -> Long = System::currentTimeMillis,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private val mutableState = MutableStateFlow(UsageUiState())
    val state: StateFlow<UsageUiState> = mutableState.asStateFlow()

    private var chats: List<ChatUsage> = emptyList()
    private var loadJob: Job? = null
    private var publishJob: Job? = null

    init {
        reload()
    }

    fun setRange(range: UsageRange) {
        if (range == mutableState.value.range) return
        mutableState.update { it.copy(range = range) }
        publishJob?.cancel()
        publishJob = viewModelScope.launch { publish() }
    }

    fun reload() {
        loadJob?.cancel()
        loadJob =
            viewModelScope.launch {
                // The list is keyed on runtime/session, so a chat listed twice would be counted
                // twice and could repeat a lazy-list key. Read each runtime's chat once.
                val refs = activeChats().distinctBy { it.runtimeId to it.session.id }
                repository.collect(refs).conflate().collect { progress ->
                    mutableState.update { it.copy(read = progress.read, total = progress.total) }
                    // Until the first chat is read, the last report stays up rather than dropping to zero.
                    if (progress.read == 0 && progress.total > 0) return@collect
                    chats = progress.chats
                    publishJob?.cancel()
                    publish()
                }
            }
    }

    private suspend fun publish() {
        val state = mutableState.value
        val snapshot = chats
        val report = withContext(computeDispatcher) { UsageReport.build(snapshot, state.range, now()) }
        mutableState.update { if (it.range == state.range) it.copy(report = report) else it }
    }
}
