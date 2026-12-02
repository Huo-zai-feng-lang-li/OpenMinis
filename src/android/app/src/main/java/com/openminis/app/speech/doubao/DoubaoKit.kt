package com.openminis.app.speech.doubao

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.inputmethod.InputMethodManager
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

/**
 * 从「已安装的豆包输入法」APK 里取出 ASR 引擎，挂到 Minis 进程内。
 *
 * 为什么不在仓库里放二进制：
 *  - 5 个 so（21.7 MB）+ 4 个 dex（31.6 MB）会让 APK 直接涨 50 MB；
 *  - so 与 dex 一旦不同源，JNI 字段就会错位（1.79–1.85 的事故全部源于此）；
 *  - 输入法一升级，本地副本必然过期。
 * 运行时取用则永远同源同版本：版本号进缓存目录名，升级自动重建。
 *
 * 关键约束（都是真机上踩出来的）：
 *  - Android 14 起禁止从可写位置加载 dex，所以 dex 抽出后必须降成 0444；
 *  - `System.loadLibrary` 解析的是 **调用方 ClassLoader** 的 `nativeLibraryDirectories`，
 *    所以 so 目录要作为 [dalvik.system.DexClassLoader] 的 libraryPath 传进去，
 *    SDK 内部那句 `loadLibrary("audioeffect")` 才找得到；
 *  - `libsscronet.so` 的 `JNI_OnLoad` 只在加载那一刻读一次
 *    `com.ttnet.org.chromium.base.b.a`，晚写无效 —— 必须在首次加载 so 之前写好。
 */
internal object DoubaoKit {

    private const val TAG = "DoubaoKit"
    const val IME_PKG = "com.bytedance.android.doubaoime"

    /** 被依赖的先加载；`libc++_shared` 若存在必须最先。 */
    private val NATIVE_LIBS = listOf(
        "libc++_shared.so",
        "libiesapplogger.so",
        "libttboringssl.so",
        "libttcrypto.so",
        "libsscronet.so",
        "libaudioeffect.so",
    )
    private val REQUIRED_LIBS = setOf("libsscronet.so", "libaudioeffect.so")
    private val DEX_RE = Regex("^classes\\d*\\.dex$")

    class Ready(
        val loader: ClassLoader,
        val versionName: String,
        val versionCode: Long,
        val dexBytes: Long,
    )

    @Volatile
    private var ready: Ready? = null

    @Volatile
    private var lastError: String? = null

    fun error(): String? = lastError

    /** 轻量判断：输入法装了没、APK 读不读得到。 */
    fun isImeInstalled(ctx: Context): Boolean = resolveImeApk(ctx)?.canRead() == true

    /**
     * 找输入法的 APK 路径。
     *
     * 优先 `PackageManager.getApplicationInfo` —— 前提是 manifest 的 `<queries>`
     * 里声明了包名，否则 Android 11+ 直接 `NameNotFound`（1.88 首版就栽在这里：
     * 引擎判不可用 → 回落到系统引擎 → 这台机器没有系统识别服务 → OEM_NO_SERVICE）。
     * 退路走 `InputMethodManager.getInputMethodList()`：IME 列表由系统下发，
     * 不受包可见性限制，`serviceInfo.applicationInfo.sourceDir` 照样能拿到路径。
     */
    private fun resolveImeApk(ctx: Context): File? {
        runCatching { ctx.packageManager.getApplicationInfo(IME_PKG, 0).sourceDir }
            .getOrNull()
            ?.let { return File(it) }
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            ?: return null
        val dir = runCatching {
            imm.inputMethodList
                .firstOrNull { it.packageName == IME_PKG }
                ?.serviceInfo?.applicationInfo?.sourceDir
        }.getOrNull()
        return dir?.let { File(it) }
    }

