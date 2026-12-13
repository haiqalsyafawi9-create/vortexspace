package com.example.vortex.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import com.example.vortex.model.CrashReport
import com.example.vortex.model.ImportSource
import com.example.vortex.model.ProfilePreset
import com.example.vortex.model.VirtualAppEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

@Entity(tableName = "virtual_apps")
data class VirtualAppEntity(
    @PrimaryKey val packageName: String,
    val id: String,
    val displayName: String,
    val versionName: String,
    val versionCode: Long,
    val sourceType: String,
    val apkPath: String,
    val primaryAbi: String,
    val supportedAbisCsv: String,
    val componentCount: Int,
    val obbFileCount: Int,
    val obbTotalBytes: Long,
    val dataTotalBytes: Long,
    val dexCacheBytes: Long,
    val nativeLibBytes: Long,
    val activeProfile: String,
    val lastLaunchedEpochMs: Long?,
    val launchCount: Int
) {
    fun toDomain(): VirtualAppEntry = VirtualAppEntry(
        id = id,
        packageName = packageName,
        displayName = displayName,
        versionName = versionName,
        versionCode = versionCode,
        sourceType = runCatching { ImportSource.valueOf(sourceType) }.getOrDefault(ImportSource.EXTERNAL_APK),
        apkPath = apkPath,
        primaryAbi = primaryAbi,
        supportedAbisInApk = supportedAbisCsv.split(",").filter { it.isNotBlank() },
        componentCount = componentCount,
        obbFileCount = obbFileCount,
        obbTotalBytes = obbTotalBytes,
        dataTotalBytes = dataTotalBytes,
        dexCacheBytes = dexCacheBytes,
        nativeLibBytes = nativeLibBytes,
        activeProfile = runCatching { ProfilePreset.valueOf(activeProfile) }.getOrDefault(ProfilePreset.CLEAN_DEFAULT),
        lastLaunchedEpochMs = lastLaunchedEpochMs,
        launchCount = launchCount
    )

    companion object {
        fun fromDomain(e: VirtualAppEntry): VirtualAppEntity = VirtualAppEntity(
            packageName = e.packageName,
            id = e.id,
            displayName = e.displayName,
            versionName = e.versionName,
            versionCode = e.versionCode,
            sourceType = e.sourceType.name,
            apkPath = e.apkPath,
            primaryAbi = e.primaryAbi,
            supportedAbisCsv = e.supportedAbisInApk.joinToString(","),
            componentCount = e.componentCount,
            obbFileCount = e.obbFileCount,
            obbTotalBytes = e.obbTotalBytes,
            dataTotalBytes = e.dataTotalBytes,
            dexCacheBytes = e.dexCacheBytes,
            nativeLibBytes = e.nativeLibBytes,
            activeProfile = e.activeProfile.name,
            lastLaunchedEpochMs = e.lastLaunchedEpochMs,
            launchCount = e.launchCount
        )
    }
}

@Entity(tableName = "crash_reports")
data class CrashReportEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val packageName: String,
    val displayName: String,
    val processName: String,
    val crashType: String,
    val summary: String,
    val details: String,
    val timestampMs: Long,
    val hostSurvived: Boolean
) {
    fun toDomain(): CrashReport = CrashReport(
        id = id,
        packageName = packageName,
        displayName = displayName,
        processName = processName,
        crashType = crashType,
        summary = summary,
        details = details,
        timestampMs = timestampMs,
        hostSurvived = hostSurvived
    )
}

@Dao
interface VirtualAppDao {
    @Query("SELECT * FROM virtual_apps ORDER BY COALESCE(lastLaunchedEpochMs, 0) DESC, displayName ASC")
    fun observeAll(): Flow<List<VirtualAppEntity>>

    @Query("SELECT * FROM virtual_apps")
    suspend fun getAllOnce(): List<VirtualAppEntity>

    @Query("SELECT * FROM virtual_apps WHERE packageName = :pkg LIMIT 1")
    suspend fun getByPackage(pkg: String): VirtualAppEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: VirtualAppEntity)

    @Query("DELETE FROM virtual_apps WHERE packageName = :pkg")
    suspend fun deleteByPackage(pkg: String)

    @Query("UPDATE virtual_apps SET activeProfile = :profile WHERE packageName = :pkg")
    suspend fun updateProfile(pkg: String, profile: String)

    @Query("UPDATE virtual_apps SET lastLaunchedEpochMs = :ts, launchCount = launchCount + 1 WHERE packageName = :pkg")
    suspend fun markLaunched(pkg: String, ts: Long)
}

@Dao
interface CrashReportDao {
    @Query("SELECT * FROM crash_reports ORDER BY timestampMs DESC LIMIT 20")
    fun observeRecent(): Flow<List<CrashReportEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(report: CrashReportEntity)

    @Query("DELETE FROM crash_reports")
    suspend fun clearAll()
}

@Database(
    entities = [VirtualAppEntity::class, CrashReportEntity::class],
    version = 1,
    exportSchema = false
)
abstract class VortexDatabase : RoomDatabase() {
    abstract fun virtualAppDao(): VirtualAppDao
    abstract fun crashReportDao(): CrashReportDao

    companion object {
        @Volatile
        private var INSTANCE: VortexDatabase? = null

        fun getInstance(context: Context): VortexDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    VortexDatabase::class.java,
                    "vortex_space.db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}

class VirtualRepository(context: Context) {
    private val db = VortexDatabase.getInstance(context)
    private val appDao = db.virtualAppDao()
    private val crashDao = db.crashReportDao()

    val appsFlow: Flow<List<VirtualAppEntry>> =
        appDao.observeAll().map { list -> list.map { it.toDomain() } }

    val crashesFlow: Flow<List<CrashReport>> =
        crashDao.observeRecent().map { list -> list.map { it.toDomain() } }

    suspend fun getAllAppsOnce(): List<VirtualAppEntry> =
        appDao.getAllOnce().map { it.toDomain() }

    suspend fun getApp(packageName: String): VirtualAppEntry? =
        appDao.getByPackage(packageName)?.toDomain()

    suspend fun upsertApp(entry: VirtualAppEntry) {
        appDao.upsert(VirtualAppEntity.fromDomain(entry))
    }

    suspend fun deleteApp(packageName: String) {
        appDao.deleteByPackage(packageName)
    }

    suspend fun updateProfile(packageName: String, profile: ProfilePreset) {
        appDao.updateProfile(packageName, profile.name)
    }

    suspend fun markLaunched(packageName: String) {
        appDao.markLaunched(packageName, System.currentTimeMillis())
    }

    suspend fun recordCrash(report: CrashReport) {
        crashDao.insert(
            CrashReportEntity(
                packageName = report.packageName,
                displayName = report.displayName,
                processName = report.processName,
                crashType = report.crashType,
                summary = report.summary,
                details = report.details,
                timestampMs = report.timestampMs,
                hostSurvived = report.hostSurvived
            )
        )
    }

    suspend fun clearCrashReports() {
        crashDao.clearAll()
    }
}
