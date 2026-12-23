package com.example.agent

import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

data class AgentDecision(
    val thought: String,
    val action: String, // click, type, scroll, home, back, wait, done, confirm_needed
    val targetText: String?,
    val textInput: String?,
    val scrollDirection: String?,
    val explanation: String
)

class AgentBrain {

    companion object {
        private const val TAG = "AgentBrain"
        private const val PRIMARY_TIMEOUT_MS = 25_000L
        private const val FALLBACK_TIMEOUT_MS = 35_000L
    }

    private val actionSchema = Schema.obj(
        properties = mapOf(
            "thought" to Schema.string(description = "Internal reasoning of what step to take next"),
            "action" to Schema.enumeration(
                values = listOf("click", "type", "scroll", "home", "back", "wait", "done", "confirm_needed"),
                description = "The next action to execute"
            ),
            "targetText" to Schema.string(description = "Exact text or content description of the UI node to click or type into", nullable = true),
            "textInput" to Schema.string(description = "Text to type when action is type", nullable = true),
            "scrollDirection" to Schema.enumeration(values = listOf("down", "up"), description = "Scroll direction if action is scroll", nullable = true),
            "explanation" to Schema.string(description = "Short, polite explanation in Arabic of what the agent is doing")
        ),
        optionalProperties = listOf("targetText", "textInput", "scrollDirection")
    )

    private fun buildConfig(level: ThinkingLevel) = generationConfig {
        responseMimeType = "application/json"
        responseSchema = actionSchema
        maxOutputTokens = 4096
        thinkingConfig = thinkingConfig {
            thinkingLevel = level
        }
    }

    private val primaryModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-4-hydrogen",
            generationConfig = buildConfig(ThinkingLevel.LOW)
        )
    }

    private val fallbackModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = buildConfig(ThinkingLevel.MINIMAL)
        )
    }

    private suspend fun <T> runWithFallback(block: suspend (GenerativeModel) -> T): T {
        try {
            return kotlinx.coroutines.withTimeout(PRIMARY_TIMEOUT_MS) { block(primaryModel) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Primary model timed out; falling back to flash-lite", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Primary model error; falling back to flash-lite", e)
        }
        return kotlinx.coroutines.withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackModel) }
    }

    suspend fun decideNextAction(goal: String, screenTree: String): AgentDecision {
        val prompt = """
            أنت وكيل ذكاء اصطناعي على الهاتف (Android AI Agent).
            هدف المستخدم الحالي هو: "$goal"
            
            فيما يلي شجرة عناصر الشاشة الحالية:
            $screenTree
            
            قم بتحليل الشاشة وحدد الخطوة التالية بدقة بصيغة JSON طبقاً للـ schema المطلوبة.
            إذا انتهيت من تحقيق الهدف، اجعل action يساوي "done".
            إذا كان الإجراء يتطلب تأكيد المستخدم (مثل إرسال أموال أو حذف بيانات حساسة)، اجعل action يساوي "confirm_needed".
        """.trimIndent()

        val jsonString = runWithFallback { model ->
            val buffer = StringBuilder()
            model.generateContentStream(prompt).collect { chunk ->
                buffer.append(chunk.text.orEmpty())
            }
            buffer.toString()
        }

        if (jsonString.isBlank()) {
            throw IllegalStateException("Empty response from AI Agent Brain")
        }

        val json = JSONObject(jsonString)
        return AgentDecision(
            thought = json.optString("thought", ""),
            action = json.optString("action", "wait"),
            targetText = json.optString("targetText").takeIf { !it.isNullOrEmpty() },
            textInput = json.optString("textInput").takeIf { !it.isNullOrEmpty() },
            scrollDirection = json.optString("scrollDirection").takeIf { !it.isNullOrEmpty() },
            explanation = json.optString("explanation", "جاري تنفيذ الإجراء...")
        )
    }
}
