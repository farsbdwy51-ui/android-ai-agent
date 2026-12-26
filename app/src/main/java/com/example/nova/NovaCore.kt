package com.example.nova

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.speech.tts.TextToSpeech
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

/**
 * الحالة المشتركة بين الواجهة والخدمة والمحرك (بدون أي اتصال سحابي).
 */
object NovaBus {
    private var seq = 0L

    val state = MutableStateFlow(NovaState.IDLE)
    val logs = MutableStateFlow<List<NovaLog>>(emptyList())
    val screen = MutableStateFlow<Bitmap?>(null)
    val sharing = MutableStateFlow(false)
    val currentGoal = MutableStateFlow("")
    val currentStep = MutableStateFlow("")
    val foregroundApp = MutableStateFlow("")
    val pendingConfirm = MutableStateFlow<NovaAction?>(null)

    @Volatile var stopRequested: Boolean = false
    @Volatile var approved: Boolean = false
    @Volatile var denied: Boolean = false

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
        get() = sp.getString("model", "gemini-3.5-flash-lite") ?: "gemini-3.5-flash-lite"
        set(value) = sp.edit().putString("model", value.trim()).apply()

    var speakReplies: Boolean
        get() = sp.getBoolean("speak", false)
        set(value) = sp.edit().putBoolean("speak", value).apply()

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
        val all = (taskMemory() + line).takeLast(10)
        sp.edit().putString("tasks", all.joinToString("\n")).apply()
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

/** كلام قصير بالعربي (اختياري). */
class NovaSpeaker(context: Context) {
    private var tts: TextToSpeech? = null
    private var ready = false

    init {
        try {
            tts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val r = tts?.setLanguage(Locale("ar", "EG"))
                    ready = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
                }
            }
        } catch (e: Exception) {
            Log.w("NOVA", "TTS init failed", e)
        }
    }

    fun speak(text: String) {
        if (!ready || text.isBlank()) return
        try {
            tts?.speak(text.take(160), TextToSpeech.QUEUE_FLUSH, null, "nova")
        } catch (e: Exception) {
            Log.w("NOVA", "TTS speak failed", e)
        }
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

        val prompt = buildPrompt(goal, screenTree, foregroundPkg, foregroundLabel, isGame, gameNotes, history, screenBitmap != null)
        val withImage = buildParts(prompt, screenBitmap)
        val textOnly = org.json.JSONArray().put(JSONObject().put("text", prompt))

        val attempts = ArrayList<Pair<String, org.json.JSONArray>>()
        attempts.add(Pair(settings.model, withImage))
        if (screenBitmap != null) attempts.add(Pair(settings.model, textOnly))
        for (fallback in listOf("gemini-3.5-flash-lite", "gemini-helium", "gemini-3.8-flash")) {
            if (fallback != settings.model) attempts.add(Pair(fallback, textOnly))
        }

        var lastError = "مش قادر أوصل لنموذج Gemini."
        for (attempt in attempts) {
            val model = attempt.first
            val parts = attempt.second
            val result = call(key, model, parts)
            if (result.first) {
                if (model != settings.model) {
                    NovaBus.log("WARN", "الموديل ${settings.model} مش متاح، اشتغلت على $model.")
                }
                return parseAction(result.second)
            }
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
        if (history.isNotEmpty()) {
            appendLine("آخر الخطوات ونتيجتها:")
            history.takeLast(8).forEach { appendLine("- $it") }
            appendLine()
        }
        appendLine("قواعد إلزامية:")
        appendLine("1) نفّذ خطوة واحدة فقط في كل رد، هي أفضل خطوة تالية. متكلمش كتير.")
        appendLine("2) لو فيه عنصر واضح بنص، استخدم tapText بالنص الظاهر بالحرف.")
        appendLine("3) لو مفيش نص واضح، استخدم tap بإحداثيات نسبة من 0 إلى 1 (x,y) بالنسبة لعرض وطول الشاشة.")
        appendLine("4) للكتابة: اضغط على الحقل الأول (tapText) وبعدين type.")
        appendLine("5) لو الهدف خلص فعلاً: type=\"done\".")
        appendLine("6) لو محتاج قرار من المستخدم: type=\"ask\" واكتب السؤال في reason.")
        appendLine("7) أي خطوة خطيرة (حذف، دفع فلوس، إرسال رسالة، إلغاء تثبيت، تغيير كلمة سر): risky=true.")
        appendLine("8) في الألعاب التنافسية أونلاين: ممنوع أي غش أو تجاوز لمكافحة الغش. العب بقواعد اللعبة فقط.")
        appendLine("9) لو التطبيق مش بيسمح بالتحكم (لعبة كانفس بدون عناصر وصفية): متدّعيش إنك بتتحكم، قول إن ده مش متاح أو اطلب تفعيل تحكم اللمس.")
        appendLine("10) ضع في verify نص متوقع ظهوره بعد نجاح الخطوة (أو سيبها فاضية).")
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

        NovaBus.state.value = NovaState.RUNNING
        NovaBus.log("INFO", "بدأت: $goal")
        val history = mutableListOf<String>()
        var step = 0
        var lastTree = ""

        while (step < 20 && !NovaBus.stopRequested) {
            step += 1
            NovaBus.currentStep.value = "خطوة $step من 20"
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
                NovaBus.log("WARN", action.reason.ifBlank { "محتاج قرار منك." })
                if (settings.speakReplies) speaker.speak(action.reason)
                return
            }
            if (action.risky) {
                NovaBus.pendingConfirm.value = action
                NovaBus.state.value = NovaState.WAITING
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
            history.add(
                "${describe(action)} => " + when {
                    !ok -> "الإجراء اترفض"
                    verified -> "نجح"
                    else -> "اتنفذ لكن الشاشة متغيرتش زي المتوقع"
                }
            )
            NovaBus.log(if (ok) "OK" else "WARN", history.last())
        }

        if (NovaBus.stopRequested) {
            NovaBus.state.value = NovaState.STOPPED
        } else {
            finish("وقفت بعد 20 خطوة. لو لسه محتاج تكمل، ابعت الأمر تاني.")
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
    }

    private fun finish(message: String) {
        NovaBus.state.value = NovaState.DONE
        NovaBus.currentStep.value = ""
        NovaBus.log("OK", message)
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
