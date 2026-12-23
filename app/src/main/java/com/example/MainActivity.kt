package com.example

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.agent.AgentController
import com.example.agent.AgentStatus
import com.example.agent.LogType
import com.example.service.AndroidAgentAccessibilityService
import com.example.service.FloatingAgentService
import com.example.ui.theme.MyApplicationTheme
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory
import com.google.firebase.appcheck.recaptcha.RecaptchaAppCheckProviderFactory

private const val TAG = "AppCheckInit"
private const val DEBUG_TOKEN_EXTRA = "FIREBASE_APPCHECK_DEBUG_TOKEN"
private const val DEBUG_STORE_PREFIX = "com.google.firebase.appcheck.debug.store."
private const val DEBUG_SECRET_KEY = "com.google.firebase.appcheck.debug.DEBUG_SECRET"
private const val RECAPTCHA_SITE_KEY_RES = "recaptcha_site_key"

fun configureAppCheck(context: Context, intent: Intent?) {
    try {
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }

        if (BuildConfig.DEBUG) {
            val debugToken = intent?.getStringExtra(DEBUG_TOKEN_EXTRA)
            if (!debugToken.isNullOrEmpty()) {
                val persistenceKey = FirebaseApp.getInstance().persistenceKey
                val prefs = context.appContextSafePrefs(persistenceKey)
                prefs.edit().putString(DEBUG_SECRET_KEY, debugToken).commit()
                Log.d(TAG, "App Check debug secret configured successfully.")
            }
            FirebaseAppCheck.getInstance().installAppCheckProviderFactory(
                DebugAppCheckProviderFactory.getInstance()
            )
            Log.d(TAG, "DebugAppCheckProviderFactory installed.")
        } else {
            val resId = context.resources.getIdentifier(RECAPTCHA_SITE_KEY_RES, "string", context.packageName)
            if (resId != 0) {
                val siteKey = context.getString(resId)
                if (siteKey.isNotBlank()) {
                    FirebaseAppCheck.getInstance().installAppCheckProviderFactory(
                        RecaptchaAppCheckProviderFactory.getInstance(siteKey)
                    )
                }
            }
        }
    } catch (e: Exception) {
        Log.e(TAG, "Failed to initialize Firebase App Check", e)
    }
}

private fun Context.appContextSafePrefs(persistenceKey: String) =
    getSharedPreferences("$DEBUG_STORE_PREFIX$persistenceKey", Context.MODE_PRIVATE)

class MainActivity : ComponentActivity() {

    private lateinit var agentController: AgentController

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        // Handle permissions result
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureAppCheck(this, intent)
        enableEdgeToEdge()

        agentController = AgentController(this)

