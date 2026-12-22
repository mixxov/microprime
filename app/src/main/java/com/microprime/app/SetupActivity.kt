package com.microprime.app

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.microprime.app.data.Prefs
import com.microprime.app.rust.MicroPrimeNative
import com.microprime.app.ui.theme.MicroPrimeTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Экран настройки: выбор приложений (где показывать плав-окно)
 * и выбор музыки для плейлиста.
 */
class SetupActivity : ComponentActivity() {

    private lateinit var prefs: Prefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs.get(this)
        MicroPrimeNative.init()

        setContent {
            MicroPrimeTheme {
                SetupScreen(
                    prefs = prefs,
                    onStartService = { startFloatingService() },
                )
            }
        }
    }

    private fun startFloatingService() {
        val intent = Intent(this, com.microprime.app.floating.FloatingService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (t: Throwable) {
            // Сервис не запустился — показываем сообщение на экране.
        }
    }
}

/** Описание установленного приложения для списка. */
data class AppEntry(
    val packageName: String,
    val label: String,
    val icon: ImageVector,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SetupScreen(
    prefs: Prefs,
    onStartService: () -> Unit,
) {
    val context = LocalContext.current
    var tab by remember { mutableStateOf(0) }
    var selectedApps by remember { mutableStateOf(prefs.targetApps()) }
    var selectedTracks by remember { mutableStateOf(prefs.tracks()) }
    var apps by remember { mutableStateOf<List<AppEntry>>(emptyList()) }
    var tracks by remember { mutableStateOf<List<AudioTrack>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf<String?>(null) }

    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        loading = true
        val loadedApps = withContext(Dispatchers.IO) { loadInstalledApps(context) }
        val loadedTracks = withContext(Dispatchers.IO) { loadAudioTracks(context) }
        apps = loadedApps
        tracks = loadedTracks
        loading = false
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.background)
                    .padding(horizontal = 20.dp, vertical = 16.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF5B8DEF)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Filled.GraphicEq, null,
                            tint = Color.White, modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            "MicroPrime",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Text(
                            "${selectedApps.size} прил. • ${selectedTracks.size} треков",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        bottomBar = {
            Column(Modifier.padding(16.dp)) {
                message?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
                Button(
                    onClick = {
                        prefs.setTargetApps(selectedApps)
                        prefs.setTracks(selectedTracks)
                        MicroPrimeNative.setPlaylist(selectedTracks.toTypedArray())
                        if (selectedTracks.isEmpty()) {
                            message = "Выбери хотя бы один трек"
                        } else {
                            onStartService()
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Icon(Icons.Filled.PlayArrow, null)
                    Spacer(Modifier.width(8.dp))
                    Text("Запустить плеер", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // Вкладки
            TabRow(
                selectedTabIndex = tab,
                containerColor = MaterialTheme.colorScheme.background,
                contentColor = MaterialTheme.colorScheme.primary,
            ) {
                Tab(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    text = { Text("Приложения") },
                    icon = { Icon(Icons.Filled.Apps, null) },
                )
                Tab(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    text = { Text("Музыка") },
                    icon = { Icon(Icons.Filled.MusicNote, null) },
                )
            }

            when (tab) {
                0 -> AppsTab(
                    apps = apps,
                    loading = loading,
                    selected = selectedApps,
                    onToggle = { pkg ->
                        selectedApps = if (selectedApps.contains(pkg)) {
                            selectedApps - pkg
                        } else {
                            selectedApps + pkg
                        }
                    },
                )
                else -> MusicTab(
                    tracks = tracks,
                    loading = loading,
                    selected = selectedTracks,
                    onToggle = { path ->
                        selectedTracks = if (selectedTracks.contains(path)) {
                            selectedTracks - path
                        } else {
                            selectedTracks + path
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun AppsTab(
    apps: List<AppEntry>,
    loading: Boolean,
    selected: Set<String>,
    onToggle: (String) -> Unit,
) {
    if (loading) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }
    if (apps.isEmpty()) {
        EmptyState(Icons.Filled.Apps, "Приложения не найдены")
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(apps, key = { it.packageName }) { app ->
            SelectionRow(
                icon = app.icon,
                title = app.label,
                subtitle = app.packageName,
                checked = selected.contains(app.packageName),
                onClick = { onToggle(app.packageName) },
            )
        }
    }
}

@Composable
private fun MusicTab(
    tracks: List<AudioTrack>,
    loading: Boolean,
    selected: List<String>,
    onToggle: (String) -> Unit,
) {
    if (loading) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }
    if (tracks.isEmpty()) {
        EmptyState(Icons.Filled.MusicOff, "Аудиофайлы не найдены")
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(tracks, key = { it.path }) { track ->
            SelectionRow(
                icon = Icons.Filled.MusicNote,
                title = track.title,
                subtitle = track.artist,
                checked = selected.contains(track.path),
                onClick = { onToggle(track.path) },
            )
        }
    }
}

@Composable
private fun SelectionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(
                if (checked) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surface
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon, null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Checkbox(
            checked = checked,
            onCheckedChange = { onClick() },
            colors = CheckboxDefaults.colors(
                checkedColor = MaterialTheme.colorScheme.primary,
            ),
        )
    }
}

@Composable
private fun EmptyState(icon: ImageVector, text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                icon, null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(48.dp),
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/** Аудиофайл с телефона. */
data class AudioTrack(
    val path: String,
    val title: String,
    val artist: String,
)

/**
 * Загружает список установленных приложений (кроме системных и своего).
 */
private fun loadInstalledApps(context: Context): List<AppEntry> {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val packages = try {
        pm.queryIntentActivities(intent, 0)
    } catch (t: Throwable) {
        emptyList()
    }

    val entries = packages.mapNotNull { info ->
        val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
        if (pkg == context.packageName) return@mapNotNull null
        val label = try {
            info.loadLabel(pm).toString()
        } catch (t: Throwable) {
            pkg
        }
        AppEntry(pkg, label, Icons.Filled.Apps)
    }

    return entries.distinctBy { it.packageName }.sortedBy { it.label.lowercase() }
}

/**
 * Загружает аудиофайлы из MediaStore.
 */
private fun loadAudioTracks(context: Context): List<AudioTrack> {
    val result = mutableListOf<AudioTrack>()

    val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
    } else {
        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
    }

    val projection = arrayOf(
        MediaStore.Audio.Media._ID,
        MediaStore.Audio.Media.TITLE,
        MediaStore.Audio.Media.ARTIST,
        MediaStore.Audio.Media.DISPLAY_NAME,
    )

    try {
        context.contentResolver.query(
            collection, projection, null, null,
            "${MediaStore.Audio.Media.TITLE} ASC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val title = cursor.getString(titleCol) ?: "Без названия"
                val artist = cursor.getString(artistCol) ?: "Неизвестный исполнитель"

                // Строим реальный путь к файлу, чтобы Rust мог его прочитать.
                val path = resolveFilePath(context, id, title)
                if (path != null) {
                    result.add(AudioTrack(path, title, artist))
                }
            }
        }
    } catch (t: Throwable) {
        // MediaStore недоступен — вернём пустой список.
    }

    return result
}

/**
 * Пытается получить реальный путь к файлу аудио.
 * Содержимое:// URI напрямую Rust не прочитает, поэтому нужен путь.
 */
private fun resolveFilePath(context: Context, id: Long, title: String): String? {
    // 1) Пробуем найти файл напрямую через Environment (только для <= Android 9).
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        val dir = android.os.Environment.getExternalStoragePublicDirectory(
            android.os.Environment.DIRECTORY_MUSIC
        )
        val direct = File(dir, "$title.mp3")
        if (direct.exists()) return direct.absolutePath
    }

    // 2) Пробуем стандартные пути MediaStore (DATA column доступна на старых версиях).
    try {
        val uri = ContentUris.withAppendedId(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id
        )
        context.contentResolver.query(
            uri, arrayOf(MediaStore.Audio.Media.DATA), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val dataCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                if (dataCol >= 0) {
                    val path = cursor.getString(dataCol)
                    if (path != null && File(path).exists()) return path
                }
            }
        }
    } catch (t: Throwable) {
        // Игнорируем — на Android 10+ колонка DATA недоступна.
    }

    // 3) Ищем по имени в стандартных папках (Music, Download, Music...).
    val roots = listOf(
        android.os.Environment.getExternalStorageDirectory(),
        android.os.Environment.getExternalStoragePublicDirectory(
            android.os.Environment.DIRECTORY_MUSIC
        ),
        android.os.Environment.getExternalStoragePublicDirectory(
            android.os.Environment.DIRECTORY_DOWNLOADS
        ),
    )
    for (root in roots) {
        val found = findFileRecursively(root, title, 0)
        if (found != null) return found
    }

    return null
}

/** Рекурсивный поиск файла по имени (с ограничением глубины). */
private fun findFileRecursively(dir: File, name: String, depth: Int): String? {
    if (depth > 3 || !dir.exists() || !dir.isDirectory) return null
    val target = name.lowercase()
    val children = try {
        dir.listFiles()
    } catch (t: Throwable) {
        null
    } ?: return null

    for (child in children) {
        if (child.isFile) {
            val fileName = child.nameWithoutExtension.lowercase()
            if (fileName == target) return child.absolutePath
        } else if (child.isDirectory && !child.name.startsWith(".")) {
            val found = findFileRecursively(child, name, depth + 1)
            if (found != null) return found
        }
    }
    return null
}
