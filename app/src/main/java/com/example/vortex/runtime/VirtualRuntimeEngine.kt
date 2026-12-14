package com.example.vortex.runtime

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.AppComponentFactory
import android.app.Application
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.res.AssetManager
import android.content.res.Resources
import android.content.res.loader.ResourcesLoader
import android.content.res.loader.ResourcesProvider
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import android.view.ContextThemeWrapper
import com.example.vortex.abi.AbiCacheManager
import com.example.vortex.engine.AxmlManifestParser
import com.example.vortex.model.ImportSource
import com.example.vortex.model.ProfilePreset
import com.example.vortex.nativebridge.VortexNativeCore
import com.example.vortex.storage.VirtualStorageManager
import dalvik.system.DexClassLoader
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Proxy

data class GuestLaunchRequest(
    val packageName: String,
    val displayName: String,
    val apkPath: String,
    val sourceType: ImportSource,
    val virtualSpaceName: String,
    val profile: ProfilePreset,
    val preferredAbi: String,
    val ioRedirectEnabled: Boolean,
    val memoryScannerEnabled: Boolean
)

data class PreparedGuestRuntime(
    val request: GuestLaunchRequest,
    val guestClassLoader: ClassLoader,
    val guestResources: Resources,
    val guestPackageInfo: PackageInfo?,
    val guestAppInfo: ApplicationInfo,
    val guestContext: GuestContextWrapper,
    val guestApplication: Application?,
    val guestAppComponentFactory: Any? = null,
    val guestLoadedApkReady: Boolean = false,
    val guestLoadedApk: Any? = null,
    val launcherActivityClass: String?,
    val activityInfoMap: Map<String, ActivityInfo>,
    val instrumentationHooked: Boolean,
    val selectedAbi: String,
    val extractedSoCount: Int,
    val diagnosticNote: String? = null
)

/**
 * Core user-space virtualization runtime executing inside `:guest_p0`.
 * Loads guest DEX + Split APKs + Static Shared Libraries (e.g. TrichromeLibrary),
 * isolated AssetManager Resources, AppComponentFactory, LoadedApk + ActivityThread.mH,
 * IPackageManager + Binder proxies, and executes real guest Activities in StubProxyActivityP0.
 */
object VirtualRuntimeEngine {
    private const val TAG = "VirtualRuntimeEngine"
    const val EXTRA_TARGET_GUEST_ACTIVITY = "__vortex_target_guest_activity__"
    const val EXTRA_FALLBACK_REASON = "__vortex_fallback_reason__"

    @Volatile
    var activeRuntime: PreparedGuestRuntime? = null
        private set

    @Volatile
    var activeGuestApplication: Application? = null
        private set

    @Volatile
    var activeGuestLoadedApk: Any? = null
        private set

    @Volatile
    var lastActivityLaunchError: String? = null

    @Volatile
    private var hostPackageNameCaptured: String? = null

    @Volatile
    private var hostProcessNameCaptured: String? = null

    @Volatile
    private var hostInitialApplicationCaptured: Application? = null

    fun hostPackageNameOrDefault(context: Context): String =
        hostPackageNameCaptured ?: context.packageName

