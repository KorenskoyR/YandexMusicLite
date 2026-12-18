package com.korenskoy.yandexmusic.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.korenskoy.yandexmusic.R
import com.korenskoy.yandexmusic.domain.model.RadioCategory
import com.korenskoy.yandexmusic.domain.model.RadioStation
import com.korenskoy.yandexmusic.domain.model.UserAccount
import com.korenskoy.yandexmusic.domain.repository.AuthRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private val Context.radioDataStore: DataStore<Preferences> by preferencesDataStore(name = "radio_settings")

@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class RadioRepository private constructor(
    private val context: Context,
    private val authRepository: AuthRepository?,
    @Suppress("UNUSED_PARAMETER") internalTag: Byte
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        authRepository: AuthRepository
    ) : this(context, authRepository, 0)

    constructor(context: Context) : this(context, null, 0)

    private val migrationMutex = Mutex()

    private fun currentUid(): String =
        authRepository?.getActiveAccount()?.uid?.takeIf { it.isNotBlank() } ?: DEFAULT_UID

    private val activeUidFlow: Flow<String> = (authRepository?.activeAccount?.map {
        it?.uid?.takeIf { uid -> uid.isNotBlank() } ?: DEFAULT_UID
    } ?: flowOf(DEFAULT_UID)).distinctUntilChanged()

    private fun favoritesKey(uid: String) = stringSetPreferencesKey("u_${uid}__favorite_station_ids")
    private fun lastKey(uid: String) = stringPreferencesKey("u_${uid}__last_station_id")

    private suspend fun ensureMigrated(uid: String) {
        if (!UserAccount.isRealUid(uid)) return
        val snapshot = context.radioDataStore.data
            .catch { exception -> if (exception is IOException) emit(emptyPreferences()) else throw exception }
            .first()
        if (snapshot[MIGRATED_KEY] == true) return
        migrationMutex.withLock {
            val latest = context.radioDataStore.data
                .catch { exception -> if (exception is IOException) emit(emptyPreferences()) else throw exception }
                .first()
            if (latest[MIGRATED_KEY] == true) return@withLock
            context.radioDataStore.edit { prefs ->
                if (prefs[MIGRATED_KEY] == true) return@edit
                prefs[LEGACY_FAVORITES_KEY]?.let { favs ->
                    val target = favoritesKey(uid)
                    if (prefs[target] == null) prefs[target] = favs
                    prefs.remove(LEGACY_FAVORITES_KEY)
                }
                prefs[LEGACY_LAST_KEY]?.let { last ->
                    val target = lastKey(uid)
                    if (prefs[target] == null) prefs[target] = last
                    prefs.remove(LEGACY_LAST_KEY)
                }
                prefs[MIGRATED_KEY] = true
            }
        }
    }

    /** The station that played last: «Радио» in the car starts it again. */
    val lastStationId: Flow<String?> = activeUidFlow.flatMapLatest { uid ->
        ensureMigrated(uid)
        context.radioDataStore.data
            .catch { exception -> if (exception is IOException) emit(emptyPreferences()) else throw exception }
            .map { prefs -> prefs[lastKey(uid)] }
    }

    suspend fun setLastStation(stationId: String) {
        val uid = currentUid()
        ensureMigrated(uid)
        context.radioDataStore.edit { prefs -> prefs[lastKey(uid)] = stationId }
    }

    val favoriteStationIds: Flow<Set<String>> = activeUidFlow.flatMapLatest { uid ->
        ensureMigrated(uid)
        context.radioDataStore.data
            .catch { exception ->
                if (exception is IOException) emit(emptyPreferences()) else throw exception
            }
            .map { prefs -> prefs[favoritesKey(uid)] ?: emptySet() }
    }

    suspend fun clearProfile(uid: String) {
        if (uid.isBlank()) return
        context.radioDataStore.edit { prefs ->
            prefs.remove(favoritesKey(uid))
            prefs.remove(lastKey(uid))
        }
    }

    suspend fun migrateProfile(oldUid: String, newUid: String) {
        val invalid = oldUid.isBlank() || newUid.isBlank() || oldUid == newUid
        if (invalid || !UserAccount.isRealUid(newUid)) return
        ensureMigrated(newUid)
        context.radioDataStore.edit { prefs ->
            prefs[favoritesKey(oldUid)]?.let { favs ->
                val target = favoritesKey(newUid)
                if (prefs[target] == null) prefs[target] = favs
                prefs.remove(favoritesKey(oldUid))
            }
            prefs[lastKey(oldUid)]?.let { last ->
                val target = lastKey(newUid)
                if (prefs[target] == null) prefs[target] = last
                prefs.remove(lastKey(oldUid))
            }
        }
    }

    // Bundled logos come from verified sources: the stations' official sites, the Radio Record stations API
    // and the logo files of the stations' own Wikipedia articles. A station without a logo
    // (iconRes = null, empty logoUrl) shows its initial on the brand colours.
    fun getBuiltinStations(): List<RadioStation> {
        return listOf(
            // POPULAR
            RadioStation("evropa_plus", "Европа Плюс", "106.2 FM", "https://ep256.hostingradio.ru:8052/europaplus256.mp3", "https://upload.wikimedia.org/wikipedia/commons/thumb/1/1d/Europa_Plus_Logo.svg/1024px-Europa_Plus_Logo.svg.png", RadioCategory.POPULAR, iconRes = R.drawable.radio_evropa_plus, brandColorStart = 0xFF1E3A8A, brandColorEnd = 0xFF7C3AED, loudness = -16.3, format = "MP3 128"),
            RadioStation("novoe_radio", "Новое Радио", "98.4 FM", "https://icecast-newradio.cdnvideo.ru/newradio3", "", RadioCategory.POPULAR, iconRes = R.drawable.radio_novoe_radio, brandColorStart = 0xFFB91C1C, brandColorEnd = 0xFFF59E0B, loudness = -11.0, format = "MP3 128"),
            RadioStation("like_fm", "Like FM", "87.9 FM", "https://hls-01-gpm.hostingradio.ru/likefm495/playlist.m3u8", "", RadioCategory.POPULAR, iconRes = R.drawable.radio_like_fm, brandColorStart = 0xFFBE185D, brandColorEnd = 0xFF8B5CF6, loudness = -11.1, format = "AAC 128"),
            RadioStation("rus_radio", "Русское Радио", "105.7 FM", "https://rusradio.hostingradio.ru/rusradio96.aacp", "https://upload.wikimedia.org/wikipedia/ru/0/07/Russkoe_radio_logo.png", RadioCategory.POPULAR, iconRes = R.drawable.radio_rus_radio, brandColorStart = 0xFF991B1B, brandColorEnd = 0xFFE11D48, loudness = -9.4, format = "AAC 96"),
            RadioStation("energy", "Energy (NRJ)", "104.2 FM", "https://gpm.hostingradio.ru/gpm-energyfm495.aacp", "https://upload.wikimedia.org/wikipedia/commons/0/07/NRJ_logo.png", RadioCategory.POPULAR, iconRes = R.drawable.radio_energy, brandColorStart = 0xFF1F2937, brandColorEnd = 0xFFEAB308, loudness = -12.2, format = "AAC 96"),
            RadioStation("avtoradio", "Авторадио", "90.3 FM", "https://hls-01-gpm.hostingradio.ru/avtoradio495/playlist.m3u8", "https://upload.wikimedia.org/wikipedia/ru/5/52/Avtoradio_logo_2022.png", RadioCategory.POPULAR, iconRes = R.drawable.radio_avtoradio, brandColorStart = 0xFF1E40AF, brandColorEnd = 0xFF06B6D4, loudness = -12.0, format = "AAC 128"),
            RadioStation("hit_fm", "Хит FM", "107.4 FM", "https://hitfm.hostingradio.ru/hitfm96.aacp", "https://upload.wikimedia.org/wikipedia/ru/b/b3/Hit_fm_logo.png", RadioCategory.POPULAR, iconRes = R.drawable.radio_hit_fm, brandColorStart = 0xFFDB2777, brandColorEnd = 0xFFF97316, loudness = -9.4, format = "AAC 96"),
            RadioStation("rus_wave", "Русская Волна", "Internet", "https://ru1.volna.top/RuWave128", "", RadioCategory.POPULAR, iconRes = R.drawable.radio_rus_wave, brandColorStart = 0xFF103A88, brandColorEnd = 0xFF0E94B8, loudness = -8.3, format = "MP3 128"),
            RadioStation("marusya_fm", "Маруся ФМ", "91.4 FM", "https://radio-holding.ru:9433/marusya_default", "", RadioCategory.POPULAR, iconRes = R.drawable.radio_marusya_fm, brandColorStart = 0xFFBA1C60, brandColorEnd = 0xFFF26634, loudness = -7.8, format = "MP3 128"),
            RadioStation("pilot_fm", "Радио Пилот", "100.4 FM", "https://online.pilotfm.ru/pilot", "", RadioCategory.POPULAR, iconRes = R.drawable.radio_pilot_fm, brandColorStart = 0xFF123256, brandColorEnd = 0xFFF07A24, loudness = -12.8, format = "MP3 128"),
            RadioStation("pravda_radio", "Правда Радио", "99.0 FM", "https://stream2.datacenter.by/gomelskayapravda", "", RadioCategory.POPULAR, iconRes = R.drawable.radio_pravda_radio, brandColorStart = 0xFF7F1012, brandColorEnd = 0xFFD32F2F, loudness = -11.0, format = "MP3 192"),
            RadioStation("radius_fm", "Радиус FM", "103.7 FM", "https://stream2.datacenter.by/radiusfm_main", "", RadioCategory.POPULAR, iconRes = R.drawable.radio_radius_fm, brandColorStart = 0xFF0D3B8E, brandColorEnd = 0xFFE65100, loudness = -10.8, format = "AAC 192"),

            // DANCE
            RadioStation("record", "Radio Record", "98.4 FM", "https://radiorecord.hostingradio.ru/rr_main96.aacp", "", RadioCategory.DANCE, iconRes = R.drawable.radio_record, brandColorStart = 0xFF431407, brandColorEnd = 0xFFF97316, loudness = -7.8, format = "AAC 96"),
            RadioStation("record_mf", "Record Маятник Фуко", "Internet", "https://radiorecord.hostingradio.ru/mf96.aacp", "", RadioCategory.DANCE, iconRes = R.drawable.radio_record_mf, brandColorStart = 0xFF181236, brandColorEnd = 0xFFBE3076, loudness = -7.6, format = "AAC 96"),
            RadioStation("dfm", "DFM", "101.2 FM", "https://dfm.hostingradio.ru/dfm96.aacp", "https://upload.wikimedia.org/wikipedia/ru/b/b5/DFM_logo.png", RadioCategory.DANCE, iconRes = R.drawable.radio_dfm, brandColorStart = 0xFF14532D, brandColorEnd = 0xFF84CC16, loudness = -9.4, format = "AAC 96"),
            RadioStation("record_deep", "Record Deep", "Internet", "https://radiorecord.hostingradio.ru/deep96.aacp", "", RadioCategory.DANCE, iconRes = R.drawable.radio_record_deep, brandColorStart = 0xFF0F172A, brandColorEnd = 0xFF4338CA, loudness = -9.9, format = "AAC 96"),
            RadioStation("record_chillout", "Record Chillout", "Internet", "https://radiorecord.hostingradio.ru/chil96.aacp", "", RadioCategory.DANCE, iconRes = R.drawable.radio_record_chillout, brandColorStart = 0xFF134E4A, brandColorEnd = 0xFF06B6D4, loudness = -10.2, format = "AAC 96"),
            RadioStation("record_russian_mix", "Record Russian Mix", "Internet", "https://radiorecord.hostingradio.ru/rus96.aacp", "", RadioCategory.DANCE, iconRes = R.drawable.radio_record_russian_mix, brandColorStart = 0xFF7F1D1D, brandColorEnd = 0xFFF97316, loudness = -7.6, format = "AAC 96"),
            RadioStation("dfm_disco_90", "DFM Диско 90-х", "Internet", "https://dfm-disc90.hostingradio.ru/disc9096.aacp", "", RadioCategory.DANCE, iconRes = R.drawable.radio_dfm_disco_90, brandColorStart = 0xFF1E3A8A, brandColorEnd = 0xFFDB2777, loudness = -8.7, format = "AAC 96"),
            RadioStation("studio_21", "Studio 21", "89.9 FM", "https://stream.studio21.ru/studio2196.aacp", "", RadioCategory.DANCE, iconRes = R.drawable.radio_studio_21, brandColorStart = 0xFF450A0A, brandColorEnd = 0xFFDC2626, loudness = -11.6, format = "AAC 96"),
            RadioStation("frisky", "Frisky Radio", "Internet", "https://stream.frisky.friskyradio.com/", "", RadioCategory.DANCE, iconRes = R.drawable.radio_frisky, brandColorStart = 0xFF160B36, brandColorEnd = 0xFF6D105B, loudness = -10.5, format = "MP3 96"),

            // ROCK
            RadioStation("maximum", "Радио MAXIMUM", "103.7 FM", "https://maximum.hostingradio.ru/maximum96.aacp", "https://upload.wikimedia.org/wikipedia/ru/8/89/Radio_Maximum_logo.png", RadioCategory.ROCK, iconRes = R.drawable.radio_maximum, brandColorStart = 0xFF450A0A, brandColorEnd = 0xFFB91C1C, loudness = -9.4, format = "AAC 96"),
            RadioStation("nashe_radio", "Наше Радио", "101.7 FM", "https://nashe1.hostingradio.ru/nashe-256", "", RadioCategory.ROCK, iconRes = R.drawable.radio_nashe_radio, brandColorStart = 0xFF7F1D1D, brandColorEnd = 0xFFEA580C, loudness = -8.3, format = "MP3 256"),
            RadioStation("nashe_20", "Наше 2.0", "Internet", "https://nashe1.hostingradio.ru/nashe20-256", "", RadioCategory.ROCK, iconRes = R.drawable.radio_nashe_20, brandColorStart = 0xFF991B1B, brandColorEnd = 0xFFF97316, loudness = -9.0, format = "MP3 256"),
            RadioStation("rock_fm", "Rock FM", "95.2 FM", "https://nashe1.hostingradio.ru/rock-256", "", RadioCategory.ROCK, iconRes = R.drawable.radio_rock_fm, brandColorStart = 0xFF111827, brandColorEnd = 0xFF4B5563, loudness = -8.8, format = "MP3 256"),
            RadioStation("radio_ultra", "Radio Ultra", "Internet", "https://nashe1.hostingradio.ru/ultra-256", "", RadioCategory.ROCK, iconRes = R.drawable.radio_radio_ultra, brandColorStart = 0xFF312E81, brandColorEnd = 0xFF7C3AED, loudness = -7.1, format = "MP3 256"),
            RadioStation("rus_rock", "Радио Русский Рок", "Internet", "https://rock.volna.top/RusRock", "", RadioCategory.ROCK, iconRes = R.drawable.radio_rus_rock, brandColorStart = 0xFF14161C, brandColorEnd = 0xFFA51E24, loudness = -9.4, format = "MP3 128"),
            RadioStation("record_rock", "Радио Рок", "Internet", "https://radiorecord.hostingradio.ru/rock96.aacp", "", RadioCategory.ROCK, iconRes = R.drawable.radio_record_rock, brandColorStart = 0xFF16161A, brandColorEnd = 0xFFDC4A1C, loudness = -9.2, format = "AAC 96"),

            // RETRO
            RadioStation("retro_fm", "Ретро FM", "88.3 FM", "https://retro.hostingradio.ru:8043/retro256.mp3", "https://upload.wikimedia.org/wikipedia/ru/5/55/Retro_FM_logo.png", RadioCategory.RETRO, iconRes = R.drawable.radio_retro_fm, brandColorStart = 0xFF713F12, brandColorEnd = 0xFFEAB308, loudness = -14.2, format = "MP3 128"),
            RadioStation("dorojnoe", "Дорожное Радио", "96.0 FM", "https://europaplussrc.hostingradio.ru:8014/dorognoe320.mp3", "", RadioCategory.RETRO, iconRes = R.drawable.radio_dorojnoe, brandColorStart = 0xFF14532D, brandColorEnd = 0xFF84CC16, loudness = -12.6, format = "MP3 320"),
            RadioStation("radio_7", "Радио 7", "104.7 FM", "https://radio7.hostingradio.ru:8040/radio7256.mp3", "https://upload.wikimedia.org/wikipedia/ru/3/30/Radio_7_logo.png", RadioCategory.RETRO, iconRes = R.drawable.radio_radio_7, brandColorStart = 0xFF1E3A8A, brandColorEnd = 0xFFD97706, loudness = -13.4, format = "MP3 128"),
            RadioStation("radio_dacha", "Радио Дача", "92.4 FM", "https://listen.vdfm.ru:8000/dacha", "https://upload.wikimedia.org/wikipedia/ru/2/23/Radio_Dacha_logo.png", RadioCategory.RETRO, iconRes = R.drawable.radio_radio_dacha, brandColorStart = 0xFF064E3B, brandColorEnd = 0xFF10B981, loudness = -10.6, format = "MP3 128"),
            RadioStation("shanson", "Радио Шансон", "103.0 FM", "https://chanson.hostingradio.ru:8041/chanson128.mp3", "", RadioCategory.RETRO, iconRes = R.drawable.radio_shanson, brandColorStart = 0xFF78350F, brandColorEnd = 0xFFD97706, loudness = -24.4, format = "MP3 128"),
            RadioStation("radio_vanya", "Радио Ваня", "100.1 FM", "https://icecast-radiovanya.cdnvideo.ru/radiovanya", "", RadioCategory.RETRO, iconRes = R.drawable.radio_radio_vanya, brandColorStart = 0xFF1D4ED8, brandColorEnd = 0xFFFBBF24, loudness = -7.7, format = "AAC 64"),
            RadioStation("miliceiskaya", "Милицейская волна", "107.8 FM", "http://radiomv.hostingradio.ru/radiomv256.mp3", "", RadioCategory.RETRO, iconRes = R.drawable.radio_miliceiskaya, brandColorStart = 0xFF10265E, brandColorEnd = 0xFF2460C0, loudness = -8.4, format = "MP3 256"),
            RadioStation("rodnyh_dorog", "Радио Родных Дорог", "Internet", "https://stream1.radiord.ru:8000/live128.mp3", "", RadioCategory.RETRO, iconRes = R.drawable.radio_rodnyh_dorog, brandColorStart = 0xFF164A30, brandColorEnd = 0xFF3E9E5C, loudness = -9.4, format = "MP3 128"),

            // RELAX
            RadioStation("relax_fm", "Relax FM", "90.8 FM", "https://gpm.hostingradio.ru/gpm-relaxfm495.aacp", "https://upload.wikimedia.org/wikipedia/ru/4/4b/Relax_FM_logo.png", RadioCategory.RELAX, iconRes = R.drawable.radio_relax_fm, brandColorStart = 0xFF064E3B, brandColorEnd = 0xFF14B8A6, loudness = -11.7, format = "AAC 96"),
            RadioStation("monte_carlo", "Радио Monte Carlo", "102.1 FM", "https://montecarlo.hostingradio.ru/montecarlo96.aacp", "https://upload.wikimedia.org/wikipedia/ru/c/ca/Monte_Carlo_logo.png", RadioCategory.RELAX, iconRes = R.drawable.radio_monte_carlo, brandColorStart = 0xFF334155, brandColorEnd = 0xFF94A3B8, loudness = -10.3, format = "AAC 96"),
            RadioStation("radio_jazz", "Радио Jazz", "89.1 FM", "https://nashe1.hostingradio.ru/jazz-256", "", RadioCategory.RELAX, iconRes = R.drawable.radio_radio_jazz, brandColorStart = 0xFF451A03, brandColorEnd = 0xFFD97706, loudness = -10.6, format = "MP3 256"),
            RadioStation("radio_kultura", "Радио Культура", "91.6 FM", "https://icecast-vgtrk.cdnvideo.ru/kulturafm_mp3_192kbps", "", RadioCategory.RELAX, iconRes = R.drawable.radio_radio_kultura, brandColorStart = 0xFF581C87, brandColorEnd = 0xFF9333EA, loudness = -24.9, format = "MP3 192"),
            RadioStation("shokolad", "Радио Шоколад", "98.0 FM", "https://choco.hostingradio.ru:10010/fm", "", RadioCategory.RELAX, iconRes = R.drawable.radio_shokolad, brandColorStart = 0xFF381E12, brandColorEnd = 0xFF8A4C2A, loudness = -11.1, format = "MP3 128"),
            RadioStation("dlya_dvoih", "Радио для двоих", "90.6 FM", "https://icecast-radiofortwo.cdnvideo.ru/radiofortwo", "", RadioCategory.RELAX, iconRes = R.drawable.radio_dlya_dvoih, brandColorStart = 0xFF6E184E, brandColorEnd = 0xFFDE447C, loudness = -8.3, format = "AAC 96"),

            // TALK
            RadioStation("comedy_radio", "Comedy Radio", "102.5 FM", "https://gpm.hostingradio.ru/gpm-comedyradio495.aacp", "https://upload.wikimedia.org/wikipedia/ru/f/f6/Comedy_Radio_logo.png", RadioCategory.TALK, iconRes = R.drawable.radio_comedy_radio, brandColorStart = 0xFF991B1B, brandColorEnd = 0xFFEAB308, loudness = -11.8, format = "AAC 96"),
            RadioStation("vesti_fm", "Вести FM", "97.6 FM", "https://icecast-vgtrk.cdnvideo.ru/vestifm_mp3_192kbps", "", RadioCategory.TALK, iconRes = R.drawable.radio_vesti_fm, brandColorStart = 0xFF1E3A8A, brandColorEnd = 0xFF3B82F6, loudness = -24.2, format = "MP3 192"),
            RadioStation("mayak", "Радио Маяк", "103.4 FM", "https://icecast-vgtrk.cdnvideo.ru/mayakfm_mp3_192kbps", "", RadioCategory.TALK, iconRes = R.drawable.radio_mayak, brandColorStart = 0xFF7F1D1D, brandColorEnd = 0xFF1D4ED8, loudness = -24.9, format = "MP3 192"),
            RadioStation("humor_fm", "Юмор FM", "88.7 FM", "https://gpm.hostingradio.ru/gpm-humorfm495.aacp", "", RadioCategory.TALK, iconRes = R.drawable.radio_humor_fm, brandColorStart = 0xFFB45309, brandColorEnd = 0xFFFCD34D, loudness = -10.0, format = "AAC 96"),
            RadioStation("radio_zvezda", "Радио Звезда", "95.6 FM", "https://icecast-zvezda.mediacdn.ru/radio/zvezda/zvezda_128", "", RadioCategory.TALK, iconRes = R.drawable.radio_radio_zvezda, brandColorStart = 0xFF991B1B, brandColorEnd = 0xFFEF4444, loudness = -12.5, format = "MP3 128"),
            RadioStation("sputnik", "Радио Спутник", "91.2 FM", "https://icecast-rian.cdnvideo.ru/voicerus", "", RadioCategory.TALK, iconRes = R.drawable.radio_sputnik, brandColorStart = 0xFF182444, brandColorEnd = 0xFF3476D6, loudness = -21.6, format = "MP3 128"),
            RadioStation("business_fm", "Business FM", "87.5 FM", "https://bfm.hostingradio.ru:8004/fm", "", RadioCategory.TALK, iconRes = R.drawable.radio_business_fm, brandColorStart = 0xFF064E3B, brandColorEnd = 0xFF10B981, loudness = -12.0, format = "MP3 256"),
            RadioStation("radio_kp", "Радио КП", "97.2 FM", "https://kpradio.hostingradio.ru:8000/128", "", RadioCategory.TALK, iconRes = R.drawable.radio_radio_kp, brandColorStart = 0xFF7F1D1D, brandColorEnd = 0xFFF87171, loudness = -13.7, format = "MP3 128"),
            RadioStation("radio_rossii", "Радио России", "97.6 FM", "https://icecast-vgtrk.cdnvideo.ru/rrzonam_mp3_128kbps", "", RadioCategory.TALK, iconRes = R.drawable.radio_radio_rossii, brandColorStart = 0xFF1E3A8A, brandColorEnd = 0xFF60A5FA, loudness = -23.8, format = "MP3 128"),
            RadioStation("silver_rain", "Серебряный Дождь", "100.1 FM", "https://silverrain.hostingradio.ru/silver128.mp3", "", RadioCategory.TALK, iconRes = R.drawable.radio_silver_rain, brandColorStart = 0xFF1E293B, brandColorEnd = 0xFF94A3B8, loudness = -11.9, format = "MP3 128"),

            // KIDS (loudness left null until measured via ffmpeg loudnorm)
            RadioStation("detskoe_radio", "Детское радио", "96.8 FM", "https://gpm.hostingradio.ru/gpm-detifm495.aacp", "", RadioCategory.KIDS, iconRes = R.drawable.radio_detskoe_radio, brandColorStart = 0xFFD9232E, brandColorEnd = 0xFF0088CC, format = "AAC 96")
        )
    }

    suspend fun addFavorite(stationId: String) {
        val uid = currentUid()
        ensureMigrated(uid)
        val key = favoritesKey(uid)
        context.radioDataStore.edit { prefs ->
            val currentFavorites = prefs[key] ?: emptySet()
            val newFavorites = currentFavorites.toMutableSet()
            newFavorites.add(stationId)
            prefs[key] = newFavorites
        }
    }

    suspend fun removeFavorite(stationId: String) {
        val uid = currentUid()
        ensureMigrated(uid)
        val key = favoritesKey(uid)
        context.radioDataStore.edit { prefs ->
            val currentFavorites = prefs[key] ?: emptySet()
            val newFavorites = currentFavorites.toMutableSet()
            newFavorites.remove(stationId)
            prefs[key] = newFavorites
        }
    }

    suspend fun toggleFavorite(stationId: String) {
        val uid = currentUid()
        ensureMigrated(uid)
        val key = favoritesKey(uid)
        context.radioDataStore.edit { prefs ->
            val currentFavorites = prefs[key] ?: emptySet()
            val newFavorites = currentFavorites.toMutableSet()
            if (newFavorites.contains(stationId)) {
                newFavorites.remove(stationId)
            } else {
                newFavorites.add(stationId)
            }
            prefs[key] = newFavorites
        }
    }

    private companion object {
        const val DEFAULT_UID = "default"
        val LEGACY_FAVORITES_KEY = stringSetPreferencesKey("favorite_station_ids")
        val LEGACY_LAST_KEY = stringPreferencesKey("last_station_id")
        val MIGRATED_KEY = booleanPreferencesKey("radio_profile_migrated_v1173")
    }
}
