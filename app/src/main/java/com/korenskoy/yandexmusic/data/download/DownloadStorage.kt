package com.korenskoy.yandexmusic.data.download

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.first
import android.net.Uri
import android.os.Build
import android.os.Environment
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager
import com.korenskoy.yandexmusic.data.network.TrackDownloadManager.Place
import com.korenskoy.yandexmusic.data.reserve.RoadReserve
import com.korenskoy.yandexmusic.domain.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/** Where the downloads live and what the removable SD card and a flash drive offer. */
data class StorageStatus(
    val cardAvailable: Boolean = false,
    val onCard: Boolean = false,
    val cardFreeBytes: Long = 0L,
    /** New downloads go to the flash drive (chosen; the drive may be out). */
    val onUsb: Boolean = false,
    /** A folder on a flash drive was picked once. */
    val usbChosen: Boolean = false,
    /** That folder is there now: the drive is in and the permission holds. */
    val usbAvailable: Boolean = false,
    val usbFreeBytes: Long = 0L,
    /** "USB-накопитель › YandexMusicLite". */
    val usbLabel: String? = null,
    /** Where the folder picker opens: a removable drive that is in, if any. */
    val usbPickerStart: Uri? = null,
    /** Moved so far and in all while the downloads move between the places; null otherwise. */
    val moving: Pair<Int, Int>? = null,
    /** The system's folder window is on this device (some head units lack it). */
    val pickerAvailable: Boolean = true,
    /** Removable drives the app may write to by itself, without that window. */
    val drives: List<Drive> = emptyList(),
    /** The encrypted downloads' folder (on a card or a flash drive) and whether it is a flash drive. */
    val cardPath: String? = null,
    val cardIsUsb: Boolean = false,
    /** The answer about the last path typed by the user. */
    val pathCheck: PathCheck? = null,
    /** Free bytes on internal storage (0L when StatFs cannot measure). */
    val internalFreeBytes: Long = 0L,
    /** Candidate mount points discovered for manual selection on OEM head units. */
    val candidatePaths: List<String> = emptyList(),
    /** Last user-facing storage / move / download error message. */
    val lastError: String? = null
) {
    val place: Place get() = when {
        onUsb -> Place.USB
        onCard -> Place.CARD
        else -> Place.INTERNAL
    }
}

