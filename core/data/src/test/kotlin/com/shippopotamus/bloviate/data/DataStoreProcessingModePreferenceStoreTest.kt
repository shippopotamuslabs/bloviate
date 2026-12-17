package com.shippopotamus.bloviate.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.shippopotamus.bloviate.domain.model.ProcessingMode
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files

class DataStoreProcessingModePreferenceStoreTest {

    // Unconfined so DataStore work and the stateIn chain complete eagerly
    // inside runTest — the deterministic pattern from UNIT_TESTING.md §3.3.
    private val dataStoreScope = TestScope(UnconfinedTestDispatcher())
    private val storeScope = TestScope(UnconfinedTestDispatcher())
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var store: DataStoreProcessingModePreferenceStore

    @BeforeEach
    fun setup() {
        val file = Files.createTempFile("processing-mode-preference-test", ".preferences_pb").toFile()
        dataStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { file },
        )
        store = DataStoreProcessingModePreferenceStore(dataStore, storeScope)
    }

    @Test
    fun `default selection is on-device`() = runTest {
        assertEquals(ProcessingMode.ON_DEVICE, store.selectedMode.value)
    }

    @Test
    fun `selecting cloud publishes and persists across store instances`() = runTest {
        store.selectMode(ProcessingMode.CLOUD)

        assertEquals(ProcessingMode.CLOUD, store.selectedMode.value)

        val reread = DataStoreProcessingModePreferenceStore(dataStore, storeScope)
        assertEquals(ProcessingMode.CLOUD, reread.selectedMode.value)
    }

    @Test
    fun `selecting on-device again round trips`() = runTest {
        store.selectMode(ProcessingMode.CLOUD)
        store.selectMode(ProcessingMode.ON_DEVICE)

        assertEquals(ProcessingMode.ON_DEVICE, store.selectedMode.value)
    }

    @Test
    fun `an unrecognized persisted value reads as on-device`() = runTest {
        dataStore.edit { preferences ->
            preferences[intPreferencesKey("processing_mode_schema_version")] = 1
            preferences[stringPreferencesKey("processing_mode")] = "SIDEWAYS"
        }

        assertEquals(ProcessingMode.ON_DEVICE, store.selectedMode.value)
    }

    @Test
    fun `an unknown schema version invalidates the record to on-device`() = runTest {
        dataStore.edit { preferences ->
            preferences[intPreferencesKey("processing_mode_schema_version")] = 99
            preferences[stringPreferencesKey("processing_mode")] = "CLOUD"
        }

        // Cloud is opt-in: a record the current schema cannot vouch for
        // must never read as cloud.
        assertEquals(ProcessingMode.ON_DEVICE, store.selectedMode.value)
    }
}