    fun prepareSession(context: Context, req: GuestLaunchRequest): Result<PreparedGuestRuntime> = runCatching {
        HiddenApiHelper.exemptAll()

        val storageManager = VirtualStorageManager(context)
        val abiCacheManager = AbiCacheManager(context)

        // Clear stale LoadedApk entry if switching to a different guest package in :guest_p0
        val prevPkg = activeRuntime?.request?.packageName
        if (prevPkg != null && prevPkg != req.packageName) {
            removePackageFromActivityThread(prevPkg)
            activeGuestLoadedApk = null
            activeGuestApplication = null
        }

        // 1. Arm crash handlers (native + Java) & native IO redirection in :guest_p0
        val crashFile = storageManager.getCrashReportFile(req.packageName)
        VortexNativeCore.installCrashGuard(crashFile.absolutePath)
        installJavaCrashGuard(crashFile, req.packageName)
        if (req.ioRedirectEnabled) {
            storageManager.bindIoRedirectionForSession(req.virtualSpaceName, req.packageName, req.profile)
        } else {
            VortexNativeCore.clearRedirectRules()
        }

        // 2. Parse AXML early so static shared libraries (e.g. TrichromeLibrary) & splits are resolved
        val preAxml = AxmlManifestParser.parseFromApk(req.apkPath)
        val resolvedPaths = resolveApkAndSplits(context, req, preAxml?.staticSharedLibraries.orEmpty())
        val allApkPaths = (listOf(resolvedPaths.baseApk) + resolvedPaths.splitApks + resolvedPaths.sharedLibApks).distinct()
        val primaryApkFile = File(resolvedPaths.baseApk)
        if (!primaryApkFile.exists() || !primaryApkFile.canRead()) {
            error("File APK tidak ditemukan atau tidak dapat dibaca: ${primaryApkFile.absolutePath}")
        }
        allApkPaths.forEach { path ->
            runCatching {
                val f = File(path)
                if (f.exists() && f.canWrite()) f.setReadOnly()
            }
        }

        // 3. Prepare ABI .so across base + split + static library APKs & oat dir
        val abiPrep = abiCacheManager.prepareArtifactsForApks(
            req.packageName,
            allApkPaths,
            req.preferredAbi
        )
        val dexOptDir = abiCacheManager.getPackageDexOptDir(req.packageName)
        val libDir = abiCacheManager.getPackageLibDir(req.packageName, abiPrep.selectedAbi)

        // 4. Parse PackageInfo & binary AXML manifest
        val pkgInfo = loadGuestPackageInfo(context, req, primaryApkFile.absolutePath)
        val axml = AxmlManifestParser.parseFromApk(primaryApkFile.absolutePath) ?: preAxml
        val launcherActivity = resolveLauncherActivity(
            context,
            req,
            pkgInfo,
            axml?.launcherActivityClassName,
            axml?.firstActivityClassName
        )

        // 5. Build Guest ClassLoader (libDir + APK zip native paths for STORED .so like libmonochrome_64.so)
        val extraFrameworkJars = resolveOptionalFrameworkJars(axml?.usesLibraries.orEmpty())
        val joinedDexPath = (allApkPaths + extraFrameworkJars).distinct().joinToString(File.pathSeparator)
        val nativeSearchPaths = buildList {
            add(libDir.absolutePath)
            allApkPaths.forEach { apk ->
                add("$apk!/lib/${abiPrep.selectedAbi}")
            }
        }.joinToString(File.pathSeparator)

        var guestClassLoader: ClassLoader = DexClassLoader(
            joinedDexPath,
            dexOptDir.absolutePath,
            nativeSearchPaths,
            context.classLoader.parent ?: ClassLoader.getSystemClassLoader()
        )

        // 6. Build isolated Guest Resources (AssetManager.addAssetPath + addAssetPathAsSharedLibrary)
        val guestResources = buildGuestResources(
            context,
            listOf(resolvedPaths.baseApk) + resolvedPaths.splitApks,
            resolvedPaths.sharedLibApks,
            guestClassLoader
        )

        // 7. Hydrate ApplicationInfo, PackageInfo & ActivityInfo map completely
        val virtualInternalDataDir = storageManager.getPackageInternalDataDir(req.virtualSpaceName, req.packageName, req.profile)
        val virtualExternalDataDir = storageManager.getPackageDataDir(req.virtualSpaceName, req.packageName, req.profile)
        val virtualObbDir = storageManager.getPackageObbDir(req.virtualSpaceName, req.packageName)
        val splitPathsArray = resolvedPaths.splitApks.takeIf { it.isNotEmpty() }?.toTypedArray()
        val splitNamesArray = resolvedPaths.splitNames?.takeIf { it.size == resolvedPaths.splitApks.size }?.toTypedArray()
        val sharedLibsArray = resolvedPaths.sharedLibApks.takeIf { it.isNotEmpty() }?.toTypedArray()

        val guestAppInfo = (pkgInfo?.applicationInfo ?: ApplicationInfo()).apply {
            packageName = req.packageName
            processName = req.packageName
            sourceDir = primaryApkFile.absolutePath
            publicSourceDir = primaryApkFile.absolutePath
            splitSourceDirs = splitPathsArray
            splitPublicSourceDirs = splitPathsArray
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && splitNamesArray != null) {
                splitNames = splitNamesArray
            }
            if (sharedLibsArray != null) {
                sharedLibraryFiles = sharedLibsArray
            }
            nativeLibraryDir = libDir.absolutePath
            dataDir = virtualInternalDataDir.absolutePath
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                deviceProtectedDataDir = virtualInternalDataDir.absolutePath
            }
            uid = Process.myUid()
            if (axml?.applicationThemeResId != null && axml.applicationThemeResId != 0) {
                theme = axml.applicationThemeResId
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && appComponentFactory.isNullOrBlank()) {
                axml?.appComponentFactory?.let { appComponentFactory = it }
            }
        }
        pkgInfo?.applicationInfo = guestAppInfo

        val activityMap = LinkedHashMap<String, ActivityInfo>()
        pkgInfo?.activities?.forEach { act ->
            act.packageName = req.packageName
            act.applicationInfo = guestAppInfo
            if (act.theme == 0) {
                axml?.activityThemes?.get(act.name)?.takeIf { it != 0 }?.let { act.theme = it }
            }
            if (act.screenOrientation == ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
                axml?.activityOrientations?.get(act.name)?.let { act.screenOrientation = it }
            }
            activityMap[act.name] = act
        }
        pkgInfo?.providers?.forEach { p ->
            p.packageName = req.packageName
            p.applicationInfo = guestAppInfo
        }
        pkgInfo?.services?.forEach { s ->
            s.packageName = req.packageName
            s.applicationInfo = guestAppInfo
        }
        pkgInfo?.receivers?.forEach { r ->
            r.packageName = req.packageName
            r.applicationInfo = guestAppInfo
        }

        // Instantiate guest AppComponentFactory if declared (e.g. Chrome's SplitCompatAppComponentFactory)
        val factoryName = axml?.appComponentFactory
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) guestAppInfo.appComponentFactory else null
        val guestFactory = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !factoryName.isNullOrBlank()) {
            runCatching {
                guestClassLoader.loadClass(factoryName).getDeclaredConstructor().newInstance()
            }.getOrNull()
        } else {
            null
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && guestFactory is AppComponentFactory) {
            runCatching {
                guestClassLoader = guestFactory.instantiateClassLoader(guestClassLoader, guestAppInfo)
            }
        }
        attachClassLoaderToResources(guestResources, guestClassLoader)

        val guestContext = GuestContextWrapper(
            hostBase = context.applicationContext,
            guestPackageName = req.packageName,
            guestResources = guestResources,
            guestClassLoader = guestClassLoader,
            guestAppInfo = guestAppInfo,
            virtualDataRoot = virtualInternalDataDir,
            virtualObbDir = virtualObbDir,
            guestThemeResId = guestAppInfo.theme,
            virtualExternalDataDir = virtualExternalDataDir
        )

        // 8. Capture host identity & hook IPackageManager, Instrumentation, and Binder proxies
        captureHostProcessIdentity(context.packageName)
        installPackageManagerHook(context.applicationContext, context.packageName, req.packageName)
        val instrOk = installVirtualInstrumentation()
        installActivityStartProxy(context.packageName, req.packageName)
        installSystemServiceBinderHooks(context.applicationContext, context.packageName, req.packageName)

        val runtime = PreparedGuestRuntime(
            request = req,
            guestClassLoader = guestClassLoader,
            guestResources = guestResources,
            guestPackageInfo = pkgInfo,
            guestAppInfo = guestAppInfo,
            guestContext = guestContext,
            guestApplication = null,
            guestAppComponentFactory = guestFactory,
            guestLoadedApkReady = false,
            launcherActivityClass = launcherActivity,
            activityInfoMap = activityMap,
            instrumentationHooked = instrOk,
            selectedAbi = abiPrep.selectedAbi,
            extractedSoCount = abiPrep.extractedLibCount,
            diagnosticNote = axml?.applicationClassName
        )
        activeRuntime = runtime
        lastActivityLaunchError = null
        runtime
    }

    /**
     * Must be called on the Main Thread: initializes guest ContentProviders, Application.onCreate(),
     * and runs a pre-flight attachBaseContext probe on the target Activity so any incompatibility
     * (like Trichrome static-library singletons) is caught cleanly BEFORE ActivityThread launches
     * StubProxyActivityP0 (avoiding ActivityThread.reportSizeConfigurations NPE).
     */
    fun initializeGuestMainThreadAndPreflight(runtime: PreparedGuestRuntime): Result<PreparedGuestRuntime> = runCatching {
        // Spoof ActivityThread processName to guest packageName (removing `:guest_p0` colon
        // so apps like Chrome recognize this as the main browser process!) while keeping opPackageName = hostPkg.
        applyGuestProcessIdentity(runtime.request.packageName, null)

        // 1. Create and attach guest Application FIRST (AOSP handleBindApplication order)
        val declaredAppClass = runtime.diagnosticNote?.takeIf { it.isNotBlank() }
            ?: runtime.guestPackageInfo?.applicationInfo?.className?.takeIf { it.isNotBlank() }
            ?: Application::class.java.name

        val appResult = createAndAttachGuestApplication(
            runtime.guestClassLoader,
            declaredAppClass,
            runtime.guestContext,
            runtime.guestAppComponentFactory
        )
        val app = appResult.getOrElse { err ->
            restoreHostProcessIdentity()
            val root = generateSequence(err) { it.cause }.lastOrNull() ?: err
            error("Gagal menginisialisasi Application ($declaredAppClass): ${root.javaClass.simpleName}: ${root.message}")
        }
        activeGuestApplication = app

        // 2. Register mInitialApplication, guest LoadedApk in mPackages, and mH hook BEFORE ContentProviders & app.onCreate()
        applyGuestProcessIdentity(runtime.request.packageName, app)
        var updatedRuntime = runtime.copy(guestApplication = app, diagnosticNote = null)
        activeRuntime = updatedRuntime

        val loadedApk = registerGuestLoadedApk(updatedRuntime, app)
        if (loadedApk != null) {
            activeGuestLoadedApk = loadedApk
            updatedRuntime = updatedRuntime.copy(
                guestLoadedApkReady = true,
                guestLoadedApk = loadedApk
            )
            activeRuntime = updatedRuntime
        }
        installActivityThreadHandlerHook()

        // 3. Attach guest ContentProviders BEFORE Application.onCreate() (standard AOSP order)
        updatedRuntime.guestPackageInfo?.providers?.forEach { providerInfo ->
            val pName = providerInfo.name
            if (!pName.isNullOrBlank()) {
                runCatching {
                    val provider = instantiateProviderCompat(
                        updatedRuntime.guestClassLoader,
                        pName,
                        updatedRuntime.guestAppComponentFactory
                    )
                    provider.attachInfo(updatedRuntime.guestContext, providerInfo)
                }
            }
        }

        // 4. Now invoke Application.onCreate() after providers and LoadedApk are ready
        runCatching {
            app.onCreate()
        }.onFailure { err ->
            restoreHostProcessIdentity()
            val root = generateSequence(err) { it.cause }.lastOrNull() ?: err
            error("Gagal menjalankan Application.onCreate ($declaredAppClass): ${root.javaClass.simpleName}: ${root.message}")
        }

        // Pre-flight check: instantiate launcher Activity & invoke attachBaseContext(guestContext)
        val targetActivity = updatedRuntime.launcherActivityClass
            ?: error("Activity peluncur (MAIN/LAUNCHER) tidak ditemukan di AndroidManifest.xml APK.")

        runCatching {
            val probeIntent = Intent(Intent.ACTION_MAIN).apply {
                setClassName(updatedRuntime.request.packageName, targetActivity)
            }
            val probeActivity = instantiateActivityCompat(
                updatedRuntime.guestClassLoader,
                targetActivity,
                probeIntent,
                updatedRuntime.guestAppComponentFactory
            )
            findFieldInHierarchyGlobal(Activity::class.java, "mApplication")?.let { f ->
                f.isAccessible = true
                f.set(probeActivity, app)
            }
            updatedRuntime.activityInfoMap[targetActivity]?.let { actInfo ->
                findFieldInHierarchyGlobal(Activity::class.java, "mActivityInfo")?.let { f ->
                    f.isAccessible = true
                    f.set(probeActivity, actInfo)
                }
            }
            findFieldInHierarchyGlobal(Activity::class.java, "mIntent")?.let { f ->
                f.isAccessible = true
                f.set(probeActivity, probeIntent)
            }
            val attachBase = findMethodInHierarchy(
                probeActivity.javaClass,
                "attachBaseContext",
                Context::class.java
            )?.apply { isAccessible = true }
                ?: error("Metode attachBaseContext tidak ditemukan pada ${probeActivity.javaClass.name}")
            attachBase.invoke(probeActivity, updatedRuntime.guestContext)
        }.onFailure { err ->
            restoreHostProcessIdentity()
            val root = generateSequence(err) { it.cause }.lastOrNull() ?: err
            error("Activity '$targetActivity' gagal di-attach ke ruang virtual: ${root.javaClass.simpleName}: ${root.message}")
        }

        updatedRuntime
    }

    internal fun instantiateActivityCompat(
        guestClassLoader: ClassLoader,
        className: String,
        intent: Intent?,
        appComponentFactory: Any?
    ): Activity {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && appComponentFactory is AppComponentFactory) {
            return appComponentFactory.instantiateActivity(guestClassLoader, className, intent)
        }
        val cls = guestClassLoader.loadClass(className)
        return cls.getDeclaredConstructor().newInstance() as Activity
    }

    private fun instantiateProviderCompat(
        guestClassLoader: ClassLoader,
        className: String,
        appComponentFactory: Any?
    ): android.content.ContentProvider {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && appComponentFactory is AppComponentFactory) {
            return appComponentFactory.instantiateProvider(guestClassLoader, className)
        }
        val cls = guestClassLoader.loadClass(className)
        return cls.getDeclaredConstructor().newInstance() as android.content.ContentProvider
    }

    private fun createAndAttachGuestApplication(
        guestClassLoader: ClassLoader,
        appClassName: String,
        guestContext: GuestContextWrapper,
        appComponentFactory: Any?
    ): Result<Application> = runCatching {
        val app = if (appClassName == Application::class.java.name) {
            Application()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && appComponentFactory is AppComponentFactory) {
            appComponentFactory.instantiateApplication(guestClassLoader, appClassName)
        } else {
            guestClassLoader.loadClass(appClassName).getDeclaredConstructor().newInstance() as Application
        }
        val attachMethod = Application::class.java.getDeclaredMethod("attach", Context::class.java)
            .apply { isAccessible = true }
        attachMethod.invoke(app, guestContext)
        app
    }

    private data class ResolvedApkPaths(
        val baseApk: String,
        val splitApks: List<String>,
        val splitNames: List<String>?,
        val sharedLibApks: List<String>
    )

    private fun resolveApkAndSplits(
        context: Context,
        req: GuestLaunchRequest,
        staticSharedLibNames: List<String>
    ): ResolvedApkPaths {
        var baseApk = req.apkPath
        val splitApks = mutableListOf<String>()
        var splitNames: List<String>? = null
        val sharedLibApks = mutableListOf<String>()

        if (req.apkPath.isNotBlank() && req.sourceType == ImportSource.EXTERNAL_APK) {
            val apkFile = File(req.apkPath)
            val parent = apkFile.parentFile
            if (parent != null && parent.name == "bundle_${req.packageName}") {
                parent.listFiles { f -> f.isFile && f.name.endsWith(".apk", ignoreCase = true) }
                    ?.sortedBy { it.name }
                    ?.forEach { split ->
                        if (split.absolutePath != baseApk && split.absolutePath !in splitApks) {
                            splitApks.add(split.absolutePath)
                        }
                    }
            }
        }

        if (req.sourceType == ImportSource.INSTALLED_APP) {
            runCatching {
                val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.packageManager.getApplicationInfo(
                        req.packageName,
                        PackageManager.ApplicationInfoFlags.of(PackageManager.GET_SHARED_LIBRARY_FILES.toLong())
                    )
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getApplicationInfo(req.packageName, PackageManager.GET_SHARED_LIBRARY_FILES)
                }
                val base = appInfo.publicSourceDir ?: appInfo.sourceDir
                if (!base.isNullOrBlank()) {
                    baseApk = base
                }
                appInfo.splitPublicSourceDirs?.forEach { split ->
                    if (!split.isNullOrBlank() && split != baseApk && split !in splitApks) {
                        splitApks.add(split)
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val names = appInfo.splitNames
                    if (names != null && names.size == splitApks.size) {
                        splitNames = names.toList()
                    }
                }
                appInfo.sharedLibraryFiles?.forEach { libPath ->
                    if (!libPath.isNullOrBlank() && libPath != baseApk && libPath !in splitApks && libPath !in sharedLibApks) {
                        sharedLibApks.add(libPath)
                    }
                }
            }
        }

        // Also resolve declared <uses-static-library> packages (e.g. TrichromeLibrary for Chrome APKs)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && staticSharedLibNames.isNotEmpty()) {
            runCatching {
                val libs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.packageManager.getSharedLibraries(PackageManager.PackageInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getSharedLibraries(0)
                }
                for (lib in libs) {
                    if (lib.name in staticSharedLibNames) {
                        val declPkg = lib.declaringPackage.packageName
                        runCatching {
                            val libApp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                context.packageManager.getApplicationInfo(
                                    declPkg,
                                    PackageManager.ApplicationInfoFlags.of(0L)
                                )
                            } else {
                                @Suppress("DEPRECATION")
                                context.packageManager.getApplicationInfo(declPkg, 0)
                            }
                            val libApk = libApp.publicSourceDir ?: libApp.sourceDir
                            if (!libApk.isNullOrBlank() && libApk !in sharedLibApks) {
                                sharedLibApks.add(libApk)
                            }
                            libApp.splitPublicSourceDirs?.forEach { split ->
                                if (!split.isNullOrBlank() && split !in sharedLibApks) {
                                    sharedLibApks.add(split)
                                }
                            }
                        }
                    }
                }
            }
        }

        return ResolvedApkPaths(
            baseApk = baseApk,
            splitApks = splitApks.distinct(),
            splitNames = splitNames,
            sharedLibApks = sharedLibApks.distinct()
        )
    }

    private fun resolveOptionalFrameworkJars(usesLibraries: List<String>): List<String> {
        val candidates = mutableListOf<String>()
        if ("org.apache.http.legacy" in usesLibraries || usesLibraries.isEmpty()) {
            listOf(
                "/system/framework/org.apache.http.legacy.jar",
                "/system/framework/org.apache.http.legacy.boot.jar"
            ).firstOrNull { File(it).exists() }?.let { candidates.add(it) }
        }
        usesLibraries.forEach { lib ->
            val f = File("/system/framework/$lib.jar")
            if (f.exists() && f.absolutePath !in candidates) {
                candidates.add(f.absolutePath)
            }
        }
        return candidates
    }

    private fun resolveLauncherActivity(
        context: Context,
        req: GuestLaunchRequest,
        pkgInfo: PackageInfo?,
        axmlLauncher: String?,
        axmlFirst: String?
    ): String? {
        if (!axmlLauncher.isNullOrBlank()) return axmlLauncher

        if (req.sourceType == ImportSource.INSTALLED_APP) {
            val intent = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(req.packageName)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.queryIntentActivities(intent, 0)
            }
            val match = resolved.firstOrNull()?.activityInfo
            if (match != null) {
                return match.targetActivity ?: match.name
            }
        }

        if (!axmlFirst.isNullOrBlank()) return axmlFirst
        return pkgInfo?.activities?.firstOrNull()?.name
    }

    @Suppress("DEPRECATION")
    private fun loadGuestPackageInfo(context: Context, req: GuestLaunchRequest, apkPath: String): PackageInfo? {
        val signingFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val flags = PackageManager.GET_ACTIVITIES or
            PackageManager.GET_SERVICES or
            PackageManager.GET_PROVIDERS or
            PackageManager.GET_RECEIVERS or
            PackageManager.GET_PERMISSIONS or
            PackageManager.GET_META_DATA or
            PackageManager.GET_CONFIGURATIONS or
            PackageManager.GET_SHARED_LIBRARY_FILES or
            PackageManager.MATCH_DISABLED_COMPONENTS or
            signingFlag

        val result = if (req.sourceType == ImportSource.INSTALLED_APP) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.packageManager.getPackageInfo(
                        req.packageName,
                        PackageManager.PackageInfoFlags.of(flags.toLong())
                    )
                } else {
                    context.packageManager.getPackageInfo(req.packageName, flags)
                }
            }.getOrNull()
        } else {
            null
        } ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageArchiveInfo(
                apkPath,
                PackageManager.PackageInfoFlags.of(flags.toLong())
            )
        } else {
            context.packageManager.getPackageArchiveInfo(apkPath, flags)
        }

        if (result != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && result.signatures == null) {
            runCatching {
                result.signatures = result.signingInfo?.apkContentsSigners
            }
        }
        return result
    }

    @SuppressLint("DiscouragedPrivateApi")
    private fun buildGuestResources(
        context: Context,
        appAndSplitPaths: List<String>,
        sharedLibPaths: List<String>,
        guestClassLoader: ClassLoader
    ): Resources {
        // Primary: create a dedicated isolated AssetManager containing ONLY the guest APK(s) + shared libs
        // so guest 0x7f resource IDs & assets/ never collide with VortexSpace's host resources.
        val isolatedResources = runCatching {
            val am = AssetManager::class.java.getDeclaredConstructor().newInstance()
            val addAssetPath = AssetManager::class.java.getDeclaredMethod("addAssetPath", String::class.java)
                .apply { isAccessible = true }
            val addSharedLib = runCatching {
                AssetManager::class.java.getDeclaredMethod("addAssetPathAsSharedLibrary", String::class.java)
                    .apply { isAccessible = true }
            }.getOrNull()
            var addedCookies = 0
            for (path in appAndSplitPaths) {
                val file = File(path)
                if (file.exists() && file.canRead()) {
                    val cookie = (addAssetPath.invoke(am, file.absolutePath) as? Int) ?: 0
                    if (cookie != 0) addedCookies++
                }
            }
            for (libPath in sharedLibPaths) {
                val file = File(libPath)
                if (file.exists() && file.canRead()) {
                    var cookie = (addSharedLib?.invoke(am, file.absolutePath) as? Int) ?: 0
                    if (cookie == 0) {
                        cookie = (addAssetPath.invoke(am, file.absolutePath) as? Int) ?: 0
                    }
                    if (cookie != 0) addedCookies++
                }
            }
            if (addedCookies == 0) error("AssetManager.addAssetPath returned cookie 0")
            @Suppress("DEPRECATION")
            Resources(am, context.resources.displayMetrics, context.resources.configuration).also {
                attachClassLoaderToResources(it, guestClassLoader)
            }
        }.onFailure { err ->
            Log.w(TAG, "Isolated AssetManager failed, trying ResourcesLoader fallback: ${err.message}")
        }.getOrNull()

        if (isolatedResources != null) return isolatedResources

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val resConfigCtx = context.createConfigurationContext(context.resources.configuration)
            val loader = ResourcesLoader()
            var loadedAny = false
            for (path in (appAndSplitPaths + sharedLibPaths).distinct()) {
                val file = File(path)
                if (file.exists() && file.canRead()) {
                    runCatching {
                        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                        val provider = ResourcesProvider.loadFromApk(pfd)
                        loader.addProvider(provider)
                        loadedAny = true
                    }.onFailure { err ->
                        Log.w(TAG, "ResourcesProvider failed for $path: ${err.message}")
                    }
                }
            }
            if (loadedAny) {
                resConfigCtx.resources.addLoaders(loader)
                attachClassLoaderToResources(resConfigCtx.resources, guestClassLoader)
                return resConfigCtx.resources
            }
        }

        return context.resources
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    internal fun attachClassLoaderToResources(res: Resources, classLoader: ClassLoader) {
        runCatching {
            findFieldInHierarchyGlobal(Resources::class.java, "mClassLoader")?.let { f ->
                f.isAccessible = true
                f.set(res, classLoader)
            }
            findFieldInHierarchyGlobal(Resources::class.java, "mDrawableInflater")?.let { f ->
                f.isAccessible = true
                f.set(res, null)
            }
            val implField = findFieldInHierarchyGlobal(Resources::class.java, "mResourcesImpl")
            if (implField != null) {
                implField.isAccessible = true
                val impl = implField.get(res)
                if (impl != null) {
                    findFieldInHierarchyGlobal(impl.javaClass, "mClassLoader")?.let { f ->
                        f.isAccessible = true
                        f.set(impl, classLoader)
                    }
                    findFieldInHierarchyGlobal(impl.javaClass, "mDrawableInflater")?.let { f ->
                        f.isAccessible = true
                        f.set(impl, null)
                    }
                }
            }
        }
    }

    @SuppressLint("PrivateApi")
    private fun installPackageManagerHook(context: Context, hostPkg: String, guestPkg: String) {
        runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val currentThreadMethod = activityThreadClass.getDeclaredMethod("currentActivityThread")
                .apply { isAccessible = true }
            val activityThread = currentThreadMethod.invoke(null) ?: return

            val sPmField = activityThreadClass.getDeclaredField("sPackageManager")
                .apply { isAccessible = true }
            val getPmMethod = activityThreadClass.getDeclaredMethod("getPackageManager")
                .apply { isAccessible = true }
            val origPm = getPmMethod.invoke(activityThread) ?: sPmField.get(null) ?: return
            val iPmInterface = Class.forName("android.content.pm.IPackageManager")

            if (!Proxy.isProxyClass(origPm.javaClass)) {
                val pmProxy = Proxy.newProxyInstance(
                    iPmInterface.classLoader,
                    arrayOf(iPmInterface)
                ) { _, method, args ->
                    val runtime = activeRuntime
                    val currentGuestPkg = runtime?.request?.packageName ?: guestPkg
                    val intercepted = if (runtime != null) {
                        interceptIPackageManagerCall(method.name, args, runtime, hostPkg)
                    } else {
                        INTERCEPT_NOT_HANDLED
                    }
                    if (intercepted !== INTERCEPT_NOT_HANDLED) {
                        return@newProxyInstance intercepted
                    }
                    val forwardedArgs = rewriteGuestPkgArgForHostFallback(method.name, args, currentGuestPkg, hostPkg)
                    try {
                        method.invoke(origPm, *(forwardedArgs ?: emptyArray()))
                    } catch (ite: java.lang.reflect.InvocationTargetException) {
                        throw ite.targetException ?: ite
                    }
                }
                sPmField.set(null, pmProxy)
                // Also patch the ApplicationPackageManager instance cached in context.packageManager
                val pmInstance = context.packageManager
                findFieldInHierarchyGlobal(pmInstance.javaClass, "mPM")?.let { f ->
                    f.isAccessible = true
                    f.set(pmInstance, pmProxy)
                }
            }
        }.onFailure { err ->
            Log.w(TAG, "IPackageManager hook skipped: ${err.message}")
        }
    }

    private val INTERCEPT_NOT_HANDLED = Any()

    private fun extractPackageNameArg(arg: Any?): String? {
        return when (arg) {
            is String -> arg
            null -> null
            else -> runCatching {
                arg.javaClass.getMethod("getPackageName").invoke(arg) as? String
            }.getOrNull()
        }
    }

    private fun interceptIPackageManagerCall(
        methodName: String,
        args: Array<Any?>?,
        runtime: PreparedGuestRuntime,
        hostPkg: String
    ): Any? {
        val guestPkg = runtime.request.packageName
        val safeArgs = args ?: return INTERCEPT_NOT_HANDLED
        when (methodName) {
            "getPackageInfo", "getPackageInfoVersioned" -> {
                val queriedPkg = extractPackageNameArg(safeArgs.firstOrNull())
                if (queriedPkg == guestPkg) {
                    return runtime.guestPackageInfo ?: buildMinimalPackageInfo(runtime)
                }
            }
            "getApplicationInfo" -> {
                if (safeArgs.firstOrNull() == guestPkg) {
                    return runtime.guestAppInfo
                }
            }
            "getActivityInfo" -> {
                val comp = safeArgs.firstOrNull() as? ComponentName
                if (comp != null && comp.packageName == guestPkg) {
                    return runtime.activityInfoMap[comp.className]
                        ?: if (runtime.guestPackageInfo == null && comp.className == runtime.launcherActivityClass) {
                            ActivityInfo().apply {
                                packageName = guestPkg
                                name = comp.className
                                applicationInfo = runtime.guestAppInfo
                            }
                        } else {
                            null
                        }
                }
            }
            "getProviderInfo" -> {
                val comp = safeArgs.firstOrNull() as? ComponentName
                if (comp != null && comp.packageName == guestPkg) {
                    return runtime.guestPackageInfo?.providers?.firstOrNull { it.name == comp.className }
                }
            }
            "getServiceInfo" -> {
                val comp = safeArgs.firstOrNull() as? ComponentName
                if (comp != null && comp.packageName == guestPkg) {
                    return runtime.guestPackageInfo?.services?.firstOrNull { it.name == comp.className }
                }
            }
            "getReceiverInfo" -> {
                val comp = safeArgs.firstOrNull() as? ComponentName
                if (comp != null && comp.packageName == guestPkg) {
                    return runtime.guestPackageInfo?.receivers?.firstOrNull { it.name == comp.className }
                }
            }
            "getInstallerPackageName" -> {
                if (safeArgs.firstOrNull() == guestPkg) {
                    return "com.android.vending"
                }
            }
            "getPackageUid", "getPackageUidWithUserId" -> {
                if (safeArgs.firstOrNull() == guestPkg) {
                    return Process.myUid()
                }
            }
            "getApplicationEnabledSetting", "getComponentEnabledSetting" -> {
                val first = safeArgs.firstOrNull()
                if (first == guestPkg || (first is ComponentName && first.packageName == guestPkg)) {
                    return PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                }
            }
            "resolveIntent" -> {
                val intent = safeArgs.firstOrNull() as? Intent
                val comp = intent?.component
                if (intent != null && (intent.`package` == guestPkg || comp?.packageName == guestPkg)) {
                    val targetCls = comp?.className ?: runtime.launcherActivityClass
                    if (targetCls != null) {
                        val actInfo = runtime.activityInfoMap[targetCls] ?: ActivityInfo().apply {
                            packageName = guestPkg
                            name = targetCls
                            applicationInfo = runtime.guestAppInfo
                        }
                        return ResolveInfo().apply {
                            activityInfo = actInfo
                            resolvePackageName = guestPkg
                        }
                    }
                }
            }
        }
        return INTERCEPT_NOT_HANDLED
    }

    private fun rewriteGuestPkgArgForHostFallback(
        methodName: String,
        args: Array<Any?>?,
        guestPkg: String,
        hostPkg: String
    ): Array<Any?>? {
        if (args == null) return null
        if (methodName == "checkPermission" || methodName == "getInstallSourceInfo") {
            val copy = args.clone()
            for (i in copy.indices) {
                if (copy[i] == guestPkg) copy[i] = hostPkg
            }
            return copy
        }
        return args
    }

    private fun buildMinimalPackageInfo(runtime: PreparedGuestRuntime): PackageInfo {
        return PackageInfo().apply {
            packageName = runtime.request.packageName
            versionName = "1.0"
            applicationInfo = runtime.guestAppInfo
            activities = runtime.activityInfoMap.values.toTypedArray()
        }
    }

    @SuppressLint("PrivateApi")
    private fun installVirtualInstrumentation(): Boolean {
        return runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val currentThreadMethod = activityThreadClass.getDeclaredMethod("currentActivityThread")
                .apply { isAccessible = true }
            val activityThread = currentThreadMethod.invoke(null) ?: return false

            val instrField = activityThreadClass.getDeclaredField("mInstrumentation")
                .apply { isAccessible = true }
            val current = instrField.get(activityThread) as? Instrumentation ?: return false

            if (current !is VirtualInstrumentation) {
                val wrapper = VirtualInstrumentation(current)
                copyInstrumentationFields(current, wrapper)
                instrField.set(activityThread, wrapper)
            }
            true
        }.onFailure { err ->
            Log.e(TAG, "Failed to hook ActivityThread.mInstrumentation: ${err.message}", err)
        }.getOrDefault(false)
    }

    private fun copyInstrumentationFields(source: Instrumentation, target: Instrumentation) {
        for (fieldName in listOf("mThread", "mMessageQueue", "mInstrContext", "mAppContext", "mComponent", "mUiAutomationConnection")) {
            runCatching {
                val f = Instrumentation::class.java.getDeclaredField(fieldName).apply { isAccessible = true }
                f.set(target, f.get(source))
            }
        }
    }

    @SuppressLint("PrivateApi")
    private fun installActivityStartProxy(hostPkg: String, guestPkg: String) {
        runCatching {
            val atmClass = Class.forName("android.app.ActivityTaskManager")
            val singletonField = atmClass.getDeclaredField("IActivityTaskManagerSingleton")
                .apply { isAccessible = true }
            val singleton = singletonField.get(null) ?: return@runCatching
            wrapSingletonBinderProxy(singleton, Class.forName("android.app.IActivityTaskManager"), hostPkg, guestPkg)
        }
        runCatching {
            val amClass = Class.forName("android.app.ActivityManager")
            val singletonField = amClass.getDeclaredField("IActivityManagerSingleton")
                .apply { isAccessible = true }
            val singleton = singletonField.get(null) ?: return@runCatching
            wrapSingletonBinderProxy(singleton, Class.forName("android.app.IActivityManager"), hostPkg, guestPkg)
        }
        runCatching {
            val nmClass = Class.forName("android.app.NotificationManager")
            val getService = nmClass.getDeclaredMethod("getService").apply { isAccessible = true }
            val origNm = getService.invoke(null) ?: return@runCatching
            val iNmInterface = Class.forName("android.app.INotificationManager")
            if (!Proxy.isProxyClass(origNm.javaClass)) {
                val nmProxy = Proxy.newProxyInstance(
                    iNmInterface.classLoader,
                    arrayOf(iNmInterface)
                ) { _, method, args ->
                    val currentGuestPkg = activeRuntime?.request?.packageName ?: guestPkg
                    rewriteGuestArgsInPlace(args, currentGuestPkg, hostPkg)
                    try {
                        method.invoke(origNm, *(args ?: emptyArray()))
                    } catch (ite: java.lang.reflect.InvocationTargetException) {
                        throw ite.targetException ?: ite
                    }
                }
                findFieldInHierarchyGlobal(nmClass, "sService")?.let { f ->
                    f.isAccessible = true
                    f.set(null, nmProxy)
                }
            }
        }.onFailure { err ->
            Log.w(TAG, "INotificationManager hook skipped: ${err.message}")
        }
    }

    @Volatile
    private var crashGuardInstalled = false

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun installJavaCrashGuard(crashFile: File, pkgName: String) {
        if (crashGuardInstalled) return
        crashGuardInstalled = true

        val handleGuard: (Thread, Throwable, Thread.UncaughtExceptionHandler?) -> Unit = { thread, throwable, next ->
            val root = generateSequence(throwable) { it.cause }.lastOrNull() ?: throwable
            val trace = runCatching { throwable.stackTraceToString() }
                .getOrDefault("${throwable.javaClass.name}: ${throwable.message}")
            val isMainThread = thread == android.os.Looper.getMainLooper().thread
            val isFatalVmError = throwable is OutOfMemoryError || throwable is StackOverflowError
            val summary = "root=${root.javaClass.name}: ${root.message}"
            if (!isMainThread && !isFatalVmError) {
                Log.w(TAG, "Suppressed worker exception in :guest_p0 '${thread.name}' ($pkgName) [$summary]\n$trace")
            } else {
                Log.e(TAG, "Uncaught exception in :guest_p0 thread '${thread.name}' ($pkgName) [$summary]:\n$trace")
                runCatching {
                    crashFile.parentFile?.mkdirs()
                    crashFile.writeText("Java crash on thread '${thread.name}' ($pkgName) [$summary]:\n$trace")
                }
                next?.uncaughtException(thread, throwable)
            }
        }

        // Wrap ART's hidden uncaughtExceptionPreHandler (RuntimeInit.LoggingHandler) so non-fatal
        // guest worker errors don't emit misleading `E/AndroidRuntime: FATAL EXCEPTION` spam
        runCatching {
            val getPre = Thread::class.java.getDeclaredMethod("getUncaughtExceptionPreHandler")
                .apply { isAccessible = true }
            val setPre = Thread::class.java.getDeclaredMethod(
                "setUncaughtExceptionPreHandler",
                Thread.UncaughtExceptionHandler::class.java
            ).apply { isAccessible = true }
            val origPre = getPre.invoke(null) as? Thread.UncaughtExceptionHandler
            setPre.invoke(null, Thread.UncaughtExceptionHandler { thread, throwable ->
                val isMainThread = thread == android.os.Looper.getMainLooper().thread
                val isFatalVmError = throwable is OutOfMemoryError || throwable is StackOverflowError
                if (isMainThread || isFatalVmError) {
                    origPre?.uncaughtException(thread, throwable)
                }
            })
        }

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            handleGuard(thread, throwable, previous)
        }
    }

    private fun rewriteGuestArgsInPlace(args: Array<Any?>?, currentGuestPkg: String, hostPkg: String) {
        if (args == null) return
        for (i in args.indices) {
            val arg = args[i]
            if (arg == currentGuestPkg) {
                args[i] = hostPkg
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && arg is android.content.AttributionSource) {
                args[i] = rewriteAttributionSource(arg, currentGuestPkg, hostPkg)
            }
        }
    }

    @SuppressLint("NewApi")
    private fun rewriteAttributionSource(
        src: android.content.AttributionSource,
        currentGuestPkg: String,
        hostPkg: String
    ): android.content.AttributionSource {
        val nextFixed = src.next?.let { rewriteAttributionSource(it, currentGuestPkg, hostPkg) }
        if (src.packageName != currentGuestPkg && nextFixed === src.next) {
            return src
        }
        val targetPkg = if (src.packageName == currentGuestPkg) hostPkg else src.packageName
        return runCatching {
            android.content.AttributionSource.Builder(Process.myUid())
                .setPackageName(targetPkg)
                .setAttributionTag(src.attributionTag)
                .apply {
                    if (nextFixed != null) setNext(nextFixed)
                }
                .build()
        }.getOrDefault(src)
    }

    @SuppressLint("PrivateApi")
    private fun safeDefaultReturnForMethod(method: Method): Any? {
        val ret = method.returnType
        return when {
            ret == java.lang.Boolean.TYPE -> false
            ret == java.lang.Integer.TYPE -> 0
            ret == java.lang.Long.TYPE -> 0L
            ret == java.lang.Float.TYPE -> 0f
            ret == java.lang.Double.TYPE -> 0.0
            ret == List::class.java -> emptyList<Any>()
            ret == android.os.LocaleList::class.java -> android.os.LocaleList.getEmptyLocaleList()
            ret.name == "android.content.pm.ParceledListSlice" -> runCatching {
                Class.forName("android.content.pm.ParceledListSlice")
                    .getDeclaredMethod("emptyList")
                    .apply { isAccessible = true }
                    .invoke(null)
            }.getOrElse {
                runCatching {
                    Class.forName("android.content.pm.ParceledListSlice")
                        .getDeclaredConstructor(List::class.java)
                        .apply { isAccessible = true }
                        .newInstance(emptyList<Any>())
                }.getOrNull()
            }
            else -> null
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun installSystemServiceBinderHooks(context: Context, hostPkg: String, guestPkg: String) {
        val specs = listOf(
            Triple("appops", "com.android.internal.app.IAppOpsService\$Stub", "com.android.internal.app.IAppOpsService"),
            Triple("locale", "android.app.ILocaleManager\$Stub", "android.app.ILocaleManager"),
            Triple("grammatical_inflection", "android.app.IGrammaticalInflectionManager\$Stub", "android.app.IGrammaticalInflectionManager"),
            Triple("jobscheduler", "android.app.job.IJobScheduler\$Stub", "android.app.job.IJobScheduler"),
            Triple("shortcut", "android.content.pm.IShortcutService\$Stub", "android.content.pm.IShortcutService"),
            Triple("alarm", "android.app.IAlarmManager\$Stub", "android.app.IAlarmManager"),
            Triple("usagestats", "android.app.usage.IUsageStatsManager\$Stub", "android.app.usage.IUsageStatsManager"),
            Triple("connectivity", "android.net.IConnectivityManager\$Stub", "android.net.IConnectivityManager"),
            Triple("notification", "android.app.INotificationManager\$Stub", "android.app.INotificationManager"),
            Triple("power", "android.os.IPowerManager\$Stub", "android.os.IPowerManager"),
            Triple("clipboard", "android.content.IClipboard\$Stub", "android.content.IClipboard"),
            Triple("account", "android.accounts.IAccountManager\$Stub", "android.accounts.IAccountManager"),
            Triple("media_session", "android.media.session.ISessionManager\$Stub", "android.media.session.ISessionManager"),
            Triple("media_router", "android.media.IMediaRouterService\$Stub", "android.media.IMediaRouterService"),
            Triple("audio", "android.media.IAudioService\$Stub", "android.media.IAudioService"),
            Triple("wifi", "android.net.wifi.IWifiManager\$Stub", "android.net.wifi.IWifiManager"),
            Triple("autofill", "android.view.autofill.IAutoFillManager\$Stub", "android.view.autofill.IAutoFillManager"),
            Triple("game", "android.app.IGameManagerService\$Stub", "android.app.IGameManagerService"),
            Triple("vibrator_manager", "android.os.IVibratorManagerService\$Stub", "android.os.IVibratorManagerService"),
            Triple("crossprofileapps", "android.content.pm.ICrossProfileApps\$Stub", "android.content.pm.ICrossProfileApps"),
            Triple("permissionmgr", "android.permission.IPermissionManager\$Stub", "android.permission.IPermissionManager"),
            Triple("search", "android.app.ISearchManager\$Stub", "android.app.ISearchManager"),
            Triple("role", "android.app.role.IRoleManager\$Stub", "android.app.role.IRoleManager")
        )
        val softSuppressServices = setOf(
            "locale", "grammatical_inflection", "jobscheduler", "shortcut",
            "alarm", "usagestats", "autofill", "notification", "game", "crossprofileapps"
        )
        runCatching {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getDeclaredMethod("getService", String::class.java).apply { isAccessible = true }
            val sCacheField = smClass.getDeclaredField("sCache").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val sCache = sCacheField.get(null) as? MutableMap<String, android.os.IBinder> ?: return

            for ((serviceName, stubName, ifaceName) in specs) {
                runCatching {
                    val origBinder = getService.invoke(null, serviceName) as? android.os.IBinder ?: return@runCatching
                    if (Proxy.isProxyClass(origBinder.javaClass)) return@runCatching

                    val stubClass = Class.forName(stubName)
                    val ifaceClass = Class.forName(ifaceName)
                    val asInterface = stubClass.getDeclaredMethod("asInterface", android.os.IBinder::class.java)
                        .apply { isAccessible = true }
                    val origIface = asInterface.invoke(null, origBinder) ?: return@runCatching

                    val ifaceProxy = Proxy.newProxyInstance(
                        ifaceClass.classLoader,
                        arrayOf(ifaceClass, android.os.IInterface::class.java)
                    ) { _, method, args ->
                        if (method.name == "asBinder") return@newProxyInstance origBinder
                        val currentGuestPkg = activeRuntime?.request?.packageName ?: guestPkg
                        rewriteGuestArgsInPlace(args, currentGuestPkg, hostPkg)
                        try {
                            method.invoke(origIface, *(args ?: emptyArray()))
                        } catch (ite: java.lang.reflect.InvocationTargetException) {
                            val target = ite.targetException ?: ite
                            if (serviceName in softSuppressServices &&
                                (target is SecurityException || target is IllegalArgumentException)
                            ) {
                                Log.w(TAG, "$serviceName.${method.name} suppressed: ${target.message}")
                                return@newProxyInstance safeDefaultReturnForMethod(method)
                            }
                            throw target
                        }
                    }

                    val binderProxy = Proxy.newProxyInstance(
                        android.os.IBinder::class.java.classLoader,
                        arrayOf(android.os.IBinder::class.java)
                    ) { _, method, args ->
                        if (method.name == "queryLocalInterface") {
                            return@newProxyInstance ifaceProxy
                        }
                        try {
                            method.invoke(origBinder, *(args ?: emptyArray()))
                        } catch (ite: java.lang.reflect.InvocationTargetException) {
                            throw ite.targetException ?: ite
                        }
                    } as android.os.IBinder

                    sCache[serviceName] = binderProxy
                }
            }

            // Patch already-cached manager instances in host context
            val cachedManagerPatches = mutableListOf(
                Context.APP_OPS_SERVICE to ("appops" to "com.android.internal.app.IAppOpsService")
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cachedManagerPatches.add(
                    Context.LOCALE_SERVICE to ("locale" to "android.app.ILocaleManager")
                )
            }
            for ((ctxSvc, spec) in cachedManagerPatches) {
                val (cacheKey, ifaceDesc) = spec
                runCatching {
                    val mgr = context.getSystemService(ctxSvc)
                    if (mgr != null) {
                        val b = sCache[cacheKey]
                        val i = b?.queryLocalInterface(ifaceDesc)
                        if (i != null) {
                            findFieldInHierarchyGlobal(mgr.javaClass, "mService")?.let { f ->
                                f.isAccessible = true
                                f.set(mgr, i)
                            }
                        }
                    }
                }
            }
        }.onFailure { err ->
            Log.w(TAG, "SystemService binder hooks skipped: ${err.message}")
        }
    }

    private val CALLING_PKG_METHODS = setOf(
        "getIntentSender",
        "getIntentSenderWithFeature",
        "getIntentSenderWithSourceToken",
        "registerReceiver",
        "registerReceiverWithFeature",
        "broadcastIntent",
        "broadcastIntentWithFeature",
        "getAppTasks",
        "addAppTask",
        "getHistoricalProcessExitReasons",
        "setProcessMemoryTrimLevel",
        "setTaskDescription",
        "finishActivity",
        "moveActivityTaskToBack",
        "overridePendingTransition",
        "checkPermission",
        "checkUriPermission",
        "grantUriPermission",
        "revokeUriPermission",
        "stopService",
        "stopServiceToken",
        "startForegroundService",
        "setServiceForeground",
        "unbindService",
        "bindIsolatedService",
        "getContentProvider",
        "getContentProviderExternal"
    )

    @SuppressLint("PrivateApi")
    private fun wrapSingletonBinderProxy(
        singleton: Any,
        aidlInterface: Class<*>,
        hostPkg: String,
        guestPkg: String
    ) {
        val singletonClass = Class.forName("android.util.Singleton")
        val getMethod = singletonClass.getDeclaredMethod("get").apply { isAccessible = true }
        val origService = getMethod.invoke(singleton) ?: return
        if (Proxy.isProxyClass(origService.javaClass)) return

        val mInstanceField = singletonClass.getDeclaredField("mInstance").apply { isAccessible = true }
        val proxy = Proxy.newProxyInstance(
            aidlInterface.classLoader,
            arrayOf(aidlInterface)
        ) { _, method, args ->
            val runtime = activeRuntime
            val currentGuestPkg = runtime?.request?.packageName ?: guestPkg
            if (method.name.startsWith("startActivity") && args != null) {
                for (i in args.indices) {
                    val arg = args[i]
                    if (arg is Intent) {
                        val comp = arg.component
                        val isGuestTarget = comp != null && (
                            comp.packageName == currentGuestPkg ||
                                (comp.packageName == hostPkg &&
                                    comp.className != StubProxyActivityP0::class.java.name &&
                                    comp.className != GuestBootActivity::class.java.name &&
                                    comp.className != GuestSandboxActivity::class.java.name &&
                                    runtime?.activityInfoMap?.containsKey(comp.className) == true)
                            )
                        if (isGuestTarget && comp != null) {
                            val stubIntent = Intent(arg).apply {
                                setClassName(hostPkg, StubProxyActivityP0::class.java.name)
                                putExtra(EXTRA_TARGET_GUEST_ACTIVITY, comp.className)
                            }
                            args[i] = stubIntent
                        }
                    } else if (arg == currentGuestPkg) {
                        args[i] = hostPkg
                    }
                }
            } else if ((method.name == "startService" ||
                    method.name == "startForegroundService" ||
                    method.name == "stopService" ||
                    method.name == "bindService" ||
                    method.name == "bindServiceInstance") && args != null
            ) {
                for (i in args.indices) {
                    val arg = args[i]
                    if (arg is Intent && arg.component?.packageName == currentGuestPkg &&
                        arg.component?.className != StubServiceP0::class.java.name
                    ) {
                        args[i] = Intent(arg).apply {
                            setClassName(hostPkg, StubServiceP0::class.java.name)
                        }
                    } else if (arg == currentGuestPkg) {
                        args[i] = hostPkg
                    }
                }
            } else if (method.name in CALLING_PKG_METHODS && args != null) {
                val isActivitySender = method.name.startsWith("getIntentSender") &&
                    (args.firstOrNull() as? Int) == 2
                for (i in args.indices) {
                    val arg = args[i]
                    if (arg == currentGuestPkg) {
                        args[i] = hostPkg
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && arg is android.content.AttributionSource) {
                        args[i] = rewriteAttributionSource(arg, currentGuestPkg, hostPkg)
                    } else if (isActivitySender && arg is Array<*>) {
                        @Suppress("UNCHECKED_CAST")
                        val origArr = arg as? Array<Intent?>
                        if (origArr != null) {
                            val clonedArr = origArr.clone()
                            for (j in clonedArr.indices) {
                                val nested = clonedArr[j]
                                val comp = nested?.component
                                if (nested != null && comp != null && comp.packageName == currentGuestPkg) {
                                    clonedArr[j] = Intent(nested).apply {
                                        setClassName(hostPkg, StubProxyActivityP0::class.java.name)
                                        putExtra(EXTRA_TARGET_GUEST_ACTIVITY, comp.className)
                                    }
                                }
                            }
                            args[i] = clonedArr
                        }
                    }
                }
            }

            val safeArgs = args ?: emptyArray()
            val result = try {
                method.invoke(origService, *safeArgs)
            } catch (ite: java.lang.reflect.InvocationTargetException) {
                val target = ite.targetException ?: ite
                if (method.name == "bindIsolatedService" &&
                    (target is SecurityException || target is IllegalArgumentException)
                ) {
                    Log.w(TAG, "bindIsolatedService fallback 0: ${target.message}")
                    return@newProxyInstance 0
                }
                if ((method.name == "getContentProvider" || method.name == "getContentProviderExternal") &&
                    target is SecurityException
                ) {
                    Log.w(TAG, "${method.name} suppressed SecurityException -> null: ${target.message}")
                    return@newProxyInstance null
                }
                if ((method.name == "broadcastIntent" || method.name == "broadcastIntentWithFeature") &&
                    target is SecurityException
                ) {
                    Log.w(TAG, "${method.name} suppressed SecurityException: ${target.message}")
                    return@newProxyInstance 0
                }
                throw target
            }

            // Wrap GMS Auth ContentProvider so GoogleAuthUtil receives empty sandboxed accounts cleanly
            if ((method.name == "getContentProvider" || method.name == "getContentProviderExternal") && result != null) {
                wrapRestrictedGmsContentProviderHolder(result, currentGuestPkg, hostPkg)
            }

            // Spoof running app process name in getRunningAppProcesses() for current PID
            if (method.name == "getRunningAppProcesses" && runtime != null && result is List<*>) {
                val myPid = Process.myPid()
                result.filterIsInstance<ActivityManager.RunningAppProcessInfo>().forEach { info ->
                    if (info.pid == myPid) {
                        info.processName = currentGuestPkg
                        info.pkgList = arrayOf(currentGuestPkg)
                    }
                }
            }
            result
        }
        mInstanceField.set(singleton, proxy)
    }

    @SuppressLint("PrivateApi")
    private fun wrapRestrictedGmsContentProviderHolder(holder: Any, guestPkg: String, hostPkg: String) {
        runCatching {
            val infoField = findFieldInHierarchyGlobal(holder.javaClass, "info") ?: return
            infoField.isAccessible = true
            val info = infoField.get(holder) as? android.content.pm.ProviderInfo ?: return
            val auth = info.authority ?: return
            if (!auth.startsWith("com.google.android.gms.auth")) return

            val providerField = findFieldInHierarchyGlobal(holder.javaClass, "provider") ?: return
            providerField.isAccessible = true
            val origProvider = providerField.get(holder) ?: return
            if (Proxy.isProxyClass(origProvider.javaClass)) return

            val iCpClass = Class.forName("android.content.IContentProvider")
            val wrappedProvider = Proxy.newProxyInstance(
                iCpClass.classLoader,
                arrayOf(iCpClass)
            ) { _, method, args ->
                rewriteGuestArgsInPlace(args, activeRuntime?.request?.packageName ?: guestPkg, hostPkg)
                try {
                    method.invoke(origProvider, *(args ?: emptyArray()))
                } catch (ite: java.lang.reflect.InvocationTargetException) {
                    val target = ite.targetException ?: ite
                    if (target is SecurityException &&
                        (target.message?.contains("GoogleCertificatesRslt") == true ||
                            target.message?.contains("not allowed") == true)
                    ) {
                        if (method.name == "call" && method.returnType == Bundle::class.java) {
                            val hasAccountArg = args?.any {
                                it is String && it.contains("account", ignoreCase = true)
                            } == true
                            return@newProxyInstance Bundle().apply {
                                if (hasAccountArg) {
                                    putParcelableArray("accounts", emptyArray<android.accounts.Account>())
                                }
                            }
                        }
                    }
                    throw target
                }
            }
            providerField.set(holder, wrappedProvider)
        }
    }

    @SuppressLint("PrivateApi")
    private fun captureHostProcessIdentity(hostPkg: String) {
        if (hostPackageNameCaptured != null) return
        hostPackageNameCaptured = hostPkg
        runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val activityThread = activityThreadClass.getDeclaredMethod("currentActivityThread")
                .apply { isAccessible = true }
                .invoke(null) ?: return
            findFieldInHierarchyGlobal(activityThreadClass, "mInitialApplication")?.let { f ->
                f.isAccessible = true
                hostInitialApplicationCaptured = f.get(activityThread) as? Application
            }
            findFieldInHierarchyGlobal(activityThreadClass, "mBoundApplication")?.let { f ->
                f.isAccessible = true
                val boundApp = f.get(activityThread)
                if (boundApp != null) {
                    findFieldInHierarchyGlobal(boundApp.javaClass, "processName")?.let { pf ->
                        pf.isAccessible = true
                        hostProcessNameCaptured = pf.get(boundApp) as? String
                    }
                }
            }
        }
    }

    @SuppressLint("PrivateApi")
    private fun applyGuestProcessIdentity(guestProcessName: String, guestApp: Application?) {
        runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val activityThread = activityThreadClass.getDeclaredMethod("currentActivityThread")
                .apply { isAccessible = true }
                .invoke(null) ?: return
            if (guestApp != null) {
                findFieldInHierarchyGlobal(activityThreadClass, "mInitialApplication")?.let { f ->
                    f.isAccessible = true
                    f.set(activityThread, guestApp)
                }
            }
            findFieldInHierarchyGlobal(activityThreadClass, "mBoundApplication")?.let { f ->
                f.isAccessible = true
                val boundApp = f.get(activityThread) ?: return
                findFieldInHierarchyGlobal(boundApp.javaClass, "processName")?.let { pf ->
                    pf.isAccessible = true
                    pf.set(boundApp, guestProcessName)
                }
            }
        }
    }

    @SuppressLint("PrivateApi")
    internal fun restoreHostProcessIdentity() {
        runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val activityThread = activityThreadClass.getDeclaredMethod("currentActivityThread")
                .apply { isAccessible = true }
                .invoke(null) ?: return
            hostInitialApplicationCaptured?.let { hostApp ->
                findFieldInHierarchyGlobal(activityThreadClass, "mInitialApplication")?.let { f ->
                    f.isAccessible = true
                    f.set(activityThread, hostApp)
                }
            }
            hostProcessNameCaptured?.let { hostProc ->
                findFieldInHierarchyGlobal(activityThreadClass, "mBoundApplication")?.let { f ->
                    f.isAccessible = true
                    val boundApp = f.get(activityThread) ?: return
                    findFieldInHierarchyGlobal(boundApp.javaClass, "processName")?.let { pf ->
                        pf.isAccessible = true
                        pf.set(boundApp, hostProc)
                    }
                }
            }
        }
    }

    @SuppressLint("PrivateApi")
    private fun removePackageFromActivityThread(packageName: String) {
        runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val activityThread = activityThreadClass.getDeclaredMethod("currentActivityThread")
                .apply { isAccessible = true }
                .invoke(null) ?: return
            @Suppress("UNCHECKED_CAST")
            (findFieldInHierarchyGlobal(activityThreadClass, "mPackages")?.apply { isAccessible = true }
                ?.get(activityThread) as? MutableMap<String, Any?>)?.remove(packageName)
            @Suppress("UNCHECKED_CAST")
            (findFieldInHierarchyGlobal(activityThreadClass, "mResourcePackages")?.apply { isAccessible = true }
                ?.get(activityThread) as? MutableMap<String, Any?>)?.remove(packageName)
        }
    }

    @SuppressLint("PrivateApi")
    private fun registerGuestLoadedApk(runtime: PreparedGuestRuntime, guestApp: Application): Any? {
        return runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val activityThread = activityThreadClass.getDeclaredMethod("currentActivityThread")
                .apply { isAccessible = true }
                .invoke(null) ?: return null

            val compatClass = Class.forName("android.content.res.CompatibilityInfo")
            val defaultCompat = compatClass.getDeclaredField("DEFAULT_COMPATIBILITY_INFO")
                .apply { isAccessible = true }
                .get(null)

            val getPkgInfoNoCheck = activityThreadClass.getDeclaredMethod(
                "getPackageInfoNoCheck",
                ApplicationInfo::class.java,
                compatClass
            ).apply { isAccessible = true }
            val loadedApk = getPkgInfoNoCheck.invoke(activityThread, runtime.guestAppInfo, defaultCompat)
                ?: return null

            patchLoadedApkFields(loadedApk, runtime, guestApp)
            pinLoadedApkInActivityThread(activityThreadClass, activityThread, runtime.request.packageName, loadedApk)

            // Attach LoadedApk reference on the Application object as well
            findFieldInHierarchyGlobal(Application::class.java, "mLoadedApk")?.let { f ->
                f.isAccessible = true
                f.set(guestApp, loadedApk)
            }
            loadedApk
        }.onFailure { err ->
            Log.e(TAG, "registerGuestLoadedApk failed: ${err.message}", err)
        }.getOrNull()
    }

    private fun patchLoadedApkFields(loadedApk: Any, runtime: PreparedGuestRuntime, guestApp: Application?) {
        val loadedApkClass = loadedApk.javaClass
        findFieldInHierarchyGlobal(loadedApkClass, "mClassLoader")?.let { f ->
            f.isAccessible = true
            f.set(loadedApk, runtime.guestClassLoader)
        }
        findFieldInHierarchyGlobal(loadedApkClass, "mDefaultClassLoader")?.let { f ->
            f.isAccessible = true
            f.set(loadedApk, runtime.guestClassLoader)
        }
        findFieldInHierarchyGlobal(loadedApkClass, "mBaseClassLoader")?.let { f ->
            f.isAccessible = true
            f.set(loadedApk, runtime.guestClassLoader)
        }
        findFieldInHierarchyGlobal(loadedApkClass, "mIncludeCode")?.let { f ->
            f.isAccessible = true
            f.setBoolean(loadedApk, true)
        }
        findFieldInHierarchyGlobal(loadedApkClass, "mRegisterPackage")?.let { f ->
            f.isAccessible = true
            f.setBoolean(loadedApk, true)
        }
        findFieldInHierarchyGlobal(loadedApkClass, "mResources")?.let { f ->
            f.isAccessible = true
            f.set(loadedApk, runtime.guestResources)
        }
        if (guestApp != null) {
            findFieldInHierarchyGlobal(loadedApkClass, "mApplication")?.let { f ->
                f.isAccessible = true
                f.set(loadedApk, guestApp)
            }
        }
        findFieldInHierarchyGlobal(loadedApkClass, "mApplicationInfo")?.let { f ->
            f.isAccessible = true
            f.set(loadedApk, runtime.guestAppInfo)
        }
        if (runtime.guestAppComponentFactory != null) {
            findFieldInHierarchyGlobal(loadedApkClass, "mAppComponentFactory")?.let { f ->
                f.isAccessible = true
                f.set(loadedApk, runtime.guestAppComponentFactory)
            }
        }
    }

    @SuppressLint("PrivateApi")
    private fun pinLoadedApkInActivityThread(
        activityThreadClass: Class<*>,
        activityThread: Any,
        packageName: String,
        loadedApk: Any
    ) {
        @Suppress("UNCHECKED_CAST")
        val mPackages = findFieldInHierarchyGlobal(activityThreadClass, "mPackages")?.let { f ->
            f.isAccessible = true
            f.get(activityThread) as? MutableMap<String, java.lang.ref.WeakReference<Any>>
        }
        mPackages?.put(packageName, java.lang.ref.WeakReference(loadedApk))

        @Suppress("UNCHECKED_CAST")
        val mResPackages = findFieldInHierarchyGlobal(activityThreadClass, "mResourcePackages")?.let { f ->
            f.isAccessible = true
            f.get(activityThread) as? MutableMap<String, java.lang.ref.WeakReference<Any>>
        }
        mResPackages?.put(packageName, java.lang.ref.WeakReference(loadedApk))
    }

    @SuppressLint("PrivateApi")
    internal fun ensureGuestLoadedApkPinned(runtime: PreparedGuestRuntime) {
        val loadedApk = runtime.guestLoadedApk ?: activeGuestLoadedApk ?: return
        runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val activityThread = activityThreadClass.getDeclaredMethod("currentActivityThread")
                .apply { isAccessible = true }
                .invoke(null) ?: return
            patchLoadedApkFields(loadedApk, runtime, runtime.guestApplication)
            pinLoadedApkInActivityThread(activityThreadClass, activityThread, runtime.request.packageName, loadedApk)
        }
    }

    @SuppressLint("PrivateApi")
    private fun installActivityThreadHandlerHook() {
        runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val activityThread = activityThreadClass.getDeclaredMethod("currentActivityThread")
                .apply { isAccessible = true }
                .invoke(null) ?: return
            val mH = findFieldInHierarchyGlobal(activityThreadClass, "mH")?.let { f ->
                f.isAccessible = true
                f.get(activityThread) as? Handler
            } ?: return
            val mCallbackField = Handler::class.java.getDeclaredField("mCallback").apply { isAccessible = true }
            val existing = mCallbackField.get(mH) as? Handler.Callback
            if (existing is GuestLaunchHandlerCallback) return
            mCallbackField.set(mH, GuestLaunchHandlerCallback(existing))
        }
    }

    private class GuestLaunchHandlerCallback(
        private val delegate: Handler.Callback?
    ) : Handler.Callback {
        override fun handleMessage(msg: Message): Boolean {
            if (msg.what == 159 && msg.obj != null) {
                patchClientTransactionIfNeeded(msg.obj)
            } else if (msg.what == 100 && msg.obj != null) {
                patchActivityClientRecord(msg.obj)
            }
            return delegate?.handleMessage(msg) ?: false
        }

        private fun patchClientTransactionIfNeeded(tx: Any) {
            val items = runCatching {
                val txClass = tx.javaClass
                val m = runCatching { txClass.getMethod("getTransactionItems") }.getOrNull()
                    ?: runCatching { txClass.getMethod("getCallbacks") }.getOrNull()
                m?.invoke(tx) as? List<*>
            }.getOrNull() ?: return

            for (item in items) {
                if (item != null && item.javaClass.name.endsWith("LaunchActivityItem")) {
                    patchLaunchItem(item)
                }
            }
        }

        private fun patchLaunchItem(item: Any) {
            val intentField = findFieldInHierarchyGlobal(item.javaClass, "mIntent") ?: return
            val infoField = findFieldInHierarchyGlobal(item.javaClass, "mInfo") ?: return
            intentField.isAccessible = true
            infoField.isAccessible = true
            val intent = intentField.get(item) as? Intent ?: return
            handleLaunchIntentAndInfo(intent) { updatedInfo ->
                infoField.set(item, updatedInfo)
            }
        }

        private fun patchActivityClientRecord(record: Any) {
            val intentField = findFieldInHierarchyGlobal(record.javaClass, "intent") ?: return
            val infoField = findFieldInHierarchyGlobal(record.javaClass, "activityInfo") ?: return
            intentField.isAccessible = true
            infoField.isAccessible = true
            val intent = intentField.get(record) as? Intent ?: return
            handleLaunchIntentAndInfo(intent) { updatedInfo ->
                infoField.set(record, updatedInfo)
            }
        }

        private fun handleLaunchIntentAndInfo(intent: Intent, setInfo: (ActivityInfo) -> Unit) {
            val compName = intent.component?.className
            if (compName == GuestSandboxActivity::class.java.name) {
                restoreHostProcessIdentity()
                return
            }
            val runtime = activeRuntime ?: return
            if (compName == StubProxyActivityP0::class.java.name &&
                intent.hasExtra(EXTRA_TARGET_GUEST_ACTIVITY) &&
                !intent.hasExtra(EXTRA_FALLBACK_REASON)
            ) {
                applyGuestProcessIdentity(runtime.request.packageName, runtime.guestApplication)
                ensureGuestLoadedApkPinned(runtime)
                if (runtime.guestLoadedApkReady) {
                    val targetCls = intent.getStringExtra(EXTRA_TARGET_GUEST_ACTIVITY) ?: return
                    val actInfo = runtime.activityInfoMap[targetCls] ?: ActivityInfo().apply {
                        packageName = runtime.request.packageName
                        name = targetCls
                        applicationInfo = runtime.guestAppInfo
                    }
                    setInfo(ActivityInfo(actInfo).apply {
                        packageName = runtime.request.packageName
                        applicationInfo = runtime.guestAppInfo
                    })
                }
            }
        }
    }

    fun clearSession() {
        restoreHostProcessIdentity()
        activeRuntime = null
        activeGuestApplication = null
        lastActivityLaunchError = null
    }

    private fun findMethodInHierarchy(
        startClass: Class<*>,
        methodName: String,
        vararg paramTypes: Class<*>
    ): Method? {
        var cur: Class<*>? = startClass
        while (cur != null) {
            val found = runCatching { cur.getDeclaredMethod(methodName, *paramTypes) }.getOrNull()
            if (found != null) return found
            cur = cur.superclass
        }
        return null
    }

    private fun findFieldInHierarchyGlobal(startClass: Class<*>, fieldName: String): Field? {
        var cur: Class<*>? = startClass
        while (cur != null) {
            val found = runCatching { cur.getDeclaredField(fieldName) }.getOrNull()
            if (found != null) return found
            cur = cur.superclass
        }
        return null
    }
}