/** Where the downloads live: the internal storage or, encrypted, the removable SD card or a flash drive. */
@Singleton
class DownloadStorage @Inject constructor(
    @ApplicationContext private val context: Context,
    private val card: CardStorage,
    private val usb: UsbStorage,
    private val downloads: TrackDownloadManager,
    private val settings: SettingsRepository,
    private val roadReserve: RoadReserve
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(StorageStatus())
    val state: StateFlow<StorageStatus> = _state.asStateFlow()
    private var moveJob: Job? = null
    private var refreshJob: Job? = null

    init {
        scope.launch { combine(card.wanted, card.chosen, usb.wanted, usb.folder) { _, _, _, _ -> }.collectLatest { refresh() } }
        scope.launch { downloads.lastError.collectLatest { err -> _state.update { it.copy(lastError = err) } } }
        // A card or a flash drive put in or taken out while the app is open (a head unit never closes it)
        val volumes = IntentFilter().apply {
            addAction(Intent.ACTION_MEDIA_MOUNTED)
            addAction(Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(Intent.ACTION_MEDIA_EJECT)
            addAction(Intent.ACTION_MEDIA_REMOVED)
            addDataScheme("file")
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) = refresh()
                },
                volumes,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
    }

    /** Looks at the card and the flash drive again (put in, taken out) and re-reads what is downloaded. */
    fun refresh() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            usb.invalidateCache()
            val cardUsable = card.cardUsable
            val usbThere = usb.present
            val picker = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).resolveActivity(context.packageManager) != null
            val drives = card.drives()
            val cardPath = card.cardRoot()?.path
            val candidates = card.candidatePaths()
            val internalFree = downloads.internalFreeBytes() ?: 0L
            _state.update {
                it.copy(
                    pickerAvailable = picker,
                    drives = drives,
                    cardPath = cardPath,
                    cardIsUsb = cardPath != null && card.rootIsUsb(),
                    cardAvailable = cardUsable,
                    onCard = card.wanted.value && !usb.wanted.value,
                    cardFreeBytes = if (cardUsable) card.freeBytes() else 0L,
                    onUsb = usb.wanted.value,
                    usbChosen = usb.folder.value != null,
                    usbAvailable = usbThere,
                    usbFreeBytes = if (usbThere) usb.freeBytes() else 0L,
                    usbLabel = if (usbThere) usb.label() else null,
                    usbPickerStart = usb.pickerStart(),
                    internalFreeBytes = internalFree,
                    candidatePaths = candidates
                )
            }
            downloads.refresh()
            roadReserve.refreshPlace()
        }
    }

    /** The two-place switch of before. */
    fun moveTo(onCard: Boolean) = moveTo(if (onCard) Place.CARD else Place.INTERNAL)

    /** Switches where new downloads go and moves what is already downloaded there. */
    fun moveTo(place: Place) {
        if (moveJob?.isActive == true) return
        moveJob = scope.launch {
            if (!reachable(place)) {
                refresh()
                return@launch
            }
            move(place)
        }
    }

    private fun reachable(place: Place): Boolean = when (place) {
        Place.INTERNAL -> true
        Place.CARD -> card.cardUsable
        Place.USB -> usb.present && card.key() != null
    }

    private suspend fun move(place: Place) {
        choose(place)
        downloads.reportError(null)
        _state.update { it.copy(onCard = place == Place.CARD, onUsb = place == Place.USB, moving = 0 to 0, lastError = null) }
        val done = downloads.moveAll(place) { moved, total -> _state.update { it.copy(moving = moved to total) } }
        // Preserve USB choice when flash drive temporarily disconnects instead of silently resetting to internal storage.
        if (!done && place == Place.CARD) {
            choose(Place.INTERNAL)
            downloads.reportError(context.getString(R.string.settings_storage_move_failed))
        } else if (!done) {
            downloads.reportError(context.getString(R.string.settings_storage_move_failed))
        }
        _state.update { it.copy(moving = null) }
        refresh()
    }

    fun clearError() {
        downloads.reportError(null)
        _state.update { it.copy(lastError = null) }
    }

    /** Compact storage diagnostics appended to the shared playback journal. */
    fun diagnosticSummary(): String {
        val s = state.value
        val allFiles = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
        return buildString {
            append("Хранилище: ${s.place}")
            append(" · внутр=${s.internalFreeBytes / (1024 * 1024)} МБ")
            if (s.cardPath != null) append(" · диск=${s.cardPath} (${s.cardFreeBytes / (1024 * 1024)} МБ)")
            if (s.usbChosen) append(" · SAF=${s.usbAvailable} (${s.usbFreeBytes / (1024 * 1024)} МБ)")
            append(" · picker=${s.pickerAvailable} · allFiles=$allFiles")
            if (s.candidatePaths.isNotEmpty()) append(" · тома=${s.candidatePaths.joinToString(",")}")
            s.pathCheck?.let { append(" · проверка=$it") }
            s.lastError?.let { append(" · ошибка=$it") }
        }
    }

    /**
     * The downloads go to the drive's folder [path] (one of the drives found, or a typed path that passed the
     * check). What is already on another drive's folder moves along as it is (the same key); from the phone's
     * memory or a flash drive's picked folder it moves as for "SD-карта".
     */
    fun useDrive(path: String) {
        if (moveJob?.isActive == true) return
        moveJob = scope.launch {
            val onDrive = card.wanted.value && !usb.wanted.value
            val before = if (onDrive) card.cardTracksDir() else null
            settings.setCardRoot(path)
            withTimeoutOrNull(FLOW_WAIT_TIMEOUT_MS) { card.chosen.first { it == path } }
            val after = card.cardTracksDir()
            when {
                !onDrive -> if (reachable(Place.CARD)) move(Place.CARD)
                before != null && after != null && before != after -> {
                    _state.update { it.copy(moving = 0 to 0) }
                    downloads.moveCardFiles(before, after) { moved, total -> _state.update { it.copy(moving = moved to total) } }
                    _state.update { it.copy(moving = null) }
                }
            }
            refresh()
        }
    }

    /** Checks a path typed by the user; a usable one is taken at once. */
    fun checkPath(input: String) {
        scope.launch {
            val result = card.check(input)
            _state.update { it.copy(pathCheck = result) }
            if (result is PathCheck.Ok) useDrive(result.path)
        }
    }

    /** A folder picked in the system window: kept, and the downloads move there. */
    fun useUsbFolder(tree: Uri) {
        scope.launch {
            if (!usb.keep(tree)) return@launch
            settings.setUsbFolder(tree.toString())
            // The folder flow must see the new value before the move checks the drive
            withTimeoutOrNull(FLOW_WAIT_TIMEOUT_MS) { usb.folder.first { it == tree } }
            moveTo(Place.USB)
        }
    }

    private suspend fun choose(place: Place) {
        settings.setDownloadsOnUsb(place == Place.USB)
        settings.setDownloadsOnSdCard(place == Place.CARD)
    }

    private companion object {
        const val FLOW_WAIT_TIMEOUT_MS = 3_000L
    }
}

/** The storage singletons from outside the graph (the on-device check of a flash drive picked in the system window). */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface StorageAccess {
    fun storage(): DownloadStorage
    fun downloads(): TrackDownloadManager
    fun usb(): UsbStorage
    fun card(): CardStorage
    fun localMusic(): com.korenskoy.yandexmusic.data.local.LocalMusicRepository
    fun settings(): SettingsRepository
}
