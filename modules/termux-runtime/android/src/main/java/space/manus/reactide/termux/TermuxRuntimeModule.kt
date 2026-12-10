package expo.modules.termuxruntime

import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import expo.modules.kotlin.Promise
import expo.modules.kotlin.exception.CodedException
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipFile

private const val RUNTIME_DIR = "termux-runtime"
private const val PREFIX_DIR = "usr"
private const val MARKER = ".installed"
private const val TERMUX_PREFIX = "/data/data/com.termux/files/usr"
private const val MAX_PROJECT_BYTES = 4_000_000

class RuntimeInstallException(message: String, cause: Throwable? = null) : CodedException(message, cause)

class TermuxRuntimeModule : Module() {
  private val shellLock = Any()
  @Volatile private var shellProcess: Process? = null
  @Volatile private var shellOutputThread: Thread? = null

  private val context: Context
    get() = appContext.reactContext ?: throw RuntimeInstallException("React context غير متاح")

  private val root: File get() = File(context.filesDir, RUNTIME_DIR)
  private val prefix: File get() = File(root, PREFIX_DIR)

  override fun definition() = ModuleDefinition {
    Name("TermuxRuntime")
    Events("onShellOutput", "onShellExit")

    AsyncFunction("isInstalled") { root.resolve(MARKER).isFile && prefix.resolve("bin/sh").canExecute() }

    AsyncFunction("workspacePath") { workspace.absolutePath }

    AsyncFunction("install") { promise: Promise ->
      Thread {
        try {
          val count = installBootstrap()
          val update = runCommand("pkg update -y", workspace)
          promise.resolve(mapOf("prefix" to prefix.absolutePath, "files" to count, "updateExitCode" to update.third))
        } catch (error: Throwable) {
          promise.reject("ERR_RUNTIME_INSTALL", error.message ?: "تعذر تثبيت runtime", error)
        }
      }.start()
    }

    AsyncFunction("syncFiles") { files: List<Map<String, String>> ->
      var total = 0
      val seen = mutableSetOf<String>()
      val seenFolded = mutableSetOf<String>()
      workspace.mkdirs()
      files.forEach { item ->
        val name = item["name"] ?: throw RuntimeInstallException("اسم ملف غير صالح")
        val content = item["content"] ?: throw RuntimeInstallException("محتوى ملف غير صالح")
        require(name.length <= 120 && name.matches(Regex("[A-Za-z0-9_.-]+")) && name != "." && name != "..") { "اسم ملف غير مسموح: $name" }
        require(seenFolded.add(name.lowercase())) { "اسم ملف مكرر: $name" }
        seen.add(name)
        total += content.toByteArray(Charsets.UTF_8).size
        require(total <= MAX_PROJECT_BYTES) { "حجم ملفات المشروع أكبر من 4 ميغابايت" }
        File(workspace, name).writeText(content, Charsets.UTF_8)
      }
      workspace.listFiles()?.filter { it.isFile && it.name !in seen }?.forEach { it.delete() }
      workspace.absolutePath
    }

    AsyncFunction("prepareShell") { promise: Promise ->
      Thread {
        try {
          val script = prefix.resolve("bin/script")
          if (!script.canExecute()) {
            val result = runCommand("pkg update -y && pkg install -y bash util-linux", workspace)
            if (result.third != 0 || !script.canExecute()) {
              throw RuntimeInstallException("تعذر تثبيت shell تفاعلي من مستودع Termux (exit ${result.third}): ${(result.second + "\n" + result.first).takeLast(1200)}")
            }
          }
          promise.resolve(mapOf("ready" to true, "pty" to script.absolutePath))
        } catch (error: Throwable) {
          promise.reject("ERR_RUNTIME_SHELL", error.message ?: "تعذر تجهيز طرفية Termux", error)
        }
      }.start()
    }

    AsyncFunction("startShell") { cwd: String? ->
      synchronized(shellLock) {
        if (shellProcess?.isAlive == true) return@synchronized mapOf("started" to true, "reused" to true)
        if (!root.resolve(MARKER).isFile) throw RuntimeInstallException("بيئة Termux لم تكتمل بعد")
        val script = prefix.resolve("bin/script")
        val bash = prefix.resolve("bin/bash")
        if (!script.canExecute() || !bash.canExecute()) throw RuntimeInstallException("لم تُجهّز حزم bash وutil-linux بعد")
        val linker = systemLinker()
        if (!linker.canExecute()) throw RuntimeInstallException("مشغّل Android linker غير متاح")
        val workDir = cwd?.let { File(it).canonicalFile }?.takeIf { it.isDirectory && it.path.startsWith(context.filesDir.canonicalPath) } ?: workspace
        workDir.mkdirs()
        val builder = ProcessBuilder(linker.absolutePath, script.absolutePath, "-q", "-e", "-f", "-c", "${linker.absolutePath} ${bash.absolutePath} --login -i", "/dev/null")
          .directory(workDir)
          .redirectErrorStream(true)
        val env = builder.environment()
        env["TERMUX__PREFIX"] = prefix.absolutePath
        env["TERMUX_APP__DATA_DIR"] = context.applicationInfo.dataDir
        env["TERMUX_APP_PACKAGE_MANAGER"] = "apt"
        env["TERMUX_APP_PACKAGE_VARIANT"] = "apt-android-7"
        env["TERMUX_PACKAGE_MANAGER"] = "apt"
        env["TERMUX_MAIN_PACKAGE_FORMAT"] = "debian"
        env["APT_CONFIG"] = aptConfigFile().absolutePath
        env["PREFIX"] = prefix.absolutePath
        env["TERMUX_PREFIX"] = prefix.absolutePath
        env["HOME"] = File(root, "home").absolutePath
        env["TMPDIR"] = File(root, "tmp").absolutePath
        env["PATH"] = listOf(prefix.resolve("bin"), prefix.resolve("bin/applets"), File("/system/bin"), File("/system/xbin")).joinToString(File.pathSeparator)
        applySystemProxy(env)
        env["LD_LIBRARY_PATH"] = prefix.resolve("lib").absolutePath
        env["LANG"] = "C.UTF-8"
        env["TERM"] = "xterm-256color"
        env["COLORTERM"] = "truecolor"
        env["LD_PRELOAD"] = termuxExecPreload().absolutePath
        env["TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE"] = "force"
        env["ANDROID__BUILD_VERSION_SDK"] = Build.VERSION.SDK_INT.toString()
        env["TERMUX__UID"] = android.os.Process.myUid().toString()
        env["LINES"] = "24"
        env["COLUMNS"] = "80"
        env["ANDROID_ROOT"] = "/system"
        env["ANDROID_DATA"] = "/data"
        val process = builder.start()
        shellProcess = process
        shellOutputThread = Thread {
          try {
            val reader = process.inputStream.bufferedReader(Charsets.UTF_8)
            val buffer = CharArray(4096)
            while (true) {
              val count = reader.read(buffer)
              if (count < 0) break
              if (count == 0) continue
              val text = String(buffer, 0, count)
                .replace(Regex("\u001B\\[[0-?]*[ -/]*[@-~]"), "")
                .replace("\u0007", "")
              if (text.isNotEmpty()) sendEvent("onShellOutput", mapOf("text" to text))
            }
          } catch (_: Throwable) {
          } finally {
            val code = try { process.waitFor() } catch (_: Throwable) { -1 }
            synchronized(shellLock) { if (shellProcess === process) shellProcess = null }
            try { sendEvent("onShellExit", mapOf("exitCode" to code)) } catch (_: Throwable) { }
          }
        }.apply { name = "TermuxPtyOutput"; isDaemon = true; start() }
        mapOf("started" to true, "reused" to false)
      }
    }

    AsyncFunction("writeShell") { input: String ->
      val process = synchronized(shellLock) { shellProcess?.takeIf { it.isAlive } }
        ?: throw RuntimeInstallException("جلسة Termux غير متصلة؛ افتح الطرفية لإعادة تشغيلها")
      process.outputStream.write(input.toByteArray(Charsets.UTF_8))
      process.outputStream.flush()
      true
    }

    AsyncFunction("stopShell") {
      synchronized(shellLock) {
        shellProcess?.destroy()
        shellProcess = null
      }
      true
    }

    AsyncFunction("run") { command: String, cwd: String?, promise: Promise ->
      Thread {
        try {
          if (!root.resolve(MARKER).isFile) throw RuntimeInstallException("Termux قيد التثبيت؛ أعد المحاولة بعد اكتماله")
          val workDir = cwd?.let { File(it).canonicalFile }?.takeIf { it.isDirectory && it.path.startsWith(context.filesDir.canonicalPath) } ?: workspace
          val result = runCommand(command, workDir)
          promise.resolve(mapOf("stdout" to result.first, "stderr" to result.second, "exitCode" to result.third))
        } catch (error: Throwable) {
          promise.reject("ERR_RUNTIME_COMMAND", error.message ?: "تعذر تشغيل الأمر", error)
        }
      }.start()
    }

    OnDestroy {
      synchronized(shellLock) {
        shellProcess?.destroy()
        shellProcess = null
      }
      shellOutputThread?.interrupt()
      shellOutputThread = null
    }
  }

