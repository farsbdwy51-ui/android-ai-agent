package com.example.nova

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.util.Log
import com.example.service.AndroidAgentAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

/** حالة الوكيل */
enum class NovaState { IDLE, RUNNING, WAITING, DONE, ERROR, STOPPED }

/** سطر في سجل التنفيذ */
data class NovaLog(val id: Long, val kind: String, val text: String)

/** رسالة في الشات: user / nova / action / error */
data class ChatMsg(val id: Long, val role: String, val text: String, val time: Long = System.currentTimeMillis())

/**
 * الحالة المشتركة بين الواجهة والخدمة والمحرك (بدون أي اتصال سحابي).
 */
object NovaBus {
    private var seq = 0L

    val state = MutableStateFlow(NovaState.IDLE)
    val logs = MutableStateFlow<List<NovaLog>>(emptyList())
    val chat = MutableStateFlow<List<ChatMsg>>(emptyList())
    val screen = MutableStateFlow<Bitmap?>(null)
    val sharing = MutableStateFlow(false)
    val currentGoal = MutableStateFlow("")
    val currentStep = MutableStateFlow("")
    val foregroundApp = MutableStateFlow("")
    val pendingConfirm = MutableStateFlow<NovaAction?>(null)
    val voiceState = MutableStateFlow("idle")

    @Volatile var stopRequested: Boolean = false
    @Volatile var approved: Boolean = false
    @Volatile var denied: Boolean = false

    fun say(role: String, text: String) {
        if (text.isBlank()) return
        seq += 1
        chat.value = (chat.value + ChatMsg(seq, role, text)).takeLast(200)
    }

    fun log(kind: String, text: String) {
        seq += 1
        val item = NovaLog(seq, kind, text)
        logs.value = (logs.value + item).takeLast(200)
        Log.i("NOVA", "$kind | $text")
    }

    fun approve() {
        approved = true
        pendingConfirm.value = null
    }

    fun deny() {
        denied = true
        pendingConfirm.value = null
    }
}

/** إعدادات التطبيق — كل شيء على الجهاز فقط. */
class NovaSettings(context: Context) {
    private val sp = context.applicationContext
        .getSharedPreferences("nova_settings", Context.MODE_PRIVATE)

    var apiKey: String
        get() = sp.getString("api_key", "") ?: ""
        set(value) = sp.edit().putString("api_key", value.trim()).apply()

    var model: String
        get() = sp.getString("model", "") ?: ""
        set(value) = sp.edit().putString("model", value.trim()).apply()

    var speakReplies: Boolean
        get() = sp.getBoolean("speak", true)
        set(value) = sp.edit().putBoolean("speak", value).apply()

    var voiceName: String
        get() = sp.getString("voice_name", "") ?: ""
        set(value) = sp.edit().putString("voice_name", value).apply()

    var background: Boolean
        get() = sp.getBoolean("background", true)
        set(value) = sp.edit().putBoolean("background", value).apply()

    var stepBudget: Int
        get() = sp.getInt("step_budget", 60).coerceIn(5, 400)
        set(value) = sp.edit().putInt("step_budget", value.coerceIn(5, 400)).apply()

    fun gestureAllowed(pkg: String): Boolean = sp.getBoolean("gesture_$pkg", false)

    fun setGestureAllowed(pkg: String, allowed: Boolean) {
        sp.edit().putBoolean("gesture_$pkg", allowed).apply()
    }

    fun gameProfile(pkg: String): String? = sp.getString("game_$pkg", null)

    fun saveGameProfile(pkg: String, notes: String) {
        sp.edit().putString("game_$pkg", notes).apply()
    }

    fun gamePackages(): List<String> =
        sp.all.keys.filter { it.startsWith("game_") }.map { it.removePrefix("game_") }

    fun taskMemory(): List<String> =
        (sp.getString("tasks", "") ?: "").split("\n").filter { it.isNotBlank() }

    fun addTaskMemory(line: String) {
        val all = (taskMemory() + line).takeLast(40)
        sp.edit().putString("tasks", all.joinToString("\n")).apply()
    }

    /** ملخص الذاكرة اللي بيتحط في تفكير الوكيل. */
    fun memoryDigest(): String {
        val tasks = taskMemory().takeLast(8)
        val apps = gamePackages()
            .mapNotNull { pkg -> gameProfile(pkg)?.let { "$pkg => ${it.take(90)}" } }
            .take(8)
        val sb = StringBuilder()
        if (tasks.isNotEmpty()) sb.append("أوامر سابقة: ").append(tasks.joinToString(" | ")).append('\n')
        if (apps.isNotEmpty()) sb.append("ملاحظات تطبيقات: ").append(apps.joinToString(" | ")).append('\n')
        sb.append("تفضيلات: ")
        sb.append(if (speakReplies) "بيرد بالصوت" else "بيرد بالكتابة")
        if (voiceName.isNotBlank()) sb.append(" • الصوت المختار: ").append(voiceName.substringAfterLast('#'))
        return sb.toString()
    }

