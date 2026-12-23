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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import com.microprime.app.floating.AudioPlayer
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

/** Пресет эквалайзера: значения в десятых долях дБ. */
private typealias EqPreset = AudioPlayer.EqPreset

/** Доступные пресеты эквалайзера. */
private val EQ_PRESETS: List<AudioPlayer.EqPreset> = AudioPlayer.EQ_PRESETS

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

    // Поиск по списку приложений.
    var appQuery by remember { mutableStateOf("") }
    val filteredApps = remember(apps, appQuery) {
        if (appQuery.isBlank()) {
            apps
        } else {
            val q = appQuery.trim().lowercase()
            apps.filter {
                it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            }
        }
    }

    // --- Настройки звука (DSP) ---
    var volume by remember { mutableStateOf(prefs.volumePercent) }
    var bass by remember { mutableStateOf(prefs.bassStrength) }
    var eqLow by remember { mutableStateOf(prefs.eqLow) }
    var eqMid by remember { mutableStateOf(prefs.eqMid) }
    var eqHigh by remember { mutableStateOf(prefs.eqHigh) }
    var stereo by remember { mutableStateOf(prefs.stereoWidth) }

    // --- Реверберация ---
    var reverbEnabled by remember { mutableStateOf(prefs.reverbEnabled) }
    var normalize by remember { mutableStateOf(prefs.normalize) }
    var reverbRoom by remember { mutableStateOf(prefs.reverbRoomSize) }
    var reverbDamping by remember { mutableStateOf(prefs.reverbDamping) }
    var reverbWet by remember { mutableStateOf(prefs.reverbWet) }

    // --- Режим воспроизведения ---
    var soundpad by remember { mutableStateOf(prefs.soundpadMode) }
    var shuffle by remember { mutableStateOf(prefs.shuffle) }
    var repeat by remember { mutableStateOf(prefs.repeat) }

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

                        // Сохраняем настройки DSP.
                        prefs.volumePercent = volume
                        prefs.bassStrength = bass
                        prefs.bassEnabled = bass > 0
                        prefs.eqLow = eqLow
                        prefs.eqMid = eqMid
                        prefs.eqHigh = eqHigh
                        prefs.stereoWidth = stereo
                        prefs.soundpadMode = soundpad
                        prefs.shuffle = shuffle
                        prefs.repeat = repeat
                        prefs.reverbEnabled = reverbEnabled
                        prefs.reverbRoomSize = reverbRoom
                        prefs.reverbDamping = reverbDamping
                        prefs.reverbWet = reverbWet
                        prefs.normalize = normalize

                        // Применяем к живому ядру, если оно доступно.
                        if (MicroPrimeNative.isAvailable) {
                            MicroPrimeNative.setPlaylist(selectedTracks.toTypedArray())
                            MicroPrimeNative.setVolumePercent(volume)
                            MicroPrimeNative.setBassBoost(bass > 0, bass)
                            MicroPrimeNative.setEq(eqLow, eqMid, eqHigh)
                            MicroPrimeNative.setStereoWidth(stereo)
                            MicroPrimeNative.setReverb(
                                reverbEnabled,
                                reverbRoom,
                                reverbDamping,
                                reverbWet
                            )
                            MicroPrimeNative.setNormalize(normalize)
                        }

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
                Tab(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    text = { Text("Звук") },
                    icon = { Icon(Icons.Filled.Tune, null) },
                )
                Tab(
                    selected = tab == 3,
                    onClick = { tab = 3 },
                    text = { Text("Плейлист") },
                    icon = { Icon(Icons.Filled.QueueMusic, null) },
                )
            }

            when (tab) {
                0 -> AppsTab(
                    apps = filteredApps,
                    totalCount = apps.size,
                    query = appQuery,
                    onQueryChange = { appQuery = it },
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
                1 -> MusicTab(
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
                2 -> SoundTab(
                    volume = volume,
                    onVolumeChange = { volume = it },
                    bass = bass,
                    onBassChange = { bass = it },
                    eqLow = eqLow,
                    eqMid = eqMid,
                    eqHigh = eqHigh,
                    onEqChange = { l, m, h ->
                        eqLow = l
                        eqMid = m
                        eqHigh = h
                    },
                    stereo = stereo,
                    onStereoChange = { stereo = it },
                    reverbEnabled = reverbEnabled,
                    onReverbEnabledChange = { reverbEnabled = it },
                    normalize = normalize,
                    onNormalizeChange = { normalize = it },
                    reverbRoom = reverbRoom,
                    onReverbRoomChange = { reverbRoom = it },
                    reverbDamping = reverbDamping,
                    onReverbDampingChange = { reverbDamping = it },
                    reverbWet = reverbWet,
                    onReverbWetChange = { reverbWet = it },
                )
                else -> PlaylistTab(
                    soundpad = soundpad,
                    onSoundpadChange = { soundpad = it },
                    shuffle = shuffle,
                    onShuffleChange = { shuffle = it },
                    repeat = repeat,
                    onRepeatChange = { repeat = it },
                    trackCount = selectedTracks.size,
                    appCount = selectedApps.size,
                )
            }
        }
    }
}

