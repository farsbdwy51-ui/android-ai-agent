package com.example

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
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
import com.example.nova.GameCatalog
import com.example.nova.NovaAgent
import com.example.nova.NovaBus
import com.example.nova.NovaSettings
import com.example.nova.NovaState
import com.example.nova.ScreenShareService
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.delay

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
                        NovaDashboard()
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

private fun overlayEnabled(context: Context): Boolean = Settings.canDrawOverlays(context)

private fun notificationsEnabled(context: Context): Boolean =
    NotificationManagerCompat.from(context).areNotificationsEnabled()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NovaDashboard() {
    val context = LocalContext.current
    val settings = remember { NovaSettings(context) }
    val engine = remember { NovaAgent.get(context) }

    val state by NovaBus.state.collectAsState()
    val logs by NovaBus.logs.collectAsState()
    val screen by NovaBus.screen.collectAsState()
    val sharing by NovaBus.sharing.collectAsState()
    val pending by NovaBus.pendingConfirm.collectAsState()
    val currentStep by NovaBus.currentStep.collectAsState()
    val foreground by NovaBus.foregroundApp.collectAsState()

    var command by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf(settings.apiKey) }
    var modelName by remember { mutableStateOf(settings.model) }
    var gameNotes by remember { mutableStateOf("") }
    var tick by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) {
        while (true) {
            tick += 1
            delay(1500)
        }
    }

    val accOn = remember(tick) { accessibilityEnabled(context) }
    val overlayOn = remember(tick) { overlayEnabled(context) }
    val notifOn = remember(tick) { notificationsEnabled(context) }
    val fgLabel = remember(foreground) { GameCatalog.label(context, foreground) }
    val fgIsGame = remember(foreground) { GameCatalog.isGame(context, foreground) }

    LaunchedEffect(foreground) {
        if (foreground.isNotBlank()) {
            gameNotes = settings.gameProfile(foreground) ?: ""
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
            NovaBus.log("WARN", "موافقة مشاركة الشاشة اتلغت.")
        }
    }

    val voiceLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!spoken.isNullOrBlank()) {
            command = spoken
            NovaBus.log("INFO", "سمعت: $spoken")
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
            NovaBus.log("ERR", "مفيش خدمة تحويل كلام على الجهاز. استخدم الكتابة.")
        }
    }

    fun startSharing() {
        try {
            val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
            projectionLauncher.launch(manager.createScreenCaptureIntent())
        } catch (e: Exception) {
            NovaBus.log("ERR", "مش قادر أفتح طلب مشاركة الشاشة: ${e.message ?: "خطأ"}")
        }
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
                    Column {
                        Text("NOVA AI", fontWeight = FontWeight.Bold, fontSize = 20.sp)
                        Text("وكيل تحكم حقيقي على الموبايل", fontSize = 11.sp)
                    }
                },
                actions = {
                    Box(
                        modifier = Modifier
                            .padding(end = 12.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .background(stateColor)
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(stateLabel, color = Color.White, fontSize = 12.sp)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(vertical = 12.dp)
        ) {
            // 1) الشاشة المباشرة
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("الشاشة المباشرة", fontWeight = FontWeight.Bold)
                            Text(
                                if (sharing) "بتشارك" else "مقفولة",
                                color = if (sharing) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error,
                                fontSize = 12.sp
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        val bmp = screen
                        if (bmp != null) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "الشاشة المباشرة",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 380.dp)
                                    .clip(RoundedCornerShape(10.dp)),
                                contentScale = ContentScale.Fit
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(140.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "لما تشغّل مشاركة الشاشة، هتشوف هنا اللي الوكيل بيعمله لحظة بلحظة",
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(16.dp)
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { startSharing() },
                                modifier = Modifier.weight(1f),
                                enabled = !sharing
                            ) { Text("ابدأ مشاركة الشاشة") }
                            OutlinedButton(
                                onClick = {
                                    context.startService(ScreenShareService.stopIntent(context))
                                },
                                modifier = Modifier.weight(1f),
                                enabled = sharing
                            ) { Text("إيقاف المشاركة") }
                        }
                    }
                }
            }

            // 2) الأمر + الإيقاف الطارئ
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("الأمر", fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = command,
                            onValueChange = { command = it },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text("مثال: افتح يوتيوب وابحث عن قرآن") },
                            maxLines = 3
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    if (command.isNotBlank()) {
                                        engine.start(command)
                                        NovaBus.log("INFO", "أمر جديد: $command")
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                enabled = state != NovaState.RUNNING
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("نفّذ")
                            }
                            OutlinedButton(
                                onClick = { startVoice() },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Mic, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("اتكلم")
                            }
                            Button(
                                onClick = {
                                    engine.stop("إيقاف طارئ")
                                    context.startService(ScreenShareService.stopIntent(context))
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                            ) {
                                Icon(Icons.Default.Stop, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("إيقاف")
                            }
                        }
                        if (currentStep.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(currentStep, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }

            // 3) تأكيد خطوة خطيرة
            val confirm = pending
            if (confirm != null) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("خطوة محتاجة موافقتك", fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(4.dp))
                            Text(confirm.reason.ifBlank { confirm.type }, fontSize = 13.sp)
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { NovaBus.approve() }) { Text("موافق") }
                                OutlinedButton(onClick = { NovaBus.deny() }) { Text("إلغاء") }
                            }
                        }
                    }
                }
            }

            // 4) الأذونات
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("الأذونات", fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(6.dp))
                        PermissionRow(
                            title = "خدمة إمكانية الوصول (التحكم)",
                            granted = accOn,
                            onEnable = {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            }
                        )
                        PermissionRow(
                            title = "العرض فوق التطبيقات (المؤشرات)",
                            granted = overlayOn,
                            onEnable = {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${context.packageName}")
                                    )
                                )
                            }
                        )
                        PermissionRow(
                            title = "الإشعارات",
                            granted = notifOn,
                            onEnable = {
                                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                context.startActivity(intent)
                            }
                        )
                    }
                }
            }

            // 5) مفتاح النموذج
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("مفتاح Gemini (على جهازك فقط)", fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            placeholder = { Text("AIza...") }
                        )
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = modelName,
                            onValueChange = { modelName = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("الموديل") }
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    settings.apiKey = apiKey
                                    settings.model = modelName
                                    NovaBus.log("OK", "اتحفظ المفتاح على الجهاز.")
                                }
                            ) { Text("احفظ") }
                            OutlinedButton(
                                onClick = {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey"))
                                    )
                                }
                            ) { Text("هات مفتاح") }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "المفتاح بيتخزن جوه التطبيق على تليفونك بس، ومش بيتبعت لأي حد غير جوجل. ولو مشاركة الشاشة شغالة، صورة من الشاشة بتتبعت لجوجل مع الأمر عشان الوكيل يشوف اللي ظاهر.",
                            fontSize = 11.sp
                        )
                    }
                }
            }

            // 6) وضع الألعاب
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("وضع الألعاب", fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            if (foreground.isBlank()) "التطبيق الحالي: -" else "التطبيق الحالي: $fgLabel ($foreground)",
                            fontSize = 12.sp
                        )
                        Text(
                            if (fgIsGame) "متصنّف: لعبة" else "متصنّف: مش لعبة",
                            fontSize = 12.sp
                        )
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = gameNotes,
                            onValueChange = { gameNotes = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("ملاحظات اللعبة (تتحفظ لكل لعبة)") },
                            maxLines = 2
                        )
                        Spacer(Modifier.height(6.dp))
                        Button(
                            onClick = {
                                if (foreground.isNotBlank()) {
                                    settings.saveGameProfile(foreground, gameNotes)
                                    NovaBus.log("OK", "اتحفظ ملف اللعبة لـ $fgLabel")
                                }
                            },
                            enabled = foreground.isNotBlank()
                        ) { Text("احفظ ملف اللعبة") }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "NOVA بيتحكم في اللعبة بالعناصر اللي اللعبة بتعرضها فعلاً. الألعاب اللي شغالة على Canvas من غير عناصر وصفية مش هينفع يتحكم فيها، وهيقولك كده بصراحة. وفي الألعاب التنافسية أونلاين مفيش غش ومفيش تجاوز لمكافحة الغش.",
                            fontSize = 11.sp
                        )
                    }
                }
            }

            // 7) السجل
            item {
                Text("سجل التنفيذ", fontWeight = FontWeight.Bold)
            }
            val shown = logs.takeLast(40)
            if (shown.isEmpty()) {
                item {
                    Text("مفيش خطوات لسه.", fontSize = 12.sp)
                }
            }
            items(shown) { line ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = if (line.kind == "OK") Icons.Default.CheckCircle else Icons.Default.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = when (line.kind) {
                            "OK" -> Color(0xFF2E7D32)
                            "ERR" -> Color(0xFFC62828)
                            "WARN" -> Color(0xFFEF6C00)
                            else -> MaterialTheme.colorScheme.primary
                        }
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(line.text, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(title: String, granted: Boolean, onEnable: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = if (granted) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error
            )
            Spacer(Modifier.width(8.dp))
            Text(title, fontSize = 13.sp)
        }
        if (granted) {
            Text("مفعّل", color = Color(0xFF2E7D32), fontSize = 12.sp)
        } else {
            TextButton(onClick = onEnable) { Text("فعّل") }
        }
    }
}
