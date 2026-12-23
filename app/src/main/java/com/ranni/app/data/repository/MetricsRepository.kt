package com.ranni.app.data.repository

import com.ranni.app.data.db.MetricsConfigDao
import com.ranni.app.data.model.MAX_TIMELINE_MONTHS
import com.ranni.app.data.model.MetricsConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class MetricsRepository(private val dao: MetricsConfigDao) {
    // Installs (or restored backups) that saved the removed 24m timeline fall back to the longest
    // remaining option, so no migration is needed and Preferences always has a selected button.
    fun getConfig(): Flow<MetricsConfig> = dao.getConfig().map { stored ->
        val config = stored ?: MetricsConfig()
        config.copy(timelineMonths = config.timelineMonths.coerceAtMost(MAX_TIMELINE_MONTHS))
    }
    suspend fun updateConfig(config: MetricsConfig) = dao.upsert(config)
}