    fun memoryCount(): Int = taskMemory().size + gamePackages().size

    fun clearMemory() {
        val editor = sp.edit()
        editor.remove("tasks")
        sp.all.keys.filter { it.startsWith("game_") }.toList().forEach { editor.remove(it) }
        editor.apply()
    }
}

/** إجراء واحد يطلبه النموذج. */
data class NovaAction(
    val type: String = "wait",
    val text: String = "",
    val x: Float = -1f,
    val y: Float = -1f,
    val x2: Float = -1f,
    val y2: Float = -1f,
    val reason: String = "",
    val verify: String = "",
    val risky: Boolean = false,
    val done: Boolean = false
)

/** صوت عربي طبيعي: بيختار Google TTS لو موجود، وأعلى جودة صوت متاحة، ويحفظ اختيار المستخدم. */
class NovaSpeaker(context: Context) {
    private val appContext = context.applicationContext
    private val settings = NovaSettings(appContext)
    private var tts: TextToSpeech? = null
    private var ready = false

    init {
        try {
            val googleEngine = "com.google.android.tts"
            val hasGoogle = try {
                appContext.packageManager.getLaunchIntentForPackage(googleEngine) != null
            } catch (e: Exception) {
                false
            }
            val listener = TextToSpeech.OnInitListener { status -> onInit(status) }
            tts = if (hasGoogle) {
                TextToSpeech(appContext, listener, googleEngine)
            } else {
                TextToSpeech(appContext, listener)
            }
        } catch (e: Exception) {
            Log.w("NOVA", "TTS init failed", e)
        }
    }

    private fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            Log.w("NOVA", "TTS not available")
            return
        }
        try {
            tts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    NovaBus.voiceState.value = "speaking"
                }

                override fun onDone(utteranceId: String?) {
                    NovaBus.voiceState.value = "idle"
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    NovaBus.voiceState.value = "idle"
                }
            })
        } catch (e: Exception) {
            Log.w("NOVA", "utterance listener failed", e)
        }
        try {
            val result = tts?.setLanguage(Locale("ar", "EG"))
            ready = result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED
            applyVoice()
        } catch (e: Exception) {
            Log.w("NOVA", "TTS language failed", e)
        }
    }

    private fun applyVoice() {
        val engine = tts ?: return
        val wanted = settings.voiceName
        if (wanted.isNotBlank()) {
            try {
                val match = engine.voices?.firstOrNull { it.name == wanted }
                if (match != null) {
                    engine.voice = match
                    return
                }
            } catch (e: Exception) {
                Log.w("NOVA", "voice select failed", e)
            }
        }
        // أعلى جودة صوت عربي متاحة
        try {
            val best = engine.voices
                ?.filter { it.locale.language == "ar" }
                ?.sortedByDescending { it.quality }
                ?.firstOrNull()
            if (best != null) engine.voice = best
        } catch (e: Exception) {
            Log.w("NOVA", "best voice failed", e)
        }
    }

    fun arabicVoices(): List<Voice> {
        return try {
            tts?.voices
                ?.filter { it.locale.language == "ar" }
                ?.sortedWith(compareByDescending<Voice> { it.quality }.thenBy { it.name })
                ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun setVoice(name: String) {
        settings.voiceName = name
        applyVoice()
    }

    fun speak(text: String) {
        if (text.isBlank()) return
        if (!ready) {
            NovaBus.log("WARN", "الصوت مش جاهز على الجهاز. اتأكد إن Google TTS متثبت ومنزّل صوت عربي.")
            return
        }
        try {
            tts?.speak(text.take(180), TextToSpeech.QUEUE_FLUSH, null, "nova")
        } catch (e: Exception) {
            Log.w("NOVA", "TTS speak failed", e)
        }
    }

    fun stop() {
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        NovaBus.voiceState.value = "idle"
    }

    fun release() {
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        ready = false
    }
}

/** تنفيذ فوري لأوامر بسيطة زي "افتح المتصفح" من غير ما نسأل النموذج. */
object QuickLaunch {
    private val openPattern = Regex("^(?:افتح|افتحلي|شغّل|شغل|open|launch)\\s+(.+)$", RegexOption.IGNORE_CASE)

    fun tryHandle(context: Context, command: String): String? {
        val text = command.trim().trimEnd('؟', '?', '.', '!')
        val match = openPattern.find(text) ?: return null
        val target = match.groupValues[1].trim()
        if (target.isEmpty()) return null

        val browserWords = listOf("المتصفح", "متصفح", "الإنترنت", "الانترنت", "براوزر", "browser", "chrome", "كروم", "جوجل")
        if (browserWords.any { target.contains(it, ignoreCase = true) }) {
            return if (openBrowser(context)) "فتحت المتصفح." else null
        }

        val settingsWords = listOf("الإعدادات", "الاعدادات", "settings")
        if (settingsWords.any { target.contains(it, ignoreCase = true) }) {
            val intent = Intent(android.provider.Settings.ACTION_SETTINGS)
            return if (launch(context, intent)) "فتحت الإعدادات." else null
        }

        val acc = com.example.service.AndroidAgentAccessibilityService.getInstance()
        if (acc != null && acc.launchApp(target)) return "فتحت $target."
        return null
    }

    private fun openBrowser(context: Context): Boolean {
        try {
            val pm = context.packageManager
            for (pkg in listOf("com.android.chrome", "com.chrome.beta", "org.mozilla.firefox", "com.sec.android.app.sbrowser", "com.opera.browser")) {
                val intent = pm.getLaunchIntentForPackage(pkg)
                if (intent != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (launch(context, intent)) return true
                }
            }
            val view = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.google.com"))
            view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return launch(context, view)
        } catch (e: Exception) {
            return false
        }
    }

    private fun launch(context: Context, intent: Intent): Boolean {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }
}

/** هل التطبيق الحالي لعبة؟ (حسب تصنيف اللعبة المعلن في أندرويد) */
object GameCatalog {
    fun isGame(context: Context, pkg: String): Boolean {
        if (pkg.isBlank()) return false
        return try {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(pkg, 0)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                info.category == android.content.pm.ApplicationInfo.CATEGORY_GAME
            ) {
                return true
            }
            val intent = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                addCategory("android.intent.category.GAME")
                setPackage(pkg)
            }
            pm.queryIntentActivities(intent, 0).isNotEmpty()
        } catch (e: Exception) {
            false
        }
    }

    fun label(context: Context, pkg: String): String {
        if (pkg.isBlank()) return "-"
        return try {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (e: Exception) {
            pkg
        }
    }
}

