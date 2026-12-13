package com.example.vortex.runtime

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.view.Display
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.lang.reflect.Proxy
import java.util.WeakHashMap
import java.util.concurrent.Executor

/**
 * Isolated ContextWrapper injected into guest Application & Activities inside :guest_p0.
 * Redirects all app storage directories, files, and databases to Android_<VirtualSpaceName>/{data,obb}/<pkg>,
 * supplies the guest APK's ClassLoader, code/resource paths, and Resources, while keeping
 * host opPackageName intact so system Binder services never reject calls.
 */
class GuestContextWrapper(
    private val hostBase: Context,
    private val guestPackageName: String,
    private val guestResources: Resources,
    private val guestClassLoader: ClassLoader,
    private val guestAppInfo: ApplicationInfo,
    private val virtualDataRoot: File,
    private val virtualObbDir: File,
    private val guestThemeResId: Int,
    private val hostOpPackageName: String = VirtualRuntimeEngine.hostPackageNameOrDefault(hostBase),
    internal val virtualExternalDataDir: File = virtualDataRoot
) : ContextWrapper(hostBase) {

    private var lazyTheme: Resources.Theme? = null

    private fun ensureSubDir(name: String): File =
        File(virtualDataRoot, name).apply { mkdirs() }

    override fun getPackageName(): String = guestPackageName

    override fun getOpPackageName(): String = hostOpPackageName

    override fun getPackageCodePath(): String =
        guestAppInfo.sourceDir ?: super.getPackageCodePath()

    override fun getPackageResourcePath(): String =
        guestAppInfo.publicSourceDir ?: guestAppInfo.sourceDir ?: super.getPackageResourcePath()

    override fun getClassLoader(): ClassLoader = guestClassLoader

    override fun getResources(): Resources = guestResources

    override fun getAssets(): AssetManager = guestResources.assets

    override fun getTheme(): Resources.Theme {
        val current = lazyTheme
        if (current != null) return current
        val created = guestResources.newTheme().apply {
            val resId = if (guestThemeResId != 0) guestThemeResId else android.R.style.Theme_DeviceDefault_NoActionBar
            applyStyle(resId, true)
        }
        lazyTheme = created
        return created
    }

    override fun setTheme(resid: Int) {
        if (resid != 0) {
            theme.applyStyle(resid, true)
        }
    }

    override fun getApplicationInfo(): ApplicationInfo = guestAppInfo

    override fun getDataDir(): File = virtualDataRoot.apply { mkdirs() }

    override fun getFilesDir(): File = ensureSubDir("files")

    override fun getCacheDir(): File = ensureSubDir("cache")

    override fun getCodeCacheDir(): File = ensureSubDir("code_cache")

    override fun getNoBackupFilesDir(): File = ensureSubDir("no_backup")

    override fun getFileStreamPath(name: String?): File =
        File(filesDir, name ?: "stream")

    override fun openFileInput(name: String?): FileInputStream {
        val target = getFileStreamPath(name)
        return FileInputStream(target)
    }

    override fun openFileOutput(name: String?, mode: Int): FileOutputStream {
        val target = getFileStreamPath(name)
        target.parentFile?.mkdirs()
        return FileOutputStream(target, (mode and MODE_APPEND) != 0)
    }

    override fun deleteFile(name: String?): Boolean =
        getFileStreamPath(name).delete()

    override fun fileList(): Array<String> =
        filesDir.list() ?: emptyArray()

    override fun getExternalFilesDir(type: String?): File {
        val extRoot = File(virtualExternalDataDir, "files").apply { mkdirs() }
        return if (type.isNullOrBlank()) extRoot else File(extRoot, type).apply { mkdirs() }
    }

    override fun getExternalFilesDirs(type: String?): Array<File> =
        arrayOf(getExternalFilesDir(type))

    override fun getExternalCacheDir(): File =
        File(virtualExternalDataDir, "cache").apply { mkdirs() }

    override fun getExternalCacheDirs(): Array<File> = arrayOf(getExternalCacheDir())

    override fun getObbDir(): File = virtualObbDir.apply { mkdirs() }

    override fun getObbDirs(): Array<File> = arrayOf(getObbDir())

    override fun getDir(name: String?, mode: Int): File =
        ensureSubDir("app_${name ?: "default"}")

    override fun getDatabasePath(name: String?): File {
        val dbDir = ensureSubDir("databases")
        return File(dbDir, name ?: "guest.db")
    }

    override fun openOrCreateDatabase(
        name: String?,
        mode: Int,
        factory: SQLiteDatabase.CursorFactory?
    ): SQLiteDatabase {
        val dbFile = getDatabasePath(name)
        dbFile.parentFile?.mkdirs()
        return SQLiteDatabase.openOrCreateDatabase(dbFile, factory)
    }

    override fun openOrCreateDatabase(
        name: String?,
        mode: Int,
        factory: SQLiteDatabase.CursorFactory?,
        errorHandler: DatabaseErrorHandler?
    ): SQLiteDatabase {
        val dbFile = getDatabasePath(name)
        dbFile.parentFile?.mkdirs()
        return SQLiteDatabase.openDatabase(
            dbFile.absolutePath,
            factory,
            SQLiteDatabase.CREATE_IF_NECESSARY,
            errorHandler
        )
    }

    override fun deleteDatabase(name: String?): Boolean =
        SQLiteDatabase.deleteDatabase(getDatabasePath(name))

    override fun databaseList(): Array<String> =
        ensureSubDir("databases").list() ?: emptyArray()

    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
        val safeName = "vortex_${guestPackageName}_${name ?: "default"}"
        return hostBase.getSharedPreferences(safeName, MODE_PRIVATE)
    }

    override fun deleteSharedPreferences(name: String?): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val safeName = "vortex_${guestPackageName}_${name ?: "default"}"
            return hostBase.deleteSharedPreferences(safeName)
        }
        return false
    }

    private val externalServiceConnMap = WeakHashMap<ServiceConnection, ServiceConnection>()

    private fun shouldWrapExternalService(service: Intent?): Boolean {
        val targetPkg = service?.component?.packageName ?: service?.`package`
        return targetPkg != null && targetPkg != guestPackageName && targetPkg != hostOpPackageName
    }

    private fun wrapExternalServiceConnection(orig: ServiceConnection): ServiceConnection {
        synchronized(externalServiceConnMap) {
            externalServiceConnMap[orig]?.let { return it }
            val wrapped = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    val guarded = if (service != null && !Proxy.isProxyClass(service.javaClass)) {
                        wrapExternalBinder(service)
                    } else {
                        service
                    }
                    orig.onServiceConnected(name, guarded)
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    orig.onServiceDisconnected(name)
                }

                override fun onBindingDied(name: ComponentName?) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        orig.onBindingDied(name)
                    }
                }

                override fun onNullBinding(name: ComponentName?) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        orig.onNullBinding(name)
                    }
                }
            }
            externalServiceConnMap[orig] = wrapped
            return wrapped
        }
    }

    private fun wrapExternalBinder(origBinder: IBinder): IBinder {
        return Proxy.newProxyInstance(
            IBinder::class.java.classLoader,
            arrayOf(IBinder::class.java)
        ) { _, method, args ->
            if (method.name == "transact" && args != null && args.size >= 4) {
                val code = args[0] as Int
                val data = args[1] as? Parcel
                val reply = args[2] as? Parcel
                val flags = args[3] as Int
                val tempData = if (data == null) Parcel.obtain() else null
                val ok = try {
                    origBinder.transact(code, data ?: tempData!!, reply, flags)
                } finally {
                    tempData?.recycle()
                }
                if (reply != null && reply.dataSize() >= 4) {
                    val savedPos = reply.dataPosition()
                    val header = runCatching { reply.readInt() }.getOrDefault(0)
                    if (header == -1) { // Parcel.EX_SECURITY
                        val errMsg = runCatching { reply.readString() }.getOrNull()
                        if (errMsg != null && (errMsg.contains("Unknown calling package name") ||
                                errMsg.contains("Calling package"))
                        ) {
                            reply.setDataPosition(0)
                            reply.setDataSize(0)
                            throw RemoteException(errMsg)
                        }
                    }
                    reply.setDataPosition(savedPos)
                }
                return@newProxyInstance ok
            }
            try {
                method.invoke(origBinder, *(args ?: emptyArray()))
            } catch (ite: java.lang.reflect.InvocationTargetException) {
                throw ite.targetException ?: ite
            }
        } as IBinder
    }

    override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
        val targetConn = if (shouldWrapExternalService(service)) wrapExternalServiceConnection(conn) else conn
        return super.bindService(service, targetConn, flags)
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    override fun bindService(service: Intent, flags: Int, executor: Executor, conn: ServiceConnection): Boolean {
        val targetConn = if (shouldWrapExternalService(service)) wrapExternalServiceConnection(conn) else conn
        return super.bindService(service, flags, executor, targetConn)
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun bindService(service: Intent, conn: ServiceConnection, flags: Context.BindServiceFlags): Boolean {
        val targetConn = if (shouldWrapExternalService(service)) wrapExternalServiceConnection(conn) else conn
        return super.bindService(service, targetConn, flags)
    }

    override fun unbindService(conn: ServiceConnection) {
        val targetConn = synchronized(externalServiceConnMap) {
            externalServiceConnMap.remove(conn) ?: conn
        }
        super.unbindService(targetConn)
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return super.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        }
        return super.registerReceiver(receiver, filter)
    }

    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int): Intent? {
        val fixedFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            (flags and (Context.RECEIVER_EXPORTED or Context.RECEIVER_NOT_EXPORTED)) == 0
        ) {
            flags or Context.RECEIVER_EXPORTED
        } else {
            flags
        }
        return super.registerReceiver(receiver, filter, fixedFlags)
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun registerReceiver(
        receiver: BroadcastReceiver?,
        filter: IntentFilter?,
        broadcastPermission: String?,
        scheduler: android.os.Handler?
    ): Intent? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return super.registerReceiver(receiver, filter, broadcastPermission, scheduler, Context.RECEIVER_EXPORTED)
        }
        return super.registerReceiver(receiver, filter, broadcastPermission, scheduler)
    }

    override fun registerReceiver(
        receiver: BroadcastReceiver?,
        filter: IntentFilter?,
        broadcastPermission: String?,
        scheduler: android.os.Handler?,
        flags: Int
    ): Intent? {
        val fixedFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            (flags and (Context.RECEIVER_EXPORTED or Context.RECEIVER_NOT_EXPORTED)) == 0
        ) {
            flags or Context.RECEIVER_EXPORTED
        } else {
            flags
        }
        return super.registerReceiver(receiver, filter, broadcastPermission, scheduler, fixedFlags)
    }

    override fun createPackageContext(packageName: String?, flags: Int): Context {
        if (packageName == guestPackageName) return this
        return super.createPackageContext(packageName, flags)
    }

    override fun createContextForSplit(splitName: String?): Context = this

    @Suppress("DEPRECATION")
    override fun createConfigurationContext(overrideConfiguration: Configuration): Context {
        val hostCfgCtx = hostBase.createConfigurationContext(overrideConfiguration)
        val mergedRes = Resources(guestResources.assets, guestResources.displayMetrics, overrideConfiguration).also {
            VirtualRuntimeEngine.attachClassLoaderToResources(it, guestClassLoader)
        }
        return GuestContextWrapper(
            hostBase = hostCfgCtx,
            guestPackageName = guestPackageName,
            guestResources = mergedRes,
            guestClassLoader = guestClassLoader,
            guestAppInfo = guestAppInfo,
            virtualDataRoot = virtualDataRoot,
            virtualObbDir = virtualObbDir,
            guestThemeResId = guestThemeResId,
            hostOpPackageName = hostOpPackageName,
            virtualExternalDataDir = virtualExternalDataDir
        )
    }

    override fun createDisplayContext(display: Display): Context {
        val hostDispCtx = hostBase.createDisplayContext(display)
        return GuestContextWrapper(
            hostBase = hostDispCtx,
            guestPackageName = guestPackageName,
            guestResources = guestResources,
            guestClassLoader = guestClassLoader,
            guestAppInfo = guestAppInfo,
            virtualDataRoot = virtualDataRoot,
            virtualObbDir = virtualObbDir,
            guestThemeResId = guestThemeResId,
            hostOpPackageName = hostOpPackageName,
            virtualExternalDataDir = virtualExternalDataDir
        )
    }

    override fun getApplicationContext(): Context =
        VirtualRuntimeEngine.activeGuestApplication ?: this

    override fun getSystemService(name: String): Any? {
        if (name == LAYOUT_INFLATER_SERVICE) {
            val baseInflater = hostBase.getSystemService(LAYOUT_INFLATER_SERVICE) as? android.view.LayoutInflater
            return baseInflater?.cloneInContext(this)
        }
        return super.getSystemService(name)
    }

    override fun checkPermission(permission: String, pid: Int, uid: Int): Int {
        return hostBase.checkPermission(permission, pid, uid)
    }
}