  private val workspace: File get() = File(root, "workspace")
  private fun aptConfigFile(): File = File(root, "termux-apt.conf")

  private fun systemLinker(): File = File("/system/bin", if (android.os.Process.is64Bit()) "linker64" else "linker")

  private fun termuxExecPreload(): File = prefix.resolve(
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "lib/libtermux-exec-linker-ld-preload.so" else "lib/libtermux-exec.so"
  )

  private fun runCommand(command: String, workDir: File): Triple<String, String, Int> {
    workDir.mkdirs()
    File(root, "home").mkdirs(); File(root, "tmp").mkdirs()
    val linker = systemLinker()
    val process = ProcessBuilder(linker.absolutePath, prefix.resolve("bin/sh").absolutePath, "-lc", command)
      .directory(workDir)
      .redirectErrorStream(false)
    val env = process.environment()
    env["TERMUX__PREFIX"] = prefix.absolutePath
    env["TERMUX_APP__DATA_DIR"] = context.applicationInfo.dataDir
    env["TERMUX_APP_PACKAGE_MANAGER"] = "apt"
    env["TERMUX_APP_PACKAGE_VARIANT"] = "apt-android-7"
    env["TERMUX_PACKAGE_MANAGER"] = "apt"
    env["TERMUX_MAIN_PACKAGE_FORMAT"] = "debian"
    env["APT_CONFIG"] = aptConfigFile().absolutePath
    env["PREFIX"] = prefix.absolutePath
    env["TERMUX_PREFIX"] = prefix.absolutePath
    env["HOME"] = File(root, "home").absolutePath
    env["TMPDIR"] = File(root, "tmp").absolutePath
    env["PATH"] = listOf(prefix.resolve("bin"), prefix.resolve("bin/applets"), File("/system/bin"), File("/system/xbin")).joinToString(File.pathSeparator)
    applySystemProxy(env)
    env["LD_LIBRARY_PATH"] = prefix.resolve("lib").absolutePath
    env["LD_PRELOAD"] = termuxExecPreload().absolutePath
    env["TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE"] = "force"
    env["ANDROID__BUILD_VERSION_SDK"] = Build.VERSION.SDK_INT.toString()
    env["TERMUX__UID"] = android.os.Process.myUid().toString()
    env["LANG"] = "C.UTF-8"
    env["TERM"] = "xterm-256color"
    env["COLORTERM"] = "truecolor"
    env["ANDROID_ROOT"] = "/system"
    env["ANDROID_DATA"] = "/data"
    val child = process.start()
    val stdout = StringBuilder(); val stderr = StringBuilder()
    val outThread = Thread { child.inputStream.bufferedReader().use { stdout.append(it.readText()) } }.apply { start() }
    val errThread = Thread { child.errorStream.bufferedReader().use { stderr.append(it.readText()) } }.apply { start() }
    val exitCode = child.waitFor()
    outThread.join(); errThread.join()
    return Triple(stdout.toString(), stderr.toString(), exitCode)
  }