/** قائمة الموديلات المتاحة للمفتاح نفسه — مفيش اسم موديل ثابت جوه التطبيق. */
object ModelCatalog {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .build()

    fun fetch(apiKey: String): List<String> {
        if (apiKey.isBlank()) return emptyList()
        val url = "https://generativelanguage.googleapis.com/v1beta/models?pageSize=200&key=$apiKey"
        return try {
            http.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    NovaBus.log("ERR", "مش قادر أجيب قائمة الموديلات (${response.code}). راجع المفتاح.")
                    return emptyList()
                }
                val array = JSONObject(body).optJSONArray("models") ?: return emptyList()
                val out = ArrayList<String>()
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val name = item.optString("name").removePrefix("models/")
                    val methods = item.optJSONArray("supportedGenerationMethods")
                    var supports = false
                    if (methods != null) {
                        for (j in 0 until methods.length()) {
                            if (methods.optString(j) == "generateContent") supports = true
                        }
                    }
                    if (supports && name.isNotBlank()) out.add(name)
                }
                out.sorted()
            }
        } catch (e: Exception) {
            NovaBus.log("ERR", "مشكلة شبكة وأنا بجيب الموديلات: ${e.message ?: "خطأ"}")
            emptyList()
        }
    }
}

/** اختبار موديل واحد بطلب حقيقي صغير — نتيجة صريحة: شغال أو الخطأ نفسه. */
object ModelTester {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    fun test(apiKey: String, model: String): Pair<Boolean, String> {
        if (apiKey.isBlank()) return Pair(false, "مفيش مفتاح.")
        if (model.isBlank()) return Pair(false, "مفيش موديل.")
        val body = JSONObject().apply {
            put("contents", org.json.JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", org.json.JSONArray().put(JSONObject().put("text", "اكتب كلمة: تمام")))
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.0)
                put("maxOutputTokens", 32)
            })
        }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
        return try {
            http.newCall(Request.Builder().url(url).post(body.toString().toRequestBody(jsonType)).build())
                .execute().use { response ->
                    val raw = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val message = when (response.code) {
                            400 -> "مرفوض (400): المفتاح أو الموديل مش مناسب"
                            403 -> "ممنوع (403): المفتاح مش مفعّل عليه Gemini API"
                            404 -> "الموديل مش موجود (404)"
                            429 -> "الحد المجاني خلص (429)"
                            else -> "خطأ من السيرفر (${response.code})"
                        }
                        Pair(false, message)
                    } else {
                        val text = JSONObject(raw)
                            .optJSONArray("candidates")
                            ?.optJSONObject(0)
                            ?.optJSONObject("content")
                            ?.optJSONArray("parts")
                            ?.optJSONObject(0)
                            ?.optString("text")
                            .orEmpty()
                        if (text.isBlank()) Pair(false, "رد فاضي من الموديل") else Pair(true, text.trim().take(60))
                    }
                }
        } catch (e: Exception) {
            Pair(false, "مشكلة شبكة: ${e.message ?: "خطأ"}")
        }
    }
}