    @Synchronized
    fun ensure(ctx: Context): Ready? {
        ready?.let { return it }
        val app = ctx.applicationContext
        return try {
            val pm = app.packageManager
            @Suppress("DEPRECATION")
            // 包信息可能因可见性拿不到；路径统一走 resolveImeApk 的 IME 列表退路。
            val pkg = runCatching { pm.getPackageInfo(IME_PKG, 0) }.getOrNull()
            val versionCode = pkg?.let {
                if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else it.versionCode.toLong()
            } ?: 0L
            val versionName = pkg?.versionName ?: "?"
            val apk = resolveImeApk(app) ?: throw IllegalStateException("IME APK not resolvable")
            val apkPath = apk.absolutePath
            if (!apk.canRead()) throw IllegalStateException("APK not readable: $apkPath")

            val cache = File(app.filesDir, "doubao-asr/$versionCode")
            val dexDir = File(cache, "dex").apply { mkdirs() }
            val libDir = File(cache, "lib").apply { mkdirs() }

            var dexBytes = 0L
            ZipFile(apk).use { zip ->
                val dexNames = zip.entries().asSequence()
                    .map { it.name }
                    .filter { DEX_RE.matches(it) }
                    .sortedBy { dexOrder(it) }
                    .toList()
                if (dexNames.size < 2) throw IllegalStateException("no classes*.dex in IME APK")

                for (name in dexNames) {
                    val out = File(dexDir, name)
                    dexBytes += extract(zip, name, out, executable = false)
                }
                for (name in NATIVE_LIBS) {
                    val entry = zip.getEntry("lib/arm64-v8a/$name") ?: continue
                    extract(zip, entry.name, File(libDir, name), executable = true)
                }
            }

            val missing = REQUIRED_LIBS.filter { File(libDir, it).length() == 0L }
            if (missing.isNotEmpty()) throw IllegalStateException("missing so: $missing")

            val loader = ChildFirstDexLoader(
                dexPath = dexDir.listFiles()!!.sortedBy { dexOrder(it.name) }
                    .joinToString(File.pathSeparator) { it.absolutePath },
                optimizedDir = File(cache, "odex").apply { mkdirs() },
                libraryDir = libDir,
                parent = app.classLoader,
            )
            Log.i(TAG, "loaded IME v$versionName($versionCode) dex=${dexBytes / 1024}KB libs=${libDir.list()?.size}")
            Ready(loader, versionName, versionCode, dexBytes).also { ready = it }
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, "ensure failed: $lastError", t)
            null
        }
    }

    /** classes.dex → 1，classes2.dex → 2 …… 保证 dexPath 顺序与 APK 内一致。 */
    private fun dexOrder(name: String): Int {
        val digits = name.removePrefix("classes").removeSuffix(".dex")
        return if (digits.isEmpty()) 1 else digits.toIntOrNull() ?: 999
    }

    private fun extract(zip: ZipFile, entryName: String, out: File, executable: Boolean): Long {
        if (out.length() > 0 && !out.canWrite()) return out.length()
        val entry = zip.getEntry(entryName) ?: return 0
        FileOutputStream(out).use { os ->
            zip.getInputStream(entry).use { input -> input.copyTo(os, 128 * 1024) }
        }
        // ART 拒绝加载可写 dex；so 需要可执行位。setReadOnly() 只改权限位，不删文件。
        out.setReadable(true, false)
        out.setWritable(false, false)
        out.setExecutable(executable, false)
        return out.length()
    }

    /**
     * 子优先加载器。
     *
     * 输入法里大量 `a.a` / `ff.a` / `b0.c` 这种混淆短名，宿主的同名类会把它们盖掉
     * （父优先委派）。这些类必须由本 loader 自己解析，平台类仍交回父 loader。
     */
    private class ChildFirstDexLoader(
        dexPath: String,
        optimizedDir: File,
        libraryDir: File?,
        parent: ClassLoader?,
    ) : dalvik.system.DexClassLoader(dexPath, optimizedDir.absolutePath, libraryDir?.absolutePath, parent) {

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name.startsWith("java.") || name.startsWith("javax.") ||
                name.startsWith("android.") || name.startsWith("androidx.") ||
                name.startsWith("kotlin.") || name.startsWith("dalvik.") ||
                name.startsWith("org.jetbrains.")
            ) {
                return super.loadClass(name, resolve)
            }
            return try {
                findClass(name)
            } catch (_: ClassNotFoundException) {
                super.loadClass(name, resolve)
            }
        }
    }
}
