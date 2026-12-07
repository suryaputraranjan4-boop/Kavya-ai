package com.example.state

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.example.ui.components.AssistantActivityState

/**
 * Real Task State Machine:
 * IDLE -> UNDERSTANDING -> PLANNING -> EXECUTING -> VERIFYING -> COMPLETED
 * Failure / Recovery States: WAITING, RETRYING, NEEDS_USER, FAILED, CANCELLED
 */
enum class TaskState {
    IDLE,
    UNDERSTANDING,
    PLANNING,
    OPENING_APP,
    LOOKING_AT_SCREEN,
    FINDING_TARGET,
    PERFORMING_ACTION,
    EXECUTING,
    VERIFYING,
    COMPLETED,
    STOPPED,
    WAITING,
    RETRYING,
    NEEDS_USER,
    FAILED,
    CANCELLED
}

data class KavyaGlobalState(
    val conversationState: String = "IDLE",
    val assistantState: AssistantActivityState = AssistantActivityState.IDLE,
    val taskState: TaskState = TaskState.IDLE,
    val taskStateDetail: String? = null,
    val cgiState: String = "IDLE",
    val currentApp: String? = null,
    val currentScreen: String? = null,
    val currentWebsite: String? = null,
    val currentFile: String? = null,
    val currentTask: String? = null,
    val currentStep: String? = null,
    val activeTool: String? = null,
    val activeAPI: String? = null,
    val memoryContext: String = "",
    val lastAction: String? = null,
    val lastResult: String? = null,
    val errorState: String? = null,
    val geminiRequestState: String = "INACTIVE"
)

object KavyaStateManager {
    @Volatile
    var isActivityVisible: Boolean = false

    private val _state = MutableStateFlow(KavyaGlobalState())
    val state = _state.asStateFlow()

    fun updateTaskState(ts: TaskState, detail: String? = null) {
        _state.value = _state.value.copy(
            taskState = ts,
            taskStateDetail = detail,
            currentStep = detail ?: _state.value.currentStep
        )
    }

    fun updateAssistantState(state: AssistantActivityState) {
        val mappedTaskState = when (state) {
            AssistantActivityState.THINKING -> TaskState.UNDERSTANDING
            AssistantActivityState.RESPONDING -> if (_state.value.taskState == TaskState.EXECUTING) TaskState.EXECUTING else TaskState.COMPLETED
            AssistantActivityState.IDLE -> if (_state.value.taskState == TaskState.COMPLETED || _state.value.taskState == TaskState.FAILED) _state.value.taskState else TaskState.IDLE
            else -> _state.value.taskState
        }
        _state.value = _state.value.copy(
            assistantState = state,
            taskState = mappedTaskState,
            cgiState = state.name,
            conversationState = if (state == AssistantActivityState.RESPONDING || state == AssistantActivityState.THINKING) "ACTIVE" else "IDLE"
        )
    }

    fun updateContext(app: String? = null, screen: String? = null, task: String? = null) {
        _state.value = _state.value.copy(
            currentApp = app ?: _state.value.currentApp,
            currentScreen = screen ?: _state.value.currentScreen,
            currentTask = task ?: _state.value.currentTask
        )
    }

    fun updateAction(tool: String? = null, action: String? = null, result: String? = null) {
        _state.value = _state.value.copy(
            activeTool = tool,
            lastAction = action ?: _state.value.lastAction,
            lastResult = result ?: _state.value.lastResult
        )
    }

    fun setGeminiState(requestState: String, error: String? = null) {
        _state.value = _state.value.copy(
            geminiRequestState = requestState,
            errorState = error ?: _state.value.errorState
        )
    }
}