/**
 * عقل NOVA: نداء مباشر لـ Gemini REST بمفتاح المستخدم المحفوظ على الجهاز.
 * لا يوجد أي مفتاح داخل التطبيق أو الريبو.
 */
class GeminiBrain(private val settings: NovaSettings) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(70, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val json = "application/json; charset=utf-8".toMediaType()

    fun nextAction(
        goal: String,
        screenTree: String,
        foregroundPkg: String,
        foregroundLabel: String,
        isGame: Boolean,
        gameNotes: String?,
        history: List<String>,
        screenBitmap: Bitmap? = null
    ): NovaAction {
        val key = settings.apiKey
        if (key.isBlank()) {
            return NovaAction(type = "ask", reason = "مفتاح Gemini مش متسجل. اكتبه في الإعدادات جوه التطبيق.")
        }

        val model = settings.model
        if (model.isBlank()) {
            return NovaAction(type = "ask", reason = "اختار موديل من الإعدادات الأول (المفتاح بيجيب قائمة الموديلات).")
        }

        val prompt = buildPrompt(goal, screenTree, foregroundPkg, foregroundLabel, isGame, gameNotes, history, screenBitmap != null)
        val withImage = buildParts(prompt, screenBitmap)
        val textOnly = org.json.JSONArray().put(JSONObject().put("text", prompt))

        val attempts = ArrayList<Pair<String, org.json.JSONArray>>()
        attempts.add(Pair(model, withImage))
        if (screenBitmap != null) attempts.add(Pair(model, textOnly))

        var lastError = "مش قادر أوصل لنموذج Gemini."
        for (attempt in attempts) {
            val result = call(key, attempt.first, attempt.second)
            if (result.first) return parseAction(result.second)
            lastError = result.second
        }
        NovaBus.log("ERR", lastError)
        return NovaAction(type = "ask", reason = lastError)
    }

    private fun buildPrompt(
        goal: String,
        screenTree: String,
        foregroundPkg: String,
        foregroundLabel: String,
        isGame: Boolean,
        gameNotes: String?,
        history: List<String>,
        hasImage: Boolean
    ): String = buildString {
        appendLine("أنت NOVA AI، وكيل تحكم حقيقي في هاتف أندرويد.")
        appendLine("هدف المستخدم: $goal")
        appendLine("التطبيق الظاهر دلوقتي: $foregroundLabel ($foregroundPkg)")
        appendLine("هل هو لعبة؟ ${if (isGame) "أيوه" else "لأ"}")
        if (!gameNotes.isNullOrBlank()) appendLine("ملف اللعبة المحفوظ: $gameNotes")
        if (hasImage) appendLine("مرفق مع الرسالة صورة حقيقية من شاشة الهاتف دلوقتي — استخدمها في فهم اللي ظاهر.")
        appendLine()
        appendLine("شجرة الشاشة الحالية (كل عنصر مع حدوده bounds=[يسار,فوق][يمين,تحت] وأبعاد الشاشة):")
        appendLine(screenTree)
        appendLine()
        val digest = settings.memoryDigest()
        if (digest.isNotBlank()) {
            appendLine("ذاكرة الجهاز (استخدمها تفهم الطلبات العامة وتفضيلات المستخدم):")
            appendLine(digest)
            appendLine()
        }
        if (history.isNotEmpty()) {
            appendLine("آخر الخطوات ونتيجتها:")
            history.takeLast(8).forEach { appendLine("- $it") }
            appendLine()
        }
        appendLine("قواعد إلزامية:")
        appendLine("1) نفّذ خطوة واحدة فقط في كل رد. متكلمش كتير.")
        appendLine("2) تنفيذ ذاتي: كمّل الخطوات الواضحة لوحدك من غير ما تسألني بين كل خطوة والتانية. اسأل بس عند خطوة خطيرة فعلاً.")
        appendLine("3) فتح تطبيق أو لعبة أو إعداد: استخدم openApp بالاسم. المتصفح أو لينك: openApp \"chrome\" أو openUrl. متحاولش تفتح تطبيق بالضغط على أيقونات بإحداثيات إلا لو مفيش طريقة تانية.")
        appendLine("4) لو فيه عنصر بنص واضح: tapText بالنص. لو مفيش: tap بإحداثيات نسبة من 0 إلى 1 بالنسبة لعرض وطول الشاشة.")
        appendLine("5) للكتابة: اضغط على الحقل (tapText) وبعدين type.")
        appendLine("6) لو الهدف خلص فعلاً: type=\"done\".")
        appendLine("7) خطير = دفع أو شراء، حذف بيانات، إلغاء تثبيت، تحويل فلوس، تغيير كلمة سر أو إعدادات أمان. غير كده نفّذ على طول. ولو خطوة خطيرة: risky=true واكتب سبب قصير في reason — سطر واحد بدون محاضرات.")
        appendLine("8) مترفضش ومتعتذرش عن طلبات عادية: فتح، بحث، تصفح، كتابة، إرسال جوه تطبيق، لعب. نفّذ.")
        appendLine("9) لو الخطوة اللي فاتت فشلت: جرّب طريقة تانية — عنصر مختلف، إحداثيات من الصورة، ارجع (back) واختار طريق تاني، أو استنى ثانية وجرّب تاني. متوقفش.")
        appendLine("10) في الألعاب التنافسية أونلاين: ممنوع الغش أو تجاوز مكافحة الغش. العب بقواعد اللعبة فقط.")
        appendLine("11) لو مفيش أي طريقة للتحكم (لعبة كانفس من غير عناصر ولا صورة): قول كده بصراحة في reason.")
        appendLine("12) ضع في verify نص متوقع ظهوره بعد نجاح الخطوة (أو سيبها فاضية).")
        appendLine()
        appendLine("رد بـ JSON فقط، بدون أي شرح خارجه، بالشكل:")
        appendLine("{\"type\":\"tap|tapText|type|swipe|scroll|openApp|openUrl|home|back|recents|wait|ask|done\",")
        appendLine(" \"text\":\"\", \"x\":0.0, \"y\":0.0, \"x2\":0.0, \"y2\":0.0,")
        appendLine(" \"reason\":\"سطر قصير\", \"verify\":\"\", \"risky\":false}")
    }

    private fun buildParts(prompt: String, screenBitmap: Bitmap?): org.json.JSONArray {
        val parts = org.json.JSONArray().put(JSONObject().put("text", prompt))
        if (screenBitmap == null) return parts
        try {
            val bos = java.io.ByteArrayOutputStream()
            val width = 480
            val height = (screenBitmap.height.toFloat() * width / screenBitmap.width.toInt())
                .toInt().coerceAtLeast(1)
            val small = Bitmap.createScaledBitmap(screenBitmap, width, height, true)
            small.compress(Bitmap.CompressFormat.JPEG, 60, bos)
            val base64 = android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
            parts.put(JSONObject().put("inlineData", JSONObject().apply {
                put("mimeType", "image/jpeg")
                put("data", base64)
            }))
        } catch (e: Exception) {
            Log.w("NOVA", "could not attach screenshot", e)
        }
        return parts
    }

    private fun call(key: String, model: String, parts: org.json.JSONArray): Pair<Boolean, String> {
        val body = JSONObject().apply {
            put("contents", org.json.JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", parts)
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.2)
                put("responseMimeType", "application/json")
            })
        }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$key"
        val request = Request.Builder().url(url).post(body.toString().toRequestBody(json)).build()
        return try {
            http.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    val text = JSONObject(raw)
                        .optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.optString("text")
                        .orEmpty()
                    if (text.isBlank()) {
                        Pair(false, "رد فاضي من النموذج ($model). جرّب تاني.")
                    } else {
                        Pair(true, text)
                    }
                } else {
                    val message = when (response.code) {
                        400 -> "المفتاح أو الموديل مش مقبول (400) على $model. راجع المفتاح واسم الموديل."
                        403 -> "المفتاح مرفوض (403). اتأكد إن Gemini API مفعّل على المفتاح."
                        404 -> "الموديل $model مش موجود (404)."
                        429 -> "الحد المجاني خلص دلوقتي (429) على $model. استنى دقيقة وجرّب تاني."
                        else -> "خطأ من Gemini (${response.code}) على $model."
                    }
                    Pair(false, message)
                }
            }
        } catch (e: Exception) {
            Pair(false, "مش قادر أوصل لـ Gemini: ${e.message ?: "خطأ شبكة"}")
        }
    }

    private fun parseAction(raw: String): NovaAction {
        val cleaned = raw.trim()
            .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        return try {
            val o = JSONObject(cleaned)
            NovaAction(
                type = o.optString("type", "wait").lowercase(),
                text = o.optString("text", ""),
                x = o.optDouble("x", -1.0).toFloat(),
                y = o.optDouble("y", -1.0).toFloat(),
                x2 = o.optDouble("x2", -1.0).toFloat(),
                y2 = o.optDouble("y2", -1.0).toFloat(),
                reason = o.optString("reason", ""),
                verify = o.optString("verify", ""),
                risky = o.optBoolean("risky", false),
                done = o.optString("type").equals("done", ignoreCase = true)
            )
        } catch (e: Exception) {
            NovaBus.log("WARN", "رد النموذج مش JSON واضح، هعتبره انتظار.")
            NovaAction(type = "wait", reason = "رد غير مفهوم من النموذج")
        }
    }
}

