package com.example.agent

import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import com.example.service.AndroidAgentAccessibilityService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

enum class AgentStatus {
    IDLE, RUNNING, WAITING_CONFIRMATION, PAUSED, DONE, ERROR
}

data class AgentLogItem(
    val timestamp: Long = System.currentTimeMillis(),
    val message: String,
    val type: LogType = LogType.INFO
)

enum class LogType { INFO, SUCCESS, WARNING, ERROR, ACTION }

class AgentController(private val context: Context) {

    companion object {
        private const val TAG = "AgentController"
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val agentBrain = AgentBrain()
    
    private val _status = MutableStateFlow(AgentStatus.IDLE)
    val status: StateFlow<AgentStatus> = _status.asStateFlow()

    private val _logs = MutableStateFlow<List<AgentLogItem>>(emptyList())
    val logs: StateFlow<List<AgentLogItem>> = _logs.asStateFlow()

    private val _currentGoal = MutableStateFlow("")
    val currentGoal: StateFlow<String> = _currentGoal.asStateFlow()

    private var executionJob: Job? = null
    private var tts: TextToSpeech? = null
    private var isTtsInitialized = false

    init {
        initTts()
    }

    private fun initTts() {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val result = tts?.setLanguage(Locale("ar"))
                if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                    Log.w(TAG, "Arabic TTS language not supported, fallback to default")
                } else {
                    isTtsInitialized = true
                }
            }
        }
    }

    fun speak(text: String) {
        if (isTtsInitialized) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, null)
        }
    }

    fun addLog(message: String, type: LogType = LogType.INFO) {
        val current = _logs.value.toMutableList()
        current.add(0, AgentLogItem(message = message, type = type))
        if (current.size > 100) current.removeAt(current.size - 1)
        _logs.value = current
        Log.d(TAG, "[$type] $message")
    }

    fun startAgent(goal: String) {
        if (goal.isBlank()) return
        stopAgent()
        _currentGoal.value = goal
        _status.value = AgentStatus.RUNNING
        addLog("بدء تنفيذ الهدف: $goal", LogType.SUCCESS)
        speak("بدء تنفيذ الهدف: $goal")

        executionJob = scope.launch {
            var stepCount = 0
            val maxSteps = 15

            while (isActive && _status.value == AgentStatus.RUNNING && stepCount < maxSteps) {
                stepCount++
                val accessibilityService = AndroidAgentAccessibilityService.getInstance()
                if (accessibilityService == null) {
                    addLog("خدمة إمكانية الوصول غير مفعلة أو غير متصلة!", LogType.ERROR)
                    speak("خدمة إمكانية الوصول غير مفعلة")
                    _status.value = AgentStatus.ERROR
                    break
                }

                addLog("جاري جمع بيانات الشاشة للخطوة $stepCount...", LogType.INFO)
                val screenTree = accessibilityService.getScreenTreeDescription()

                try {
                    addLog("جاري التفكير في الخطوة القادمة عبر Gemini...", LogType.INFO)
                    val decision = agentBrain.decideNextAction(goal, screenTree)

                    addLog("الفكرة: ${decision.thought}", LogType.ACTION)
                    addLog(decision.explanation, LogType.SUCCESS)
                    speak(decision.explanation)

                    when (decision.action) {
                        "click" -> {
                            val target = decision.targetText ?: ""
                            val success = accessibilityService.performActionOnText(target, "click")
                            if (success) {
                                addLog("تم النقر على: $target", LogType.SUCCESS)
                            } else {
                                addLog("فشل العثور على العنصر للنقر: $target", LogType.WARNING)
                            }
                        }
                        "type" -> {
                            val target = decision.targetText ?: ""
                            val textInput = decision.textInput ?: ""
                            val success = accessibilityService.performActionOnText(target, "type", textInput)
                            if (success) {
                                addLog("تم كتابة \"$textInput\" في $target", LogType.SUCCESS)
                            } else {
                                addLog("فشل العثور على حقل الإدخال: $target", LogType.WARNING)
                            }
                        }
                        "scroll" -> {
                            val dir = decision.scrollDirection ?: "down"
                            accessibilityService.performScroll(dir)
                            addLog("تم التمرير لـ $dir", LogType.SUCCESS)
                        }
                        "home" -> {
                            accessibilityService.goHome()
                            addLog("الذهاب إلى الشاشة الرئيسية", LogType.SUCCESS)
                        }
                        "back" -> {
                            accessibilityService.goBack()
                            addLog("الرجوع للخلف", LogType.SUCCESS)
                        }
                        "confirm_needed" -> {
                            _status.value = AgentStatus.WAITING_CONFIRMATION
                            addLog("توقف مؤقت: إجراء حساس يحتاج تأكيد المستخدم.", LogType.WARNING)
                            speak("هذا إجراء حساس، يرجى تأكيد المتابعة.")
                            break
                        }
                        "done" -> {
                            _status.value = AgentStatus.DONE
                            addLog("تم إنجاز الهدف بنجاح!", LogType.SUCCESS)
                            speak("تم إنجاز الهدف بنجاح!")
                            break
                        }
                        else -> {
                            addLog("انتظار أو إجراء غير معروف", LogType.INFO)
                        }
                    }

                    delay(2000L) // Wait for UI transition
                } catch (e: Exception) {
                    addLog("خطأ أثناء التنفيذ: ${e.localizedMessage}", LogType.ERROR)
                    Log.e(TAG, "Agent execution error", e)
                    delay(3000L)
                }
            }

            if (stepCount >= maxSteps && _status.value == AgentStatus.RUNNING) {
                _status.value = AgentStatus.ERROR
                addLog("تم بلوغ الحد الأقصى للخطوات دون اكتمال الهدف.", LogType.WARNING)
                speak("تم بلوغ الحد الأقصى للخطوات.")
            }
        }
    }

    fun resumeAfterConfirmation() {
        if (_status.value == AgentStatus.WAITING_CONFIRMATION) {
            _status.value = AgentStatus.RUNNING
            addLog("تم استئناف التنفيذ بناءً على تأكيد المستخدم.", LogType.SUCCESS)
            speak("تم استئناف التنفيذ.")
            startAgent(_currentGoal.value)
        }
    }

    fun stopAgent() {
        executionJob?.cancel()
        executionJob = null
        if (_status.value != AgentStatus.IDLE) {
            _status.value = AgentStatus.IDLE
            addLog("تم إيقاف الوكيل.", LogType.WARNING)
            speak("تم إيقاف الوكيل.")
        }
    }

    fun release() {
        stopAgent()
        tts?.stop()
        tts?.shutdown()
        scope.cancel()
    }
}