        // Request runtime permissions
        val permissionsToRequest = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionsToRequest.add(Manifest.permission.RECORD_AUDIO)
        }
        if (permissionsToRequest.isNotEmpty()) {
            requestPermissionLauncher.launch(permissionsToRequest.toTypedArray())
        }

        setContent {
            MyApplicationTheme {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        MainScreen(agentController = agentController)
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        agentController.release()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(agentController: AgentController) {
    val context = LocalContext.current
    var goalText by remember { mutableStateOf("") }
    val agentStatus by agentController.status.collectAsState()
    val logs by agentController.logs.collectAsState()

    var isFloatingServiceRunning by remember { mutableStateOf(false) }

    // Check accessibility service state
    val isAccessibilityEnabled = remember {
        try {
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
            enabledServices?.contains(context.packageName) == true
        } catch (e: Exception) {
            false
        }
    }

    // Check overlay permission state
    val isOverlayEnabled = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Android AI Agent - وكيل الذكاء الاصطناعي", fontWeight = FontWeight.Bold) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Permissions & Status Card
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("حالة الأذونات والخدمات:", fontWeight = FontWeight.Bold, fontSize = 16.sp)

                        PermissionRow(
                            title = "خدمة إمكانية الوصول (Accessibility)",
                            isGranted = isAccessibilityEnabled,
                            onOpenSettings = {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            }
                        )

                        PermissionRow(
                            title = "العرض فوق التطبيقات (Overlay)",
                            isGranted = isOverlayEnabled,
                            onOpenSettings = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                    val intent = Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${context.packageName}")
                                    )
                                    context.startActivity(intent)
                                }
                            }
                        )
                    }
                }
            }

            // Agent Status Card
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = when (agentStatus) {
                            AgentStatus.RUNNING -> MaterialTheme.colorScheme.primaryContainer
                            AgentStatus.WAITING_CONFIRMATION -> MaterialTheme.colorScheme.tertiaryContainer
                            AgentStatus.ERROR -> MaterialTheme.colorScheme.errorContainer
                            else -> MaterialTheme.colorScheme.secondaryContainer
                        }
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text("حالة الوكيل:", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = when (agentStatus) {
                                    AgentStatus.IDLE -> "في وضع الاستعداد"
                                    AgentStatus.RUNNING -> "قيد التنفيذ الذكي..."
                                    AgentStatus.WAITING_CONFIRMATION -> "بانتظار تأكيد الإجراء الحساس"
                                    AgentStatus.PAUSED -> "متوقف مؤقتاً"
                                    AgentStatus.DONE -> "اكتمل الهدف بنجاح"
                                    AgentStatus.ERROR -> "حدث خطأ أو توقف"
                                },
                                fontWeight = FontWeight.Bold,
                                fontSize = 16.sp
                            )
                        }

                        if (agentStatus == AgentStatus.RUNNING || agentStatus == AgentStatus.WAITING_CONFIRMATION) {
                            Button(
                                onClick = { agentController.stopAgent() },
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                            ) {
                                Icon(Icons.Default.Stop, contentDescription = null)
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("إيقاف طارئ")
                            }
                        } else if (agentStatus == AgentStatus.WAITING_CONFIRMATION) {
                            Button(
                                onClick = { agentController.resumeAfterConfirmation() },
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                            ) {
                                Text("تأكيد ومتابعة")
                            }
                        }
                    }
                }
            }

            // Goal Input Card
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("أمر الوكيل الذكي (Goal):", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        OutlinedTextField(
                            value = goalText,
                            onValueChange = { goalText = it },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text("مثال: افتح تطبيق الواتساب وابحث عن أحمد...") },
                            maxLines = 3
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    agentController.startAgent(goalText)
                                },
                                modifier = Modifier.weight(1f),
                                enabled = agentStatus == AgentStatus.IDLE || agentStatus == AgentStatus.DONE || agentStatus == AgentStatus.ERROR
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null)
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("بدء الوكيل")
                            }

                            OutlinedButton(
                                onClick = {
                                    if (isFloatingServiceRunning) {
                                        context.stopService(Intent(context, FloatingAgentService::class.java))
                                        isFloatingServiceRunning = false
                                    } else {
                                        if (isOverlayEnabled) {
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                                context.startForegroundService(Intent(context, FloatingAgentService::class.java))
                                            } else {
                                                context.startService(Intent(context, FloatingAgentService::class.java))
                                            }
                                            isFloatingServiceRunning = true
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Layers, contentDescription = null)
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(if (isFloatingServiceRunning) "إخفاء العائم" else "إظهار الزر العائم")
                            }
                        }
                    }
                }
            }

            // Action Logs Header
            item {
                Text("سجل الإجراءات والتفكير (Action Log):", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            }

            // Action Logs List
            items(logs) { log ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = when (log.type) {
                            LogType.SUCCESS -> MaterialTheme.colorScheme.surfaceContainerHigh
                            LogType.ERROR -> MaterialTheme.colorScheme.errorContainer
                            LogType.WARNING -> MaterialTheme.colorScheme.tertiaryContainer
                            else -> MaterialTheme.colorScheme.surface
                        }
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = when (log.type) {
                                LogType.SUCCESS -> Icons.Default.CheckCircle
                                LogType.ERROR -> Icons.Default.Error
                                LogType.WARNING -> Icons.Default.Warning
                                LogType.ACTION -> Icons.Default.SmartToy
                                else -> Icons.Default.Info
                            },
                            contentDescription = null,
                            tint = when (log.type) {
                                LogType.SUCCESS -> Color(0xFF2E7D32)
                                LogType.ERROR -> MaterialTheme.colorScheme.error
                                LogType.WARNING -> Color(0xFFEF6C00)
                                else -> MaterialTheme.colorScheme.primary
                            }
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = log.message,
                            fontSize = 14.sp,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun PermissionRow(title: String, isGranted: Boolean, onOpenSettings: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = if (isGranted) Icons.Default.CheckCircle else Icons.Default.Cancel,
                contentDescription = null,
                tint = if (isGranted) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(title, fontSize = 14.sp)
        }

        if (!isGranted) {
            TextButton(onClick = onOpenSettings) {
                Text("تفعيل")
            }
        } else {
            Text("مفعل", color = Color(0xFF2E7D32), fontWeight = FontWeight.Bold, fontSize = 14.sp)
        }
    }
}