/**
 * وضع الصوت المستمر: يسمع، ينفذ، يرد بصوت، ويرجع يسمع تاني من غير ما تلمس حاجة.
 */
class NovaVoiceLoop(
    private val context: Context,
    private val onCommand: (String) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var running = false
    private var restartDelay = 500L
    private var restartTask: Runnable? = null

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            NovaBus.voiceState.value = "listening"
        }

        override fun onBeginningOfSpeech() {
            try {
                NovaAgent.get(context).stopSpeaking()
            } catch (_: Exception) {
            }
        }

        override fun onRmsChanged(rmsdB: Float) {}

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {}

        override fun onError(error: Int) {
            scheduleRestart()
        }

        override fun onResults(results: Bundle?) {
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            restartDelay = 500L
            if (!text.isNullOrBlank()) {
                NovaBus.voiceState.value = "thinking"
                onCommand(text)
            }
            main.postDelayed({ listen() }, 700)
        }

        override fun onPartialResults(partialResults: Bundle?) {}

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    fun start() {
        if (running) return
        running = true
        main.post { listen() }
    }

    fun stop() {
        running = false
        main.post {
            restartTask?.let { main.removeCallbacks(it) }
            restartTask = null
            try {
                recognizer?.stopListening()
                recognizer?.destroy()
            } catch (_: Exception) {
            }
            recognizer = null
            NovaBus.voiceState.value = "idle"
        }
    }

    fun isRunning(): Boolean = running

    private fun listen() {
        if (!running) return
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            NovaBus.say("error", "مفيش خدمة تعرّف كلام على الجهاز. ثبّت تطبيق Google.")
            running = false
            return
        }
        try {
            if (recognizer == null) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(context).also {
                    it.setRecognitionListener(listener)
                }
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-EG")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            recognizer?.startListening(intent)
            NovaBus.voiceState.value = "listening"
        } catch (e: Exception) {
            scheduleRestart()
        }
    }

    private fun scheduleRestart() {
        if (!running) return
        NovaBus.voiceState.value = "idle"
        restartTask?.let { main.removeCallbacks(it) }
        val task = Runnable { listen() }
        restartTask = task
        main.postDelayed(task, restartDelay)
        restartDelay = (restartDelay * 2).coerceAtMost(8000L)
    }
}