  private fun applySystemProxy(environment: MutableMap<String, String>) {
    val proxy = try {
      (context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.defaultProxy
    } catch (_: Throwable) {
      null
    } ?: return
    val rawHost = proxy.host.trim()
    if (rawHost.isEmpty() || proxy.port <= 0) return
    val host = if (rawHost.contains(":") && !rawHost.startsWith("[") && !rawHost.endsWith("]")) "[$rawHost]" else rawHost
    val endpoint = "http://$host:${proxy.port}"
    environment["http_proxy"] = endpoint
    environment["https_proxy"] = endpoint
    environment["HTTP_PROXY"] = endpoint
    environment["HTTPS_PROXY"] = endpoint
  }

  private fun installBootstrap(): Int {
    val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
    val archive = when (abi) {
      "arm64-v8a" -> "bootstrap-aarch64.zip"
      "armeabi-v7a", "armeabi" -> "bootstrap-arm.zip"
      "x86_64" -> "bootstrap-x86_64.zip"
      "x86" -> "bootstrap-i686.zip"
      else -> throw RuntimeInstallException("معمارية Android غير مدعومة من Termux: $abi")
    }
    val url = "https://github.com/termux/termux-packages/releases/download/bootstrap-2025.03.28-r1%2Bapt-android-7/$archive"
    require(url.startsWith("https://github.com/termux/termux-packages/releases/")) { "مصدر Bootstrap غير مسموح" }
    val staging = File(context.cacheDir, "termux-bootstrap-${System.currentTimeMillis()}")
    staging.deleteRecursively(); staging.mkdirs()
    val zipFile = File(staging, "bootstrap.zip")
    val connection = (URL(url).openConnection() as HttpURLConnection).apply {
      connectTimeout = 30_000; readTimeout = 120_000; instanceFollowRedirects = true
    }
    connection.connect()
    if (connection.responseCode !in 200..299) throw RuntimeInstallException("فشل تنزيل Bootstrap: HTTP ${connection.responseCode}")
    connection.inputStream.use { input -> zipFile.outputStream().use { output -> input.copyTo(output) } }
    val newPrefix = File(staging, PREFIX_DIR)
    newPrefix.mkdirs()
    var count = 0
    val linksToCreate = mutableListOf<Pair<String, String>>()
    ZipFile(zipFile).use { zip ->
      zip.entries().asSequence().forEach { entry ->
        val relative = entry.name.removePrefix("./")
        if (relative == "SYMLINKS.txt" || relative.isEmpty()) return@forEach
        val target = File(newPrefix, relative).canonicalFile
        check(target.path.startsWith(newPrefix.canonicalPath + File.separator)) { "مسار Bootstrap غير آمن" }
        if (entry.isDirectory) target.mkdirs() else {
          target.parentFile?.mkdirs()
          zip.getInputStream(entry).use { input -> target.outputStream().use { output -> input.copyTo(output) } }
          target.setExecutable(true, false)
          patchTextScript(target)
          count++
        }
      }
      val links = zip.getEntry("SYMLINKS.txt")
      if (links != null) {
        zip.getInputStream(links).bufferedReader().useLines { lines -> lines.forEach { line ->
          val parts = line.split("←", limit = 2)
          if (parts.size != 2) return@forEach
          val linkRelative = parts[1].removePrefix("./")
          val link = File(newPrefix, linkRelative).canonicalFile
          val stagedPrefix = newPrefix.canonicalFile
          val stagedPrefixRoot = stagedPrefix.path + File.separator
          val source = File(link.parentFile, parts[0]).canonicalFile
          val defaultPrefix = File(TERMUX_PREFIX).canonicalFile.path
          val defaultPrefixRoot = defaultPrefix + File.separator
          if (!link.path.startsWith(stagedPrefixRoot)) {
            throw RuntimeInstallException("مسار رابط Bootstrap غير آمن: $linkRelative")
          }
          val mappedSource = when {
            source.path == defaultPrefix -> stagedPrefix
            source.path.startsWith(defaultPrefixRoot) ->
              File(stagedPrefix, source.path.removePrefix(defaultPrefixRoot)).canonicalFile
            source.path == stagedPrefix.path || source.path.startsWith(stagedPrefixRoot) -> source
            else -> throw RuntimeInstallException("هدف رابط Bootstrap خارج بادئة Termux: $linkRelative")
          }
          if (mappedSource.path != stagedPrefix.path && !mappedSource.path.startsWith(stagedPrefixRoot)) {
            throw RuntimeInstallException("هدف رابط Bootstrap غير آمن: $linkRelative")
          }
          linksToCreate += linkRelative to mappedSource.relativeTo(stagedPrefix).path
        } }
      }
    }
    root.deleteRecursively(); root.mkdirs()
    val stagedFilesRoot = File(staging, PREFIX_DIR)
    stagedFilesRoot.copyRecursively(prefix, overwrite = true)
    stagedFilesRoot.walkTopDown().forEach { source ->
      if (!source.isFile || !source.canExecute()) return@forEach
      val relativePath = source.relativeTo(stagedFilesRoot).path
      val destination = File(prefix, relativePath)
      if (!destination.setExecutable(true, false) || !destination.canExecute()) {
        throw RuntimeInstallException("تعذّر الحفاظ على صلاحية التنفيذ لملف Bootstrap: $relativePath")
      }
    }
    linksToCreate.forEach { (linkRelative, sourceRelative) ->
      val link = File(prefix, linkRelative)
      val target = File(prefix, sourceRelative)
      link.parentFile?.mkdirs(); link.delete()
      try { android.system.Os.symlink(target.absolutePath, link.absolutePath) }
      catch (_: Throwable) { if (target.isFile) link.writeBytes(target.readBytes()) }
    }
    check(prefix.resolve("bin/sh").canExecute()) { "Bootstrap الرسمي لم يثبت shell: usr/bin/sh غير موجود أو غير قابل للتنفيذ" }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      check(termuxExecPreload().isFile) { "Bootstrap الرسمي لا يحتوي system-linker termux-exec المطلوب على Android 10+" }
    }
    listOf(
      "etc/apt/apt.conf.d", "etc/apt/sources.list.d", "etc/alternatives",
      "var/cache/apt/archives/partial", "var/lib/apt/lists/partial",
      "var/lib/dpkg/alternatives", "var/log"
    )
      .forEach { File(prefix, it).mkdirs() }
    val aptPrefix = prefix.absolutePath.replace("\\", "\\\\").replace("\"", "\\\"")
    aptConfigFile().writeText(
      """
      Dir "/";
      Dir::Etc "$aptPrefix/etc/apt";
      Dir::Etc::Main "$aptPrefix/etc/apt/apt.conf";
      Dir::Etc::Parts "$aptPrefix/etc/apt/apt.conf.d";
      Dir::Etc::sourcelist "$aptPrefix/etc/apt/sources.list";
      Dir::Etc::sourceparts "$aptPrefix/etc/apt/sources.list.d";
      Dir::State "$aptPrefix/var/lib/apt";
      Dir::State::status "$aptPrefix/var/lib/dpkg/status";
      Dir::State::lists "$aptPrefix/var/lib/apt/lists";
      Dir::Cache "$aptPrefix/var/cache/apt";
      Dir::Cache::archives "$aptPrefix/var/cache/apt/archives";
      Dir::Log "$aptPrefix/var/log/apt";
      Dir::Bin::dpkg "$aptPrefix/bin/dpkg";
      DPkg::Path "$aptPrefix/bin";
      """.trimIndent() + "\n",
      Charsets.UTF_8
    )
    File(prefix, "var/log/apt").mkdirs()
    val nanoPostinst = prefix.resolve("var/lib/dpkg/info/nano.postinst")
    if (nanoPostinst.isFile) {
      val script = nanoPostinst.readText(Charsets.UTF_8)
      val installCommand = "update-alternatives --install"
      if (script.contains(installCommand)) {
        val alternativesOptions = "update-alternatives --log '${prefix.absolutePath}/var/log/alternatives.log' " +
          "--admindir '${prefix.absolutePath}/var/lib/dpkg/alternatives' " +
          "--altdir '${prefix.absolutePath}/etc/alternatives' --install"
        nanoPostinst.writeText(script.replace(installCommand, alternativesOptions), Charsets.UTF_8)
      }
    }
    val secondStage = prefix.resolve("etc/termux/bootstrap/termux-bootstrap-second-stage.sh")
    check(secondStage.isFile) { "Bootstrap الرسمي لا يحتوي سكربت المرحلة الثانية" }
    val stageResult = runCommand("bash '${secondStage.absolutePath}'", workspace)
    if (stageResult.third != 0) {
      throw RuntimeInstallException(
        "فشلت تهيئة Bootstrap الرسمية (second-stage exit ${stageResult.third}): ${(stageResult.second + "\n" + stageResult.first).takeLast(2400)}"
      )
    }
    check(prefix.resolve("etc/termux/bootstrap/termux-bootstrap-second-stage.sh.lock").exists()) {
      "انتهى سكربت Bootstrap دون إنشاء علامة إكمال المرحلة الثانية"
    }
    File(root, MARKER).writeText("bootstrap=${url.substringAfterLast('/').substringBefore('?')}\ninstalledAt=${System.currentTimeMillis()}\n")
    staging.deleteRecursively()
    return count
  }

  private fun patchTextScript(file: File) {
    if (!file.isFile || file.length() > 2_000_000) return
    try {
      val bytes = file.readBytes()
      if (bytes.any { it == 0.toByte() }) return
      val text = bytes.toString(Charsets.UTF_8)
      if (text.startsWith("#!") || text.contains(TERMUX_PREFIX)) {
        file.writeText(text.replace(TERMUX_PREFIX, prefix.absolutePath))
      }
    } catch (_: Throwable) { }
  }
}
