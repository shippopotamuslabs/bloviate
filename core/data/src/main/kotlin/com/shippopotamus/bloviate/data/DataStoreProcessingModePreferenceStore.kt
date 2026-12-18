package com.shippopotamus.bloviate.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.shippopotamus.bloviate.application.port.ProcessingModePreferencePort
import com.shippopotamus.bloviate.domain.model.ProcessingMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [ProcessingModePreferencePort] backed by the shared preferences
 * DataStore.
 *
 * Persisted format (schema v1, see `contracts/DATA_LAYER_RULES.md` §2): a
 * version int plus the mode enum name. A missing or unknown version, or
 * an unrecognized value, reads as the default [ProcessingMode.ON_DEVICE]
 * — an explicit invalidation, never a silent reinterpretation — and the
 * next save rewrites the record at v1. The default matters here: cloud
 * is opt-in, so a damaged record must never read as cloud.
 */
@Singleton
class DataStoreProcessingModePreferenceStore @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    scope: CoroutineScope,
) : ProcessingModePreferencePort {

    override val selectedMode: StateFlow<ProcessingMode> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { preferences -> preferences.toProcessingMode() }
        .stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = DEFAULT_MODE,
        )

    override suspend fun selectMode(mode: ProcessingMode) {
        dataStore.edit { preferences ->
            preferences[KEY_SCHEMA_VERSION] = SCHEMA_VERSION
            preferences[KEY_MODE] = mode.name
        }
    }

    private fun Preferences.toProcessingMode(): ProcessingMode {
        if (this[KEY_SCHEMA_VERSION] != SCHEMA_VERSION) return DEFAULT_MODE
        val name = this[KEY_MODE] ?: return DEFAULT_MODE
        return runCatching { ProcessingMode.valueOf(name) }.getOrDefault(DEFAULT_MODE)
    }

    private companion object {
        /** The mode an absent or invalidated record reads as: on-device (cloud is opt-in, BLO-234). */
        val DEFAULT_MODE: ProcessingMode = ProcessingMode.ON_DEVICE
        const val SCHEMA_VERSION: Int = 1
        val KEY_SCHEMA_VERSION = intPreferencesKey("processing_mode_schema_version")
        val KEY_MODE = stringPreferencesKey("processing_mode")
    }
}