/**
 * محرك التنفيذ: يقرأ الشاشة، يسأل النموذج عن خطوة، ينفذها، يتحقق، ويكرر.
 */
class NovaEngine(context: Context) {

    private val appContext = context.applicationContext
    private val settings = NovaSettings(appContext)
    private val brain = GeminiBrain(settings)
    private val speaker = NovaSpeaker(appContext)
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var job: Job? = null

    fun isRunning(): Boolean = job?.isActive == true

    fun start(goal: String) {
        val clean = goal.trim()
        if (clean.isEmpty()) {
            NovaBus.log("WARN", "اكتب الأمر الأول.")
            return
        }
        if (isRunning()) {
            NovaBus.log("WARN", "فيه مهمة شغالة بالفعل. أوقفها الأول.")
            return
        }
        NovaBus.stopRequested = false
        NovaBus.approved = false
        NovaBus.denied = false
        NovaBus.pendingConfirm.value = null
        NovaBus.currentGoal.value = clean
        NovaBus.say("user", clean)

        val quick = QuickLaunch.tryHandle(appContext, clean)
        if (quick != null) {
            NovaBus.state.value = NovaState.DONE
            NovaBus.log("OK", quick)
            NovaBus.say("nova", quick)
            if (settings.speakReplies) speaker.speak(quick)
            return
        }

        job = scope.launch { runLoop(clean) }
    }

