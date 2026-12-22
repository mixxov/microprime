package com.microprime.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.microprime.app.data.Prefs
import com.microprime.app.rust.MicroPrimeNative
import com.microprime.app.ui.theme.MicroPrimeTheme
import com.microprime.app.util.Permissions
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Онбординг: последовательно запрашивает необходимые разрешения,
 * затем переводит пользователя на экран настройки.
 */
class MainActivity : ComponentActivity() {

    private lateinit var prefs: Prefs

    /** Шаг, на котором находимся: 0..3 — разрешения, 4 — готово. */
    private var step by mutableStateOf(0)
    private var micGranted by mutableStateOf(false)
    private var overlayGranted by mutableStateOf(false)
    private var filesGranted by mutableStateOf(false)
    private var usageGranted by mutableStateOf(false)

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        micGranted = granted
        if (granted) advance()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = Prefs.get(this)
        MicroPrimeNative.init()

        if (prefs.onboardingDone) {
            goToSetup()
            return
        }

        setContent {
            MicroPrimeTheme {
                OnboardingScreen(
                    step = step,
                    micGranted = micGranted,
                    overlayGranted = overlayGranted,
                    filesGranted = filesGranted,
                    usageGranted = usageGranted,
                    onRequest = { requestStepPermission(step) },
                    onSkip = { advance() },
                    onFinish = {
                        prefs.onboardingDone = true
                        goToSetup()
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Пользователь мог выдать разрешения в системном экране настроек.
        overlayGranted = Permissions.canDrawOverlays(this)
        filesGranted = Permissions.hasAllFilesAccess(this)
        usageGranted = Permissions.hasUsageAccess(this)
        micGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (step >= 4 && prefs.onboardingDone) {
            goToSetup()
        }
    }

    /** Запрашивает разрешение для текущего шага. */
    private fun requestStepPermission(index: Int) {
        when (index) {
            0 -> {
                if (Permissions.canDrawOverlays(this)) {
                    overlayGranted = true
                    advance()
                } else {
                    startActivitySafely(Permissions.overlaySettingsIntent(this))
                }
            }
            1 -> {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
            2 -> {
                if (Permissions.hasAllFilesAccess(this)) {
                    filesGranted = true
                    advance()
                } else {
                    startActivitySafely(Permissions.allFilesSettingsIntent(this))
                }
            }
            3 -> {
                if (Permissions.hasUsageAccess(this)) {
                    usageGranted = true
                    advance()
                } else {
                    startActivitySafely(Permissions.usageAccessSettingsIntent(this))
                }
            }
            else -> {
                prefs.onboardingDone = true
                goToSetup()
            }
        }
    }

    /** Переход к следующему шагу, если текущий уже выполнен. */
    private fun advance() {
        if (step < 4) step += 1
    }

    private fun startActivitySafely(intent: Intent) {
        try {
            startActivity(intent)
        } catch (t: Throwable) {
            // На некоторых прошивках нужных экранов нет — открываем общие настройки.
            try {
                startActivity(Permissions.appSettingsIntent(this))
            } catch (t2: Throwable) {
                // Ничего не делаем — пользователь увидит экран с кнопкой.
            }
        }
    }

    private fun goToSetup() {
        startActivity(Intent(this, SetupActivity::class.java))
        finish()
    }
}

/**
 * Экран онбординга: список шагов с кнопкой «Выдать».
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OnboardingScreen(
    step: Int,
    micGranted: Boolean,
    overlayGranted: Boolean,
    filesGranted: Boolean,
    usageGranted: Boolean,
    onRequest: (Int) -> Unit,
    onSkip: () -> Unit,
    onFinish: () -> Unit,
) {
    val steps = listOf(
        Step(
            icon = Icons.Filled.Layers,
            title = "Плавающее окно",
            desc = "Разреши показ поверх других приложений — плеер будет всплывать поверх них",
            done = overlayGranted
        ),
        Step(
            icon = Icons.Filled.Mic,
            title = "Микрофон",
            desc = "Нужно, чтобы слышать себя так, как слышат другие",
            done = micGranted
        ),
        Step(
            icon = Icons.Filled.FolderOpen,
            title = "Доступ ко всем файлам",
            desc = "Нужно, чтобы выбрать музыку с телефона",
            done = filesGranted
        ),
        Step(
            icon = Icons.Filled.QueryStats,
            title = "Данные об использовании",
            desc = "Нужно, чтобы знать, какое приложение сейчас открыто",
            done = usageGranted
        ),
    )

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(48.dp))

            // Логотип
            Box(
                modifier = Modifier
                    .size(84.dp)
                    .clip(RoundedCornerShape(26.dp))
                    .background(
                        androidx.compose.ui.graphics.Brush.linearGradient(
                            listOf(Color(0xFF5B8DEF), Color(0xFF3B3F9E))
                        )
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.GraphicEq,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(46.dp),
                )
            }

            Spacer(Modifier.height(20.dp))

            Text(
                "MicroPrime",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Плавающий плеер, басбуст и звук в микрофон",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(Modifier.height(28.dp))

            // Индикатор шагов
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(steps.size) { index ->
                    Box(
                        modifier = Modifier
                            .height(4.dp)
                            .weight(1f)
                            .clip(CircleShape)
                            .background(
                                if (index <= step) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.surfaceVariant
                            )
                    )
                }
            }

            Spacer(Modifier.height(24.dp))

            // Список шагов
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                steps.forEachIndexed { index, s ->
                    PermissionRow(
                        icon = s.icon,
                        title = s.title,
                        desc = s.desc,
                        done = s.done,
                        active = index == step,
                        onClick = { if (index == step) onRequest(index) },
                    )
                }
            }

            Spacer(Modifier.weight(1f))

            if (step >= steps.size) {
                Button(
                    onClick = onFinish,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Text("Готово", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
            } else {
                Button(
                    onClick = { onRequest(step) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Text("Выдать", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.height(10.dp))
                TextButton(onClick = onSkip) {
                    Text("Пропустить", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

private data class Step(
    val icon: ImageVector,
    val title: String,
    val desc: String,
    val done: Boolean,
)

@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    desc: String,
    done: Boolean,
    active: Boolean,
    onClick: () -> Unit,
) {
    val bg = if (active) MaterialTheme.colorScheme.primaryContainer
    else MaterialTheme.colorScheme.surface
    val border = if (active) MaterialTheme.colorScheme.primary
    else MaterialTheme.colorScheme.outline

    Card(
        onClick = onClick,
        enabled = active || done,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = bg),
        border = androidx.compose.foundation.BorderStroke(1.dp, border),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (done) Icons.Filled.CheckCircle else icon,
                    contentDescription = null,
                    tint = if (done) Color(0xFF4ADE80) else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
