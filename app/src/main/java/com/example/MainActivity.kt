package com.example

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import com.example.nova.ChatMsg
import com.example.nova.ModelCatalog
import com.example.nova.ModelTester
import com.example.nova.NovaAgent
import com.example.nova.NovaBus
import com.example.nova.NovaService
import com.example.nova.NovaVoiceLoop
import com.example.nova.NovaSettings
import com.example.nova.NovaState
import com.example.nova.ScreenShareService
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MyApplicationTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        NovaChatScreen()
                    }
                }
            }
        }
    }
}

private fun accessibilityEnabled(context: Context): Boolean {
    return try {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        enabled.split(':').any { it.startsWith(context.packageName) }
    } catch (e: Exception) {
        false
    }
}

private fun notificationsEnabled(context: Context): Boolean =
    NotificationManagerCompat.from(context).areNotificationsEnabled()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NovaChatScreen() {
    val context = LocalContext.current
    val settings = remember { NovaSettings(context) }
    val engine = remember { NovaAgent.get(context) }
    val scope = rememberCoroutineScope()

    val state by NovaBus.state.collectAsState()
    val chat by NovaBus.chat.collectAsState()
    val screen by NovaBus.screen.collectAsState()
    val sharing by NovaBus.sharing.collectAsState()
    val pending by NovaBus.pendingConfirm.collectAsState()
    val currentStep by NovaBus.currentStep.collectAsState()

    var input by remember { mutableStateOf("") }
    var voiceMode by remember { mutableStateOf(false) }
    val voiceState by NovaBus.voiceState.collectAsState()
    val voiceLoop = remember {
        NovaVoiceLoop(context) { text ->
            if (text.isNotBlank()) {
                if (settings.apiKey.isBlank() || settings.model.isBlank()) {
                    NovaBus.say("user", text)
                    NovaBus.say("error", "محتاج المفتاح والموديل الأول. افتح الإعدادات.")
                } else {
                    engine.start(text)
                }
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose { voiceLoop.stop() }
    }
    val micPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            voiceLoop.start()
            voiceMode = true
            NovaBus.say("nova", "وضع الصوت شغال. اتكلم وأنا هنفذ وأرد عليك، ومن غير ما تلمس حاجة.")
        } else {
            NovaBus.say("error", "محتاج إذن المايك عشان أسمعك.")
        }
    }
    var showSettings by remember { mutableStateOf(false) }
    var showScreen by remember { mutableStateOf(true) }
    var tick by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) {
        while (true) {
            tick += 1
            delay(1500)
        }
    }

    LaunchedEffect(Unit) {
        if (settings.background) NovaService.start(context)
    }

    val accOn = remember(tick) { accessibilityEnabled(context) }
    val overlayOn = remember(tick) { Settings.canDrawOverlays(context) }
    val notifOn = remember(tick) { notificationsEnabled(context) }
    val listState = rememberLazyListState()

    LaunchedEffect(chat.size, pending) {
        if (chat.isNotEmpty()) {
            try {
                listState.animateScrollToItem((chat.size - 1).coerceAtLeast(0))
            } catch (_: Exception) {
            }
        }
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            val intent = ScreenShareService.startIntent(context, result.resultCode, data)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } else {
            NovaBus.say("nova", "مشاركة الشاشة اتلغت. من غيرها مش هشوف صورة الشاشة ولا هرسم مؤشرات الحركة.")
        }
    }

    val voiceLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!spoken.isNullOrBlank()) {
            input = spoken
        }
    }

    fun startVoice() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-EG")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "اتكلم… NOVA سامعك")
        }
        try {
            voiceLauncher.launch(intent)
        } catch (e: Exception) {
            NovaBus.say("error", "مفيش خدمة تحويل كلام على الجهاز. اكتب الأمر.")
        }
    }

    fun startSharing() {
        try {
            val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                as android.media.projection.MediaProjectionManager
            projectionLauncher.launch(manager.createScreenCaptureIntent())
        } catch (e: Exception) {
            NovaBus.say("error", "مش قادر أفتح طلب مشاركة الشاشة: ${e.message ?: "خطأ"}")
        }
    }

    fun send() {
        val text = input.trim()
        if (text.isEmpty()) return
        input = ""
        if (settings.apiKey.isBlank()) {
            NovaBus.say("user", text)
            NovaBus.say("error", "محتاج مفتاح Gemini الأول. افتح الإعدادات وحط المفتاح، وبعدها اختار موديل.")
            showSettings = true
            return
        }
        if (settings.model.isBlank()) {
            NovaBus.say("user", text)
            NovaBus.say("error", "اختار موديل من الإعدادات الأول.")
            showSettings = true
            return
        }
        engine.start(text)
    }

    val stateLabel = when (state) {
        NovaState.IDLE -> "جاهز"
        NovaState.RUNNING -> "بينفّذ"
        NovaState.WAITING -> "مستني قرارك"
        NovaState.DONE -> "خلص"
        NovaState.ERROR -> "خطأ"
        NovaState.STOPPED -> "متوقف"
    }
    val stateColor = when (state) {
        NovaState.RUNNING -> Color(0xFF1B5E20)
        NovaState.WAITING -> Color(0xFFE65100)
        NovaState.ERROR -> Color(0xFFB71C1C)
        NovaState.DONE -> Color(0xFF0D47A1)
        else -> Color(0xFF37474F)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("NOVA AI", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Spacer(Modifier.width(8.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(20.dp))
                                .background(stateColor)
                                .padding(horizontal = 10.dp, vertical = 3.dp)
                        ) {
                            Text(stateLabel, color = Color.White, fontSize = 11.sp)
                        }
                    }
                },
                actions = {
                    IconButton(onClick = {
                        if (voiceMode) {
                            voiceLoop.stop()
                            voiceMode = false
                            NovaBus.say("nova", "قفلت وضع الصوت.")
                        } else {
                            micPermission.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }) {
                        Icon(
                            Icons.Default.Mic,
                            contentDescription = "وضع الصوت المستمر",
                            tint = if (voiceMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    FilledIconButton(
                        onClick = {
                            voiceLoop.stop()
                            voiceMode = false
                            engine.stop("إيقاف طارئ")
                            context.startService(ScreenShareService.stopIntent(context))
                        },
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = Color.White
                        )
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = "إيقاف طارئ")
                    }
                    Spacer(Modifier.width(4.dp))
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Default.Settings, contentDescription = "الإعدادات")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        },
        bottomBar = {
            Surface(tonalElevation = 4.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .imePadding(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledIconButton(onClick = { startVoice() }) {
                        Icon(Icons.Default.Mic, contentDescription = "اتكلم")
                    }
                    Spacer(Modifier.width(6.dp))
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        modifier = Modifier.weight(1f),
                        maxLines = 3,
                        placeholder = { Text("اكتب أمرك…", fontSize = 13.sp) }
                    )
                    Spacer(Modifier.width(6.dp))
                    FilledIconButton(
                        onClick = { send() },
                        enabled = input.isNotBlank()
                    ) {
                        Icon(Icons.Default.Send, contentDescription = "إرسال")
                    }
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (!accOn || !overlayOn) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            when {
                                !accOn && !overlayOn -> "محتاج تفعّل: إمكانية الوصول + العرض فوق التطبيقات"
                                !accOn -> "محتاج تفعّل خدمة إمكانية الوصول"
                                else -> "محتاج تفعّل العرض فوق التطبيقات"
                            },
                            fontSize = 12.sp,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { showSettings = true }) { Text("فعّل") }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = { showScreen = !showScreen }) {
                    Text(if (showScreen) "إخفاء الشاشة" else "إظهار الشاشة", fontSize = 12.sp)
                }
                Spacer(Modifier.weight(1f))
                if (voiceMode) {
                    Text(
                        when (voiceState) {
                            "listening" -> "🎙 بيسمع"
                            "thinking" -> "🤔 بيفكر"
                            "speaking" -> "🔊 بيتكلم"
                            else -> "🎙 وضع الصوت"
                        },
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    if (sharing) "الشاشة بتتشارك" else "الشاشة مش بتتشارك",
                    fontSize = 11.sp,
                    color = if (sharing) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error
                )
                Spacer(Modifier.width(6.dp))
                TextButton(onClick = {
                    if (sharing) {
                        context.startService(ScreenShareService.stopIntent(context))
                    } else {
                        startSharing()
                    }
                }) {
                    Text(if (sharing) "إيقاف المشاركة" else "ابدأ المشاركة", fontSize = 12.sp)
                }
            }

            if (showScreen) {
                val bmp = screen
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "الشاشة المباشرة",
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 190.dp)
                            .padding(horizontal = 8.dp)
                            .clip(RoundedCornerShape(10.dp)),
                        contentScale = ContentScale.Fit
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(80.dp)
                            .padding(horizontal = 8.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("لما تشغّل مشاركة الشاشة، هتشوف هنا اللي الوكيل بيعمله", fontSize = 11.sp)
                    }
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(vertical = 8.dp)
            ) {
                if (chat.isEmpty()) {
                    item {
                        Bubble(
                            ChatMsg(
                                id = -1,
                                role = "nova",
                                text = "أنا NOVA. اكتب أمرك أو دوس المايك وقولي عايز إيه — وأنا هنفذه على الموبايل وأوريك كل خطوة."
                            )
                        )
                    }
                }
                items(chat) { msg -> Bubble(msg) }
                val confirm = pending
                if (confirm != null) {
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Text("خطوة محتاجة موافقتك", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                Text(confirm.reason.ifBlank { confirm.type }, fontSize = 12.sp)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { NovaBus.approve() }) { Text("موافق") }
                                    OutlinedButton(onClick = { NovaBus.deny() }) { Text("إلغاء") }
                                }
                            }
                        }
                    }
                }
                if (currentStep.isNotBlank()) {
                    item {
                        Text(
                            currentStep,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 6.dp)
                        )
                    }
                }
            }
        }
    }

    if (showSettings) {
        SettingsDialog(
            settings = settings,
            accOn = accOn,
            overlayOn = overlayOn,
            notifOn = notifOn,
            onClose = { showSettings = false },
            onOpenAccessibility = {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            },
            onOpenOverlay = {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}")
                    )
                )
            },
            onOpenNotifications = {
                context.startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                )
            },
            scope = scope
        )
    }
}