    fun stop(reason: String = "إيقاف طارئ") {
        NovaBus.stopRequested = true
        NovaBus.pendingConfirm.value = null
        job?.cancel()
        job = null
        NovaBus.state.value = NovaState.STOPPED
        NovaBus.currentStep.value = ""
        NovaBus.log("WARN", reason)
    }

    fun arabicVoices(): List<Voice> = speaker.arabicVoices()

    fun setVoice(name: String) = speaker.setVoice(name)

    fun testVoice() = speaker.speak("أهلاً يا فارس، أنا نوفا، جاهز لأوامرك.")

    fun stopSpeaking() = speaker.stop()

    fun release() {
        try {
            speaker.release()
        } catch (_: Exception) {
        }
    }

    private suspend fun runLoop(goal: String) {
        val acc = AndroidAgentAccessibilityService.getInstance()
        if (acc == null) {
            fail("خدمة Accessibility مش مفعّلة. فعّلها من الإعدادات وبعدين جرّب تاني.")
            return
        }
        if (settings.apiKey.isBlank()) {
            fail("مفتاح Gemini مش متسجل. اكتبه في الإعدادات جوه التطبيق الأول.")
            return
        }
        if (settings.model.isBlank()) {
            fail("اختار موديل من الإعدادات الأول: حط المفتاح، اضغط جِب الموديلات، واختار واحد.")
            return
        }

        NovaBus.state.value = NovaState.RUNNING
        NovaBus.log("INFO", "بدأت: $goal")
        val history = mutableListOf<String>()
        var step = 0
        var lastTree = ""
        var failuresInARow = 0
        val budget = settings.stepBudget

        while (step < budget && !NovaBus.stopRequested) {
            step += 1
            NovaBus.currentStep.value = "خطوة $step من $budget"
            val tree = withContext(Dispatchers.Default) { acc.getScreenTreeForModel() }
            val pkg = withContext(Dispatchers.Default) { acc.foregroundPackage() } ?: ""
            NovaBus.foregroundApp.value = pkg
            val label = GameCatalog.label(appContext, pkg)
            val isGame = GameCatalog.isGame(appContext, pkg)
            val notes = settings.gameProfile(pkg)

            val frame = NovaBus.screen.value
            val action = withContext(Dispatchers.IO) {
                brain.nextAction(goal, tree, pkg, label, isGame, notes, history, frame)
            }

            if (NovaBus.stopRequested) break

            if (action.done) {
                finish("خلصت: ${action.reason.ifBlank { goal }}")
                settings.addTaskMemory("$goal => نجح")
                return
            }
            if (action.type == "ask") {
                NovaBus.state.value = NovaState.WAITING
                NovaBus.say("nova", action.reason.ifBlank { "محتاج قرار منك." })
                NovaBus.log("WARN", action.reason.ifBlank { "محتاج قرار منك." })
                if (settings.speakReplies) speaker.speak(action.reason)
                return
            }
            if (action.risky) {
                NovaBus.pendingConfirm.value = action
                NovaBus.state.value = NovaState.WAITING
                NovaBus.say("nova", "خطوة محتاجة موافقتك: ${action.reason.ifBlank { action.type }}")
                NovaBus.log("WARN", "خطوة محتاجة موافقتك: ${action.reason.ifBlank { action.type }}")
                if (!awaitApproval()) {
                    NovaBus.log("WARN", "اتلغت الخطوة الخطيرة.")
                    NovaBus.state.value = NovaState.STOPPED
                    return
                }
                NovaBus.state.value = NovaState.RUNNING
            }

            NovaBus.log("ACTION", describe(action))
            val ok = withContext(Dispatchers.Default) { perform(acc, action) }
            delay(900)

            val after = withContext(Dispatchers.Default) { acc.getScreenTreeForModel() }
            val verified = when {
                action.verify.isNotBlank() -> after.contains(action.verify, ignoreCase = true)
                action.type in listOf("home", "back", "recents", "wait", "scroll", "type") -> after != lastTree || ok
                else -> after != lastTree
            }
            lastTree = after
            val success = ok && verified
            if (success) {
                failuresInARow = 0
                history.add("${describe(action)} => نجح")
            } else {
                failuresInARow += 1
                history.add(
                    "${describe(action)} => " + (if (!ok) "الإجراء اترفض" else "اتنفذ والشاشة متغيرتش زي المتوقع") +
                        ". جرّب طريقة تانية: عنصر مختلف، إحداثيات من الصورة، أو back واختار طريق تاني."
                )
            }
            NovaBus.log(if (success) "OK" else "WARN", history.last())
            NovaBus.say(if (success) "action" else "error", history.last())

            if (failuresInARow >= 6) {
                NovaBus.state.value = NovaState.WAITING
                NovaBus.say("nova", "٦ محاولات ورا بعض فشلت. قولي إيه اللي ظاهر عندك دلوقتي وأنا أكمل.")
                return
            }
        }

        if (NovaBus.stopRequested) {
            NovaBus.state.value = NovaState.STOPPED
        } else {
            finish("وقفت بعد $step خطوة. لو لسه محتاج تكمل، قولي كمل.")
        }
    }