@Composable
private fun AppsTab(
    apps: List<AppEntry>,
    totalCount: Int,
    query: String,
    onQueryChange: (String) -> Unit,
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
    if (totalCount == 0) {
        EmptyState(Icons.Filled.Apps, "Приложения не найдены")
        return
    }

    Column(Modifier.fillMaxSize()) {
        // Поиск
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            singleLine = true,
            leadingIcon = { Icon(Icons.Filled.Search, null) },
            placeholder = { Text("Поиск: ${apps.size} из $totalCount") },
        )

        if (apps.isEmpty()) {
            EmptyState(Icons.Filled.Search, "Ничего не найдено")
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
private fun SoundTab(
    volume: Int,
    onVolumeChange: (Int) -> Unit,
    bass: Int,
    onBassChange: (Int) -> Unit,
    eqLow: Int,
    eqMid: Int,
    eqHigh: Int,
    onEqChange: (Int, Int, Int) -> Unit,
    stereo: Int,
    onStereoChange: (Int) -> Unit,
    reverbEnabled: Boolean,
    onReverbEnabledChange: (Boolean) -> Unit,
    normalize: Boolean,
    onNormalizeChange: (Boolean) -> Unit,
    reverbRoom: Int,
    onReverbRoomChange: (Int) -> Unit,
    reverbDamping: Int,
    onReverbDampingChange: (Int) -> Unit,
    reverbWet: Int,
    onReverbWetChange: (Int) -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        // --- Громкость 1..500% ---
        SectionTitle("Громкость", "$volume%")
        Slider(
            value = volume.toFloat(),
            onValueChange = { onVolumeChange(it.toInt()) },
            valueRange = 1f..500f,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            "100% — обычный уровень. Выше — усиление в DSP с компрессором.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(18.dp))

        // --- Басбуст 0..18 дБ ---
        val bassDb = bass * 18 / 100f
        SectionTitle("Басбуст", String.format("+%.1f дБ", bassDb))
        Slider(
            value = bass.toFloat(),
            onValueChange = { onBassChange(it.toInt()) },
            valueRange = 0f..100f,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(18.dp))

        // --- Пресеты EQ ---
        SectionTitle("Эквалайзер", "")
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            EQ_PRESETS.take(3).forEach { preset ->
                EqPresetChip(
                    preset = preset,
                    active = preset.low == eqLow && preset.mid == eqMid && preset.high == eqHigh,
                    modifier = Modifier.weight(1f),
                    onClick = { onEqChange(preset.low, preset.mid, preset.high) },
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            EQ_PRESETS.drop(3).forEach { preset ->
                EqPresetChip(
                    preset = preset,
                    active = preset.low == eqLow && preset.mid == eqMid && preset.high == eqHigh,
                    modifier = Modifier.weight(1f),
                    onClick = { onEqChange(preset.low, preset.mid, preset.high) },
                )
            }
        }

        Spacer(Modifier.height(18.dp))

        // --- Ползунки EQ ---
        EqSliderRow("Низ", eqLow) { onEqChange(it, eqMid, eqHigh) }
        EqSliderRow("Середина", eqMid) { onEqChange(eqLow, it, eqHigh) }
        EqSliderRow("Верх", eqHigh) { onEqChange(eqLow, eqMid, it) }

        Spacer(Modifier.height(18.dp))

        // --- Размах стерео ---
        SectionTitle("Ширина стерео", "$stereo%")
        Slider(
            value = stereo.toFloat(),
            onValueChange = { onStereoChange(it.toInt()) },
            valueRange = 0f..200f,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            "0% — моно, 100% — исходный, 200% — вдвое шире.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(18.dp))

        // --- Нормализация громкости ---
        SwitchRow(
            icon = Icons.Filled.Equalizer,
            title = "Ровная громкость",
            subtitle = "Выравнивает громкость между треками — переключения без скачков",
            checked = normalize,
            onChange = onNormalizeChange,
        )

        Spacer(Modifier.height(18.dp))

        // --- Реверберация («эффект зала») ---
        SwitchRow(
            icon = Icons.Filled.Landscape,
            title = "Эффект зала",
            subtitle = "Пространственная реверберация — звук становится объёмным",
            checked = reverbEnabled,
            onChange = onReverbEnabledChange,
        )

        if (reverbEnabled) {
            Spacer(Modifier.height(10.dp))

            SectionTitle("Размер комнаты", "$reverbRoom%")
            Slider(
                value = reverbRoom.toFloat(),
                onValueChange = { onReverbRoomChange(it.toInt()) },
                valueRange = 0f..100f,
                modifier = Modifier.fillMaxWidth(),
            )

            SectionTitle("Затухание верхов", "$reverbDamping%")
            Slider(
                value = reverbDamping.toFloat(),
                onValueChange = { onReverbDampingChange(it.toInt()) },
                valueRange = 0f..100f,
                modifier = Modifier.fillMaxWidth(),
            )

            SectionTitle("Доля реверберации", "$reverbWet%")
            Slider(
                value = reverbWet.toFloat(),
                onValueChange = { onReverbWetChange(it.toInt()) },
                valueRange = 0f..100f,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Spacer(Modifier.height(24.dp))
    }
}

/**
 * Вкладка «Плейлист» — режим воспроизведения и сводка.
 */
@Composable
private fun PlaylistTab(
    soundpad: Boolean,
    onSoundpadChange: (Boolean) -> Unit,
    shuffle: Boolean,
    onShuffleChange: (Boolean) -> Unit,
    repeat: Boolean,
    onRepeatChange: (Boolean) -> Unit,
    trackCount: Int,
    appCount: Int,
) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        // --- Режим звука ---
        SwitchRow(
            icon = Icons.Filled.RecordVoiceOver,
            title = "Режим саундпада",
            subtitle = "Звук идёт в голосовой профиль — собеседник слышит музыку",
            checked = soundpad,
            onChange = onSoundpadChange,
        )

        Spacer(Modifier.height(10.dp))

        SwitchRow(
            icon = Icons.Filled.Shuffle,
            title = "Перемешать",
            subtitle = "Треки играют в случайном порядке, каждый — ровно один раз за круг",
            checked = shuffle,
            onChange = onShuffleChange,
        )

        Spacer(Modifier.height(10.dp))

        SwitchRow(
            icon = Icons.Filled.Repeat,
            title = "Повтор",
            subtitle = "После последнего трека плейлист начинается заново",
            checked = repeat,
            onChange = onRepeatChange,
        )

        Spacer(Modifier.height(24.dp))

        // --- Сводка ---
        SectionTitle("Состав", "")
        InfoRow("Выбрано приложений", "$appCount")
        InfoRow("Выбрано треков", "$trackCount")

        Spacer(Modifier.height(16.dp))

        Text(
            "Подсказка: если окно не появляется над приложением, проверь " +
                "разрешение «Данные об использовании» в настройках системы.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(24.dp))
    }
}

/** Переключатель с иконкой и описанием. */
@Composable
private fun SwitchRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
            .clickable { onChange(!checked) }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon, null,
            tint = if (checked) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** Строка «параметр — значение». */
@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
        )
    }
}

/** Заголовок секции с правым значением. */
@Composable
private fun SectionTitle(title: String, value: String) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(bottom = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
        )
        if (value.isNotEmpty()) {
            Text(
                value,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

/** Чип пресета эквалайзера. */
@Composable
private fun EqPresetChip(
    preset: EqPreset,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (active) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.surfaceVariant
            )
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            preset.name,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (active) MaterialTheme.colorScheme.onPrimary
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Ползунок EQ с центром в нуле (от -12 до +12 дБ). */
@Composable
private fun EqSliderRow(
    title: String,
    value: Int,
    onChange: (Int) -> Unit,
) {
    val db = value / 10f
    val label = if (value > 0) String.format("+%.1f дБ", db) else String.format("%.1f дБ", db)

    Column(Modifier.padding(bottom = 8.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = if (value != 0) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { onChange(it.toInt()) },
            valueRange = -120f..120f,
            modifier = Modifier.fillMaxWidth(),
        )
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
 * Загружает список ВСЕХ установленных приложений.
 *
 * Раньше использовался только `CATEGORY_LAUNCHER` — из-за этого в списке
 * не было части приложений (лаунчеров, системных, без иконки в меню).
 * Теперь берём полный список пакетов через `getInstalledPackages`.
 */
private fun loadInstalledApps(context: Context): List<AppEntry> {
    val pm = context.packageManager

    // Основной источник — все установленные пакеты.
    val packages = try {
        @Suppress("DEPRECATION")
        pm.getInstalledPackages(0)
    } catch (t: Throwable) {
        emptyList()
    }

    val entries = mutableListOf<AppEntry>()

    for (info in packages) {
        val pkg = info.packageName ?: continue
        if (pkg == context.packageName) continue

        // Пропускаем «служебные» пакеты, которыми нельзя пользоваться.
        if (isSystemOnly(context, info)) continue

        val label = try {
            info.applicationInfo?.loadLabel(pm)?.toString()?.ifBlank { pkg } ?: pkg
        } catch (t: Throwable) {
            pkg
        }

        entries.add(AppEntry(pkg, label, Icons.Filled.Apps))
    }

    // Дополнительно добавием приложения, у которых есть launcher-активность
    // (на случай, если getInstalledPackages отфильтровал что-то).
    try {
        val launcher = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        )
        for (info in launcher) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg == context.packageName) continue
            if (entries.any { it.packageName == pkg }) continue
            val label = try {
                info.loadLabel(pm).toString().ifBlank { pkg }
            } catch (t: Throwable) {
                pkg
            }
            entries.add(AppEntry(pkg, label, Icons.Filled.Apps))
        }
    } catch (t: Throwable) {
        // Игнорируем.
    }

    return entries.distinctBy { it.packageName }.sortedBy { it.label.lowercase() }
}

/**
 * Отсеивает пакеты, которые пользователь не считает «приложениями»:
 * системные утилиты Android без нормального названия.
 */
private fun isSystemOnly(context: Context, info: android.content.pm.PackageInfo): Boolean {
    return try {
        val appInfo = info.applicationInfo ?: return false
        // Системный пакет (FLAG_SYSTEM) без нормального названия — утилита.
        if (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM == 0) {
            return false
        }
        val label = appInfo.loadLabel(context.packageManager)?.toString() ?: ""
        label.isBlank() || label == info.packageName
    } catch (t: Throwable) {
        false
    }
}

/**
 * Загружает аудиофайлы из MediaStore.
 *
 * На Android 10+ колонка `DATA` недоступна, поэтому реальный путь к файлу
 * может быть не найден. В таком случае файл копируется во внутренний кэш
 * приложения, и Rust читает уже оттуда.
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

                // 1) Пробуем реальный путь к файлу (Android <= 9, или когда DATA доступна).
                val directPath = resolveDirectPath(context, id)
                if (directPath != null) {
                    result.add(AudioTrack(directPath, title, artist))
                    continue
                }

                // 2) Иначе копируем в кэш приложения.
                val cached = copyToCache(context, id, title)
                if (cached != null) {
                    result.add(AudioTrack(cached, title, artist))
                }
            }
        }
    } catch (t: Throwable) {
        // MediaStore недоступен — вернём пустой список.
    }

    return result
}

/**
 * Копирует аудиофайл из MediaStore во внутренний кэш приложения.
 * Возвращает путь к скопированному файлу.
 */
private fun copyToCache(context: Context, id: Long, title: String): String? {
    val cacheDir = File(context.cacheDir, "tracks")
    if (!cacheDir.exists()) {
        cacheDir.mkdirs()
    }

    val safeName = title.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(80)
    val target = File(cacheDir, "$id-$safeName.mp3")
    if (target.exists() && target.length() > 0) {
        return target.absolutePath
    }

    val uri = ContentUris.withAppendedId(
        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id
    )

    return try {
        context.contentResolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { output ->
                input.copyTo(output, 64 * 1024)
            }
        }
        if (target.exists() && target.length() > 0) target.absolutePath else null
    } catch (t: Throwable) {
        null
    }
}

/**
 * Пытается получить реальный путь к файлу аудио через колонку DATA
 * (доступна на Android <= 9).
 */
private fun resolveDirectPath(context: Context, id: Long): String? {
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
        // Игнорируем.
    }
    return null
}