@Composable
private fun Bubble(msg: ChatMsg) {
    val isUser = msg.role == "user"
    val color = when (msg.role) {
        "user" -> MaterialTheme.colorScheme.primaryContainer
        "error" -> MaterialTheme.colorScheme.errorContainer
        "action" -> MaterialTheme.colorScheme.surfaceVariant
        else -> MaterialTheme.colorScheme.secondaryContainer
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.Start else Arrangement.End
    ) {
        Surface(
            color = color,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.widthIn(max = 300.dp)
        ) {
            Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                if (msg.role == "action" || msg.role == "error") {
                    Text(
                        if (msg.role == "action") "خطوة" else "خطأ",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Text(msg.text, fontSize = if (msg.role == "action") 12.sp else 14.sp)
            }
        }
    }
}

@Composable
private fun SettingsDialog(
    settings: NovaSettings,
    accOn: Boolean,
    overlayOn: Boolean,
    notifOn: Boolean,
    onClose: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenOverlay: () -> Unit,
    onOpenNotifications: () -> Unit,
    scope: kotlinx.coroutines.CoroutineScope
) {
    val ctx = LocalContext.current
    var apiKey by remember { mutableStateOf(settings.apiKey) }
    var picked by remember { mutableStateOf(settings.model) }
    var models by remember { mutableStateOf<List<String>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val testResults = remember { mutableStateMapOf<String, Pair<Boolean, String>>() }
    val testing = remember { mutableStateMapOf<String, Boolean>() }
    val engineLocal = remember { NovaAgent.get(ctx) }
    val voices = remember { engineLocal.arabicVoices() }
    var speak by remember { mutableStateOf(settings.speakReplies) }
    var backgroundOn by remember { mutableStateOf(settings.background) }
    var voice by remember { mutableStateOf(settings.voiceName) }
    var budget by remember { mutableStateOf(settings.stepBudget.toString()) }

    fun voiceLabel(v: android.speech.tts.Voice): String {
        val quality = when {
            v.quality >= 500 -> "ممتاز"
            v.quality >= 400 -> "عالي"
            v.quality >= 300 -> "عادي"
            else -> "ضعيف"
        }
        val net = if (v.isNetworkConnectionRequired) " • نت" else ""
        return "${v.locale.toLanguageTag()} • $quality$net • ${v.name.substringAfterLast('#').take(20)}"
    }

    AlertDialog(
        onDismissRequest = onClose,
        confirmButton = {
            TextButton(onClick = {
                settings.apiKey = apiKey
                if (picked.isNotBlank()) settings.model = picked
                settings.speakReplies = speak
                settings.background = backgroundOn
                settings.stepBudget = budget.toIntOrNull() ?: settings.stepBudget
                if (voice.isNotBlank()) engineLocal.setVoice(voice)
                if (backgroundOn) NovaService.start(ctx) else NovaService.stop(ctx)
                NovaBus.say(
                    "nova",
                    "الإعدادات اتحفظت. الموديل: ${if (picked.isBlank()) "لسه مش مختار" else picked}"
                )
                onClose()
            }) { Text("احفظ") }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text("قفل") }
        },
        title = { Text("الإعدادات", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 430.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("مفتاح Gemini (بيتخزن على جهازك فقط)", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    placeholder = { Text("AIza...") }
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            loading = true
                            message = ""
                            scope.launch {
                                val list = withContext(Dispatchers.IO) { ModelCatalog.fetch(apiKey) }
                                models = list
                                loading = false
                                message = if (list.isEmpty()) {
                                    "مفيش موديلات رجعت. راجع المفتاح والنت."
                                } else {
                                    "لاقيت ${list.size} موديل. اختار واحد."
                                }
                            }
                        },
                        enabled = !loading && apiKey.isNotBlank()
                    ) { Text(if (loading) "بيجيب…" else "جِب الموديلات") }
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey"))
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            try {
                                ctx.startActivity(intent)
                            } catch (_: Exception) {
                            }
                        }
                    ) { Text("هات مفتاح") }
                }
                if (message.isNotBlank()) {
                    Text(message, fontSize = 11.sp)
                }
                if (models.isNotEmpty()) {
                    Text("الموديل المختار: ${if (picked.isBlank()) "مفيش" else picked}", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    Text("دوس «اختبر» على أي موديل عشان تعرف شغال بمفتاحك ولا لأ.", fontSize = 11.sp)
                    models.forEach { model ->
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = picked == model,
                                    onClick = { picked = model }
                                )
                                Text(model, fontSize = 12.sp, modifier = Modifier.weight(1f))
                                TextButton(
                                    enabled = testing[model] != true && apiKey.isNotBlank(),
                                    onClick = {
                                        testing[model] = true
                                        scope.launch {
                                            val result = withContext(Dispatchers.IO) {
                                                ModelTester.test(apiKey, model)
                                            }
                                            testResults[model] = result
                                            testing[model] = false
                                        }
                                    }
                                ) {
                                    Text(if (testing[model] == true) "بيختبر…" else "اختبر", fontSize = 11.sp)
                                }
                            }
                            val result = testResults[model]
                            if (result != null) {
                                Text(
                                    if (result.first) "✓ شغال: ${result.second}" else "✗ ${result.second}",
                                    fontSize = 11.sp,
                                    color = if (result.first) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(start = 8.dp, bottom = 4.dp)
                                )
                            }
                        }
                    }
                } else if (picked.isNotBlank()) {
                    Text("الموديل المختار دلوقتي: $picked", fontSize = 12.sp)
                }

                HorizontalDivider()
                Text("الصوت", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("يرد بصوت", fontSize = 12.sp)
                    Switch(checked = speak, onCheckedChange = { speak = it })
                }
                if (voices.isEmpty()) {
                    Text("لسه مفيش أصوات عربية جاهزة على الجهاز. ثبّت Google TTS ونزّل صوت عربي.", fontSize = 11.sp)
                } else {
                    Text("اختار الصوت (${voices.size} صوت عربي متاح):", fontSize = 11.sp)
                    voices.take(12).forEach { v ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = voice == v.name, onClick = { voice = v.name })
                            Text(voiceLabel(v), fontSize = 11.sp)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        if (voice.isNotBlank()) engineLocal.setVoice(voice)
                        settings.speakReplies = true
                        engineLocal.testVoice()
                    }) { Text("اختبر الصوت", fontSize = 12.sp) }
                }

                HorizontalDivider()
                Text("الخلفية والتنفيذ", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("شغال دايمًا في الخلفية (إشعار ثابت)", fontSize = 12.sp)
                    Switch(checked = backgroundOn, onCheckedChange = { backgroundOn = it })
                }
                OutlinedTextField(
                    value = budget,
                    onValueChange = { budget = it.filter { ch -> ch.isDigit() }.take(3) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("أقصى عدد خطوات للمهمة (5 - 400)") }
                )

                HorizontalDivider()
                Text("الذاكرة (على جهازك فقط)", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                Text("${settings.memoryCount()} حاجة محفوظة: أوامر سابقة وملاحظات تطبيقات.", fontSize = 11.sp)
                OutlinedButton(onClick = {
                    settings.clearMemory()
                    NovaBus.say("nova", "مسحت الذاكرة.")
                }) { Text("امسح الذاكرة", fontSize = 12.sp) }

                HorizontalDivider()
                Text("الأذونات", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                PermissionLine("خدمة إمكانية الوصول", accOn, onOpenAccessibility)
                PermissionLine("العرض فوق التطبيقات", overlayOn, onOpenOverlay)
                PermissionLine("الإشعارات", notifOn, onOpenNotifications)
                HorizontalDivider()
                Text(
                    "لو مشاركة الشاشة شغالة، صورة من الشاشة بتتبعت لجوجل مع الأمر عشان الوكيل يشوف اللي ظاهر. المفتاح والصورة مش بيتبعتوا لأي حد تاني.",
                    fontSize = 11.sp
                )
            }
        }
    )
}

@Composable
private fun PermissionLine(title: String, granted: Boolean, onEnable: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(title, fontSize = 12.sp)
        if (granted) {
            Text("مفعّل", color = Color(0xFF2E7D32), fontSize = 11.sp)
        } else {
            TextButton(onClick = onEnable) { Text("فعّل", fontSize = 11.sp) }
        }
    }
}