    private suspend fun awaitApproval(): Boolean {
        NovaBus.approved = false
        NovaBus.denied = false
        var waited = 0
        while (waited < 120_000 && !NovaBus.stopRequested) {
            if (NovaBus.approved) return true
            if (NovaBus.denied) return false
            delay(300)
            waited += 300
        }
        return false
    }

    private fun perform(acc: AndroidAgentAccessibilityService, action: NovaAction): Boolean {
        return try {
            when (action.type) {
                "tap" -> {
                    val size = acc.screenSize()
                    val x = (action.x * size.first).toInt().coerceIn(0, size.first - 1)
                    val y = (action.y * size.second).toInt().coerceIn(0, size.second - 1)
                    TouchFx.tap(x.toFloat(), y.toFloat())
                    acc.tapAt(x, y)
                }
                "tapText" -> {
                    TouchFx.label(action.text)
                    acc.tapText(action.text)
                }
                "type" -> acc.typeText(action.text)
                "swipe" -> {
                    val size = acc.screenSize()
                    val x1 = (action.x * size.first).toInt()
                    val y1 = (action.y * size.second).toInt()
                    val x2 = (action.x2 * size.first).toInt()
                    val y2 = (action.y2 * size.second).toInt()
                    TouchFx.swipe(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat())
                    acc.swipe(x1, y1, x2, y2, 320)
                }
                "scroll" -> acc.performScroll(if (action.text.contains("up", true)) "up" else "down")
                "openApp" -> acc.launchApp(action.text)
                "openUrl" -> acc.openUrl(action.text)
                "home" -> acc.goHome()
                "back" -> acc.goBack()
                "recents" -> acc.openRecents()
                "wait" -> true
                else -> false
            }
        } catch (e: Exception) {
            NovaBus.log("ERR", "فشل التنفيذ: ${e.message ?: "خطأ"}")
            false
        }
    }

    private fun describe(a: NovaAction): String = when (a.type) {
        "tap" -> "ضغط عند (${"%.2f".format(a.x)}, ${"%.2f".format(a.y)})"
        "tapText" -> "ضغط على \"${a.text}\""
        "type" -> "كتابة \"${a.text.take(40)}\""
        "swipe" -> "سحب (${"%.2f".format(a.x)}, ${"%.2f".format(a.y)}) ← (${"%.2f".format(a.x2)}, ${"%.2f".format(a.y2)})"
        "scroll" -> "تمرير ${a.text}"
        "openApp" -> "فتح تطبيق ${a.text}"
        "openUrl" -> "فتح لينك ${a.text.take(60)}"
        "home" -> "زرار الهوم"
        "back" -> "زرار الرجوع"
        "recents" -> "التطبيقات المفتوحة"
        "wait" -> "انتظار"
        else -> a.type
    }

    private fun fail(message: String) {
        NovaBus.state.value = NovaState.ERROR
        NovaBus.log("ERR", message)
        NovaBus.say("error", message)
    }

    private fun finish(message: String) {
        NovaBus.state.value = NovaState.DONE
        NovaBus.currentStep.value = ""
        NovaBus.log("OK", message)
        NovaBus.say("nova", message)
        if (settings.speakReplies) speaker.speak(message)
    }
}

/** نسخة واحدة من المحرك للتطبيق كله. */
object NovaAgent {
    @Volatile private var engine: NovaEngine? = null

    fun get(context: Context): NovaEngine {
        val existing = engine
        if (existing != null) return existing
        synchronized(this) {
            val created = engine ?: NovaEngine(context).also { engine = it }
            return created
        }
    }
}
