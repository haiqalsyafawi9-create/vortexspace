package com.example.vortex.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.vortex.model.AppSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.vortexSettingsStore: DataStore<Preferences> by preferencesDataStore(name = "vortex_settings")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val VIRTUAL_SPACE_NAME = stringPreferencesKey("virtual_space_name")
        val MEMORY_SCANNER_ENABLED = booleanPreferencesKey("memory_scanner_enabled")
        val IO_REDIRECTION_ENABLED = booleanPreferencesKey("io_redirection_enabled")
        val ZERO_COPY_OBB_ENABLED = booleanPreferencesKey("zero_copy_obb_enabled")
        val PREFERRED_ABI = stringPreferencesKey("preferred_abi")
        val AUTO_CLEAN_SESSION = booleanPreferencesKey("auto_clean_session")
    }

    val settingsFlow: Flow<AppSettings> = context.vortexSettingsStore.data.map { prefs ->
        AppSettings(
            virtualSpaceName = prefs[Keys.VIRTUAL_SPACE_NAME] ?: "VortexSpace",
            memoryScannerEnabled = prefs[Keys.MEMORY_SCANNER_ENABLED] ?: false,
            ioRedirectionEnabled = prefs[Keys.IO_REDIRECTION_ENABLED] ?: true,
            zeroCopyObbEnabled = prefs[Keys.ZERO_COPY_OBB_ENABLED] ?: true,
            preferredAbi = prefs[Keys.PREFERRED_ABI] ?: "arm64-v8a",
            autoCleanSessionOnExit = prefs[Keys.AUTO_CLEAN_SESSION] ?: true
        )
    }

    suspend fun setMemoryScannerEnabled(enabled: Boolean) {
        context.vortexSettingsStore.edit { it[Keys.MEMORY_SCANNER_ENABLED] = enabled }
    }

    suspend fun setIoRedirectionEnabled(enabled: Boolean) {
        context.vortexSettingsStore.edit { it[Keys.IO_REDIRECTION_ENABLED] = enabled }
    }

    suspend fun setZeroCopyObbEnabled(enabled: Boolean) {
        context.vortexSettingsStore.edit { it[Keys.ZERO_COPY_OBB_ENABLED] = enabled }
    }

    suspend fun setAutoCleanSession(enabled: Boolean) {
        context.vortexSettingsStore.edit { it[Keys.AUTO_CLEAN_SESSION] = enabled }
    }

    suspend fun setVirtualSpaceName(name: String) {
        val sanitized = name.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "VortexSpace" }
        context.vortexSettingsStore.edit { it[Keys.VIRTUAL_SPACE_NAME] = sanitized }
    }

    suspend fun setPreferredAbi(abi: String) {
        context.vortexSettingsStore.edit { it[Keys.PREFERRED_ABI] = abi }
    }
}