/**
 * Custom Instrumentation injected into `:guest_p0` ActivityThread.
 * Swaps StubProxyActivityP0 for the real guest Activity class loaded from the APK's DexClassLoader
 * and injects GuestContextWrapper + guest Resources + guest Theme + guest ComponentName before onCreate executes.
 * Also overrides onException() and lifecycle callbacks so guest runtime errors never crash `:guest_p0`.
 */
class VirtualInstrumentation(
    private val base: Instrumentation
) : Instrumentation() {

    private val failedActivities: MutableSet<Activity> = java.util.Collections.synchronizedSet(
        java.util.Collections.newSetFromMap(java.util.WeakHashMap())
    )

    override fun newActivity(cl: ClassLoader?, className: String?, intent: Intent?): Activity {
        val targetGuestClass = intent?.getStringExtra(VirtualRuntimeEngine.EXTRA_TARGET_GUEST_ACTIVITY)
        val runtime = VirtualRuntimeEngine.activeRuntime
        val isGuestInvocation = runtime != null && (
            (className == StubProxyActivityP0::class.java.name && !targetGuestClass.isNullOrBlank()) ||
                (!className.isNullOrBlank() && className != GuestBootActivity::class.java.name &&
                    className != GuestSandboxActivity::class.java.name &&
                    className != StubProxyActivityP0::class.java.name &&
                    (!targetGuestClass.isNullOrBlank() || runtime.activityInfoMap.containsKey(className)))
            )

        if (isGuestInvocation && runtime != null) {
            val resolvedClass = when {
                className != null && className != StubProxyActivityP0::class.java.name -> className
                !targetGuestClass.isNullOrBlank() -> targetGuestClass
                else -> appendVortexTrace("VRE", "newActivity cl=$cl class=$className")
        return base.newActivity(cl, className, intent)
            }
            return runCatching {
                VirtualRuntimeEngine.instantiateActivityCompat(
                    runtime.guestClassLoader,
                    resolvedClass,
                    intent,
                    runtime.guestAppComponentFactory
                )
            }.getOrElse { err ->
                VirtualRuntimeEngine.lastActivityLaunchError =
                    "Gagal memuat Activity '$resolvedClass': ${err.javaClass.simpleName}: ${err.message}"
                intent?.putExtra(VirtualRuntimeEngine.EXTRA_FALLBACK_REASON, VirtualRuntimeEngine.lastActivityLaunchError)
                base.newActivity(cl, StubProxyActivityP0::class.java.name, intent)
            }
        }
        return base.newActivity(cl, className, intent)
    }

    override fun callActivityOnCreate(activity: Activity?, icicle: Bundle?) {
        val runtime = VirtualRuntimeEngine.activeRuntime
        if (activity != null && runtime != null && isGuestActivityInstance(activity, runtime)) {
            runCatching {
                injectGuestEnvironmentIntoActivity(activity, runtime)
                super.callActivityOnCreate(activity, icicle)
            }.onFailure { err ->
                handleGuestLifecycleFailure(activity, runtime, "onCreate", err)
            }
            return
        }
        base.callActivityOnCreate(activity, icicle)
    }

    override fun callActivityOnCreate(
        activity: Activity?,
        icicle: Bundle?,
        persistentState: android.os.PersistableBundle?
    ) {
        val runtime = VirtualRuntimeEngine.activeRuntime
        if (activity != null && runtime != null && isGuestActivityInstance(activity, runtime)) {
            runCatching {
                injectGuestEnvironmentIntoActivity(activity, runtime)
                super.callActivityOnCreate(activity, icicle, persistentState)
            }.onFailure { err ->
                handleGuestLifecycleFailure(activity, runtime, "onCreate(persistable)", err)
            }
            return
        }
        base.callActivityOnCreate(activity, icicle, persistentState)
    }

    override fun callActivityOnPostCreate(activity: Activity, savedInstanceState: Bundle?) {
        val runtime = VirtualRuntimeEngine.activeRuntime
        if (runtime != null && isGuestActivityInstance(activity, runtime)) {
            if (activity in failedActivities) {
                markActivityCalled(activity)
                return
            }
            runCatching {
                super.callActivityOnPostCreate(activity, savedInstanceState)
            }.onFailure { err ->
                handleGuestLifecycleFailure(activity, runtime, "onPostCreate", err)
            }
            return
        }
        base.callActivityOnPostCreate(activity, savedInstanceState)
    }

    override fun callActivityOnStart(activity: Activity?) {
        val runtime = VirtualRuntimeEngine.activeRuntime
        if (activity != null && runtime != null && isGuestActivityInstance(activity, runtime)) {
            if (activity in failedActivities) {
                markActivityCalled(activity)
                return
            }
            runCatching {
                super.callActivityOnStart(activity)
            }.onFailure { err ->
                handleGuestLifecycleFailure(activity, runtime, "onStart", err)
            }
            return
        }
        base.callActivityOnStart(activity)
    }

    override fun callActivityOnResume(activity: Activity?) {
        val runtime = VirtualRuntimeEngine.activeRuntime
        if (activity != null && runtime != null && isGuestActivityInstance(activity, runtime)) {
            if (activity in failedActivities) {
                markActivityCalled(activity)
                return
            }
            runCatching {
                super.callActivityOnResume(activity)
            }.onFailure { err ->
                handleGuestLifecycleFailure(activity, runtime, "onResume", err)
            }
            return
        }
        base.callActivityOnResume(activity)
    }

    override fun callActivityOnRestart(activity: Activity?) {
        val runtime = VirtualRuntimeEngine.activeRuntime
        if (activity != null && runtime != null && isGuestActivityInstance(activity, runtime)) {
            if (activity in failedActivities) {
                markActivityCalled(activity)
                return
            }
            runCatching {
                super.callActivityOnRestart(activity)
            }.onFailure { err ->
                Log.w("VirtualInstrumentation", "Suppressed guest onRestart error: ${err.message}", err)
                markActivityCalled(activity)
            }
            return
        }
        base.callActivityOnRestart(activity)
    }

    override fun callActivityOnUserLeaving(activity: Activity?) {
        val runtime = VirtualRuntimeEngine.activeRuntime
        if (activity != null && runtime != null && isGuestActivityInstance(activity, runtime)) {
            if (activity in failedActivities) {
                markActivityCalled(activity)
                return
            }
            runCatching {
                super.callActivityOnUserLeaving(activity)
            }.onFailure { err ->
                Log.w("VirtualInstrumentation", "Suppressed guest onUserLeaveHint error: ${err.message}", err)
                markActivityCalled(activity)
            }
            return
        }
        base.callActivityOnUserLeaving(activity)
    }

    override fun callActivityOnPause(activity: Activity?) {
        val runtime = VirtualRuntimeEngine.activeRuntime
        if (activity != null && runtime != null && isGuestActivityInstance(activity, runtime)) {
            if (activity in failedActivities) {
                markActivityCalled(activity)
                return
            }
            runCatching {
                super.callActivityOnPause(activity)
            }.onFailure { err ->
                Log.w("VirtualInstrumentation", "Suppressed guest onPause error: ${err.message}", err)
                markActivityCalled(activity)
            }
            return
        }
        base.callActivityOnPause(activity)
    }

    override fun callActivityOnStop(activity: Activity?) {
        val runtime = VirtualRuntimeEngine.activeRuntime
        if (activity != null && runtime != null && isGuestActivityInstance(activity, runtime)) {
            if (activity in failedActivities) {
                markActivityCalled(activity)
                return
            }
            runCatching {
                super.callActivityOnStop(activity)
            }.onFailure { err ->
                Log.w("VirtualInstrumentation", "Suppressed guest onStop error: ${err.message}", err)
                markActivityCalled(activity)
            }
            return
        }
        base.callActivityOnStop(activity)
    }

    override fun callActivityOnNewIntent(activity: Activity?, intent: Intent?) {
        val runtime = VirtualRuntimeEngine.activeRuntime
        if (activity != null && runtime != null && isGuestActivityInstance(activity, runtime)) {
            if (activity in failedActivities) return
            runCatching {
                super.callActivityOnNewIntent(activity, intent)
            }.onFailure { err ->
                Log.w("VirtualInstrumentation", "Suppressed guest onNewIntent error: ${err.message}", err)
            }
            return
        }
        base.callActivityOnNewIntent(activity, intent)
    }

    override fun callActivityOnSaveInstanceState(activity: Activity, outState: Bundle) {
        val runtime = VirtualRuntimeEngine.activeRuntime
        if (runtime != null && isGuestActivityInstance(activity, runtime)) {
            if (activity in failedActivities) return
            runCatching {
                super.callActivityOnSaveInstanceState(activity, outState)
            }.onFailure { err ->
                Log.w("VirtualInstrumentation", "Suppressed guest onSaveInstanceState error: ${err.message}", err)
            }
            return
        }
        base.callActivityOnSaveInstanceState(activity, outState)
    }

    override fun callActivityOnSaveInstanceState(
        activity: Activity,
        outState: Bundle,
        outPersistentState: android.os.PersistableBundle
    ) {
        val runtime = VirtualRuntimeEngine.activeRuntime
        if (runtime != null && isGuestActivityInstance(activity, runtime)) {
            if (activity in failedActivities) return
            runCatching {
                super.callActivityOnSaveInstanceState(activity, outState, outPersistentState)
            }.onFailure { err ->
                Log.w("VirtualInstrumentation", "Suppressed guest onSaveInstanceState(persistable) error: ${err.message}", err)
            }
            return
        }
        base.callActivityOnSaveInstanceState(activity, outState, outPersistentState)
    }

    override fun callActivityOnRestoreInstanceState(activity: Activity, savedInstanceState: Bundle) {
        val runtime = VirtualRuntimeEngine.activeRuntime
        if (runtime != null && isGuestActivityInstance(activity, runtime)) {
            if (activity in failedActivities) return
            runCatching {
                super.callActivityOnRestoreInstanceState(activity, savedInstanceState)
            }.onFailure { err ->
                Log.w("VirtualInstrumentation", "Suppressed guest onRestoreInstanceState error: ${err.message}", err)
            }
            return
        }
        base.callActivityOnRestoreInstanceState(activity, savedInstanceState)
    }

    override fun callActivityOnRestoreInstanceState(
        activity: Activity,
        savedInstanceState: Bundle?,
        persistentState: android.os.PersistableBundle?
    ) {
        val runtime = VirtualRuntimeEngine.activeRuntime
        if (runtime != null && isGuestActivityInstance(activity, runtime)) {
            if (activity in failedActivities) return
            runCatching {
                super.callActivityOnRestoreInstanceState(activity, savedInstanceState, persistentState)
            }.onFailure { err ->
                Log.w("VirtualInstrumentation", "Suppressed guest onRestoreInstanceState(persistable) error: ${err.message}", err)
            }
            return
        }
        base.callActivityOnRestoreInstanceState(activity, savedInstanceState, persistentState)
    }

    override fun callActivityOnDestroy(activity: Activity?) {
        val runtime = VirtualRuntimeEngine.activeRuntime
        if (activity != null && runtime != null && isGuestActivityInstance(activity, runtime)) {
            runCatching {
                if (activity !in failedActivities) {
                    super.callActivityOnDestroy(activity)
                } else {
                    markActivityCalled(activity)
                }
            }.onFailure { err ->
                Log.w("VirtualInstrumentation", "Suppressed guest onDestroy error: ${err.message}", err)
                markActivityCalled(activity)
            }
            return
        }
        base.callActivityOnDestroy(activity)
    }

    override fun onException(obj: Any?, e: Throwable?): Boolean {
        val runtime = VirtualRuntimeEngine.activeRuntime
        if (runtime != null && obj is Activity && isGuestActivityInstance(obj, runtime)) {
            handleGuestLifecycleFailure(obj, runtime, "ActivityThread", e ?: RuntimeException("Unknown guest error"))
            val isAttached = findFieldInHierarchy(Activity::class.java, "mMainThread")?.let { f ->
                runCatching {
                    f.isAccessible = true
                    f.get(obj) != null
                }.getOrDefault(false)
            } ?: false
            return isAttached
        }
        return base.onException(obj, e)
    }

    private fun markActivityCalled(activity: Activity) {
        findFieldInHierarchy(Activity::class.java, "mCalled")?.let { f ->
            runCatching {
                f.isAccessible = true
                f.setBoolean(activity, true)
            }
        }
    }

    private fun handleGuestLifecycleFailure(
        activity: Activity,
        runtime: PreparedGuestRuntime,
        phase: String,
        err: Throwable
    ) {
        failedActivities.add(activity)
        val rootCause = generateSequence(err) { it.cause }.lastOrNull() ?: err
        val msg = "Guest Activity crash saat $phase: ${rootCause.javaClass.simpleName}: ${rootCause.message}"
        VirtualRuntimeEngine.lastActivityLaunchError = msg
        Log.e("VirtualInstrumentation", msg, err)

        // Ensure ActivityThread does not throw SuperNotCalledException or proceed to onStart/onResume
        markActivityCalled(activity)
        findFieldInHierarchy(Activity::class.java, "mFinished")?.let { f ->
            runCatching {
                f.isAccessible = true
                f.setBoolean(activity, true)
            }
        }

        val launchCtx = runCatching { runtime.guestContext.applicationContext }.getOrDefault(activity)
        VirtualRuntimeEngine.restoreHostProcessIdentity()
        val fallback = Intent(launchCtx, GuestSandboxActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(GuestSessionBridge.EXTRA_PACKAGE_NAME, runtime.request.packageName)
            putExtra(GuestSessionBridge.EXTRA_DISPLAY_NAME, runtime.request.displayName)
            putExtra(GuestSessionBridge.EXTRA_APK_PATH, runtime.request.apkPath)
            putExtra(GuestSessionBridge.EXTRA_SOURCE_TYPE, runtime.request.sourceType.name)
            putExtra(GuestSessionBridge.EXTRA_VIRTUAL_SPACE_NAME, runtime.request.virtualSpaceName)
            putExtra(GuestSessionBridge.EXTRA_PROFILE_NAME, runtime.request.profile.name)
            putExtra(GuestSessionBridge.EXTRA_PREFERRED_ABI, runtime.request.preferredAbi)
            putExtra(GuestSessionBridge.EXTRA_IO_REDIRECT, runtime.request.ioRedirectEnabled)
            putExtra(GuestSessionBridge.EXTRA_MEMORY_SCANNER_ENABLED, runtime.request.memoryScannerEnabled)
            putExtra(VirtualRuntimeEngine.EXTRA_FALLBACK_REASON, msg)
        }
        runCatching { launchCtx.startActivity(fallback) }
        runCatching { activity.finish() }
    }

    private fun isGuestActivityInstance(activity: Activity, runtime: PreparedGuestRuntime): Boolean {
        val name = activity.javaClass.name
        if (name == StubProxyActivityP0::class.java.name ||
            name == GuestBootActivity::class.java.name ||
            name == GuestSandboxActivity::class.java.name
        ) {
            return false
        }
        return activity.javaClass.classLoader == runtime.guestClassLoader ||
            runtime.activityInfoMap.containsKey(name)
    }

    private fun injectGuestEnvironmentIntoActivity(activity: Activity, runtime: PreparedGuestRuntime) {
        val origBase = activity.baseContext
        val guestActivityClass = activity.javaClass.name
        val guestActivityInfo = runtime.activityInfoMap[guestActivityClass] ?: ActivityInfo().apply {
            packageName = runtime.request.packageName
            name = guestActivityClass
            applicationInfo = runtime.guestAppInfo
        }
        val resolvedThemeRes = guestActivityInfo.themeResource.takeIf { it != 0 }
            ?: runtime.guestAppInfo.theme.takeIf { it != 0 }
            ?: android.R.style.Theme_DeviceDefault_NoActionBar

        val wrappedBase = GuestContextWrapper(
            hostBase = origBase,
            guestPackageName = runtime.request.packageName,
            guestResources = runtime.guestResources,
            guestClassLoader = runtime.guestClassLoader,
            guestAppInfo = runtime.guestAppInfo,
            virtualDataRoot = runtime.guestContext.dataDir,
            virtualObbDir = runtime.guestContext.obbDir,
            guestThemeResId = resolvedThemeRes,
            hostOpPackageName = runtime.guestContext.opPackageName,
            virtualExternalDataDir = runtime.guestContext.virtualExternalDataDir
        )

        // Keep ContextImpl.mOpPackageName aligned with host UID so AppOps never rejects Binder calls
        findFieldInHierarchy(origBase.javaClass, "mOpPackageName")?.let { f ->
            runCatching {
                f.isAccessible = true
                f.set(origBase, runtime.guestContext.opPackageName)
            }
        }

        // Replace mBase on ContextWrapper
        findFieldInHierarchy(activity.javaClass, "mBase")?.let { f ->
            f.isAccessible = true
            f.set(activity, wrappedBase)
        }

        // Replace mResources, clear mInflater & mTheme, and overwrite host mThemeResource
        findFieldInHierarchy(ContextThemeWrapper::class.java, "mResources")?.let { f ->
            f.isAccessible = true
            f.set(activity, runtime.guestResources)
        }
        findFieldInHierarchy(ContextThemeWrapper::class.java, "mInflater")?.let { f ->
            f.isAccessible = true
            f.set(activity, null)
        }
        findFieldInHierarchy(ContextThemeWrapper::class.java, "mTheme")?.let { f ->
            f.isAccessible = true
            f.set(activity, null)
        }
        findFieldInHierarchy(ContextThemeWrapper::class.java, "mThemeResource")?.let { f ->
            f.isAccessible = true
            f.setInt(activity, resolvedThemeRes)
        }

        // Inject guest Application
        if (runtime.guestApplication != null) {
            findFieldInHierarchy(Activity::class.java, "mApplication")?.let { f ->
                f.isAccessible = true
                f.set(activity, runtime.guestApplication)
            }
        }

        // Inject guest ActivityInfo & ComponentName (required by NativeActivity & UnityPlayer)
        findFieldInHierarchy(Activity::class.java, "mActivityInfo")?.let { f ->
            f.isAccessible = true
            f.set(activity, guestActivityInfo)
        }
        val guestComp = ComponentName(runtime.request.packageName, guestActivityClass)
        findFieldInHierarchy(Activity::class.java, "mComponent")?.let { f ->
            f.isAccessible = true
            f.set(activity, guestComp)
        }
        activity.intent?.apply {
            component = guestComp
            setExtrasClassLoader(runtime.guestClassLoader)
            removeExtra(VirtualRuntimeEngine.EXTRA_TARGET_GUEST_ACTIVITY)
            removeExtra(VirtualRuntimeEngine.EXTRA_FALLBACK_REASON)
        }

        activity.setTheme(resolvedThemeRes)
        if (guestActivityInfo.screenOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
            runCatching { activity.requestedOrientation = guestActivityInfo.screenOrientation }
        }
    }

    private fun findFieldInHierarchy(startClass: Class<*>, fieldName: String): Field? {
        var cur: Class<*>? = startClass
        while (cur != null) {
            val found = runCatching { cur.getDeclaredField(fieldName) }.getOrNull()
            if (found != null) return found
            cur = cur.superclass
        }
        return null
    }
}


internal fun appendVortexTrace(tag: String, msg: String) {
    runCatching {
        val f = java.io.File("/storage/emulated/0/Android_VortexSpace/vortex_trace.log")
        f.parentFile?.mkdirs()
        val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
        f.appendText("[$ts][PID=${android.os.Process.myPid()}][$tag] $msg\n")
    }
}
