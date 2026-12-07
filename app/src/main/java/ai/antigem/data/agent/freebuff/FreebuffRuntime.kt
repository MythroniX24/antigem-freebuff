package ai.antigem.data.agent.freebuff

import android.content.Context
import android.util.Log
import ai.antigem.BuildConfig
import ai.antigem.data.local.LocalEnvironmentManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * The Freebuff runtime on this phone.
 *
 * The agent engine is the official `@codebuff/sdk` (Apache-2.0), run by Node.js.
 * The APK carries the whole host (`freebuff_host.zip`: its `src/` and the SDK's
 * `node_modules/`, all pure JavaScript + WebAssembly, so it runs on the phone's
 * CPU) and this object unpacks it into the app's files the first time Freebuff
 * is used. Node itself is a Termux package, installed with apt into the app's
 * own Linux environment when it is missing.
 *
 * Nothing here downloads code from anywhere: the host comes from the APK, and
 * Node comes from the same package repository the rest of the Linux
 * environment uses.
 */
object FreebuffRuntime {

    private const val TAG = "FreebuffRuntime"
    private const val ASSET = "freebuff_host.zip"
    private const val CLI_ASSET = "freebuff_cli.zip"
    private const val STAMP = ".installed"

    /** What an install attempt did: [ok] plus a line the settings page can show. */
    data class Result(val ok: Boolean, val message: String)

    /** The unpacked host (`src/index.mjs` lives here). Passed to the bridge as `--freebuff-host`. */
    fun hostDir(context: Context): File = File(context.filesDir, "freebuff/host")

    /** The Node.js the runtime runs on (`$PREFIX/bin/node` once the package is installed). */
    fun nodeBinary(context: Context): File =
        File(LocalEnvironmentManager.getBinDir(context), "node")

    /** `~/.antigem_freebuff`: the host's own state (session run states live under `sessions/`). */
    private fun rootDir(context: Context): File =
        File(LocalEnvironmentManager.getHomeDir(context), ".antigem_freebuff")

    /**
     * The installed Freebuff CLI package (`headless.js` lives here). It is the
     * official CLI's own source built with a headless entry, so it signs in
     * through the browser and opens the free session exactly as the TUI does.
     */
    fun cliDir(context: Context): File = File(rootDir(context), "cli")

    /** The CLI package is there and runnable. */
    fun isCliInstalled(context: Context): Boolean = File(cliDir(context), "headless.js").isFile

    /** The skills the agent may load; each one is `<name>/SKILL.md`. */
    fun skillsDir(context: Context): File = File(rootDir(context), "skills")

    /** The MCP servers the agent may use, in Claude Code's `{"mcpServers": {…}}` format. */
    fun mcpFile(context: Context): File = File(rootDir(context), "mcp.json")

    /** The host's entry point is there: the bridge can start it. */
    fun isInstalled(context: Context): Boolean = File(hostDir(context), "src/index.mjs").isFile

    /**
     * Unpacks [ASSET] into [hostDir]. An app update re-unpacks it (the stamp is
     * the build's version name), and a rebuilt host zip replaces it even when
     * the version name did not change (the stamp carries its digest too), so
     * the runtime always matches the APK.
     */
    suspend fun install(context: Context, force: Boolean = false): Result = withContext(Dispatchers.IO) {
        val target = hostDir(context)
        val stamp = File(target, STAMP)
        val wanted = hostStamp(context) ?: BuildConfig.VERSION_NAME
        if (!force && isInstalled(context) && stamp.isFile && stamp.readText().trim() == wanted) {
            return@withContext Result(true, "The Freebuff runtime is installed.")
        }
        try {
            val assets = runCatching { context.assets.list("")?.toList() }.getOrNull().orEmpty()
            if (ASSET !in assets) {
                return@withContext Result(
                    false,
                    "This build does not bundle the Freebuff runtime (assets/$ASSET is missing)."
                )
            }
            if (target.exists()) target.deleteRecursively()
            if (!target.mkdirs() && !target.isDirectory) {
                return@withContext Result(false, "Could not create ${target.absolutePath}.")
            }
            val root = target.canonicalFile
            var entries = 0
            context.assets.open(ASSET).use { input ->
                ZipInputStream(input.buffered(64 * 1024)).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        val out = File(target, entry.name)
                        // A zip entry may not escape the target folder.
                        if (out.canonicalPath != root.path &&
                            !out.canonicalPath.startsWith(root.path + File.separator)
                        ) {
                            zip.closeEntry()
                            continue
                        }
                        if (entry.isDirectory) {
                            out.mkdirs()
                        } else {
                            out.parentFile?.mkdirs()
                            out.outputStream().use { output -> zip.copyTo(output) }
                            entries++
                        }
                        zip.closeEntry()
                    }
                }
            }
            if (!isInstalled(context)) {
                return@withContext Result(
                    false,
                    "The bundled runtime is incomplete (src/index.mjs is missing after unpacking)."
                )
            }
            stamp.writeText(wanted)
            skillsDir(context).mkdirs()
            Log.d(TAG, "Freebuff runtime unpacked into ${target.absolutePath} ($entries files)")
            Result(true, "The Freebuff runtime is installed (${target.absolutePath}).")
        } catch (e: Exception) {
            Log.e(TAG, "unpacking the Freebuff runtime failed", e)
            Result(false, "Could not install the Freebuff runtime: ${e.message}")
        }
    }

    /** Installs Node.js into the app's Linux environment when it is missing (apt, once). */
    suspend fun ensureNode(context: Context, onLine: (String) -> Unit = {}): Result =
        withContext(Dispatchers.IO) {
            if (nodeBinary(context).isFile) {
                return@withContext Result(true, "Node.js is installed.")
            }
            if (!LocalEnvironmentManager.isInstalled(context)) {
                return@withContext Result(
                    false,
                    "Install the Linux environment first (Settings → Linux environment), then install the runtime again."
                )
            }
            val command = "apt-get update -q && DEBIAN_FRONTEND=noninteractive apt-get install -y -q " +
                "-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold nodejs"
            val result = LocalEnvironmentManager.executeCommand(
                command = command,
                context = context,
                timeoutSeconds = 900,
                onOutputLine = onLine
            )
            if (nodeBinary(context).isFile) {
                Result(true, "Node.js is installed.")
            } else {
                Result(
                    false,
                    "Node.js could not be installed (exit ${result.exitCode}): " +
                        result.output.takeLast(300).trim()
                )
            }
        }

    /**
     * The bundled CLI package's own fingerprint.
     *
     * The stamp used to be the app's version name, so rebuilding
     * `freebuff_cli.zip` without bumping `versionName` left the phone running
     * the previous bundle — including a bundle that still sent its session
     * calls to the old host. Hashing the asset means any rebuilt package is
     * installed on the next app start, with nothing to remember to bump.
     */
    private fun assetDigest(context: Context, name: String): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        context.assets.open(name).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }.getOrNull()

    /** The stamp the bundled host should carry on this build. */
    private fun hostStamp(context: Context): String? {
        val digest = assetDigest(context, ASSET)?.take(16) ?: return null
        return "${BuildConfig.VERSION_NAME}:$digest"
    }

    /** The stamp the bundled CLI should carry on this build. */
    private fun cliStamp(context: Context): String? {
        val digest = assetDigest(context, CLI_ASSET)?.take(16) ?: return null
        return "${BuildConfig.VERSION_NAME}:$digest"
    }

    /**
     * The stamp files on disk next to the values this build expects, for the
     * debug console: a mismatch is why a phone keeps running an old package.
     */
    fun stamps(context: Context): String {
        fun mark(file: File) = runCatching { file.takeIf { it.isFile }?.readText()?.trim() }.getOrNull() ?: "none"
        val hostMark = mark(File(hostDir(context), STAMP))
        val cliMark = mark(File(cliDir(context), STAMP))
        val wantedHost = runCatching { hostStamp(context) }.getOrNull() ?: "unavailable"
        val wantedCli = runCatching { cliStamp(context) }.getOrNull() ?: "unavailable"
        return "host installed=$hostMark expected=$wantedHost; cli installed=$cliMark expected=$wantedCli"
    }

    /** The installed Node.js version (`v22.x`), or null when it cannot be run. */
    suspend fun nodeVersion(context: Context): String? = withContext(Dispatchers.IO) {
        val binary = nodeBinary(context)
        if (!binary.isFile) return@withContext null
        runCatching {
            val process = ProcessBuilder(binary.absolutePath, "--version")
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val finished = process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            if (!finished) null
            else output.lineSequence().firstOrNull { it.startsWith("v") }
                ?: output.take(40).ifBlank { null }
        }.getOrNull()
    }

    /**
     * Both packages are installed and carry this build's stamps.
     *
     * Without this, a rebuilt `freebuff_host.zip` (or CLI) only reached the
     * phone when the user tapped "Reinstall / update runtime": the host stamp
     * used to be the version name alone, so shipping a host fix needed a
     * version bump nobody would remember.
     */
    fun isUpToDate(context: Context): Boolean {
        val hostMark = File(hostDir(context), STAMP)
        if (!isInstalled(context) || !hostMark.isFile) return false
        if (hostMark.readText().trim() != hostStamp(context)) return false
        val cliMark = File(cliDir(context), STAMP)
        if (!isCliInstalled(context) || !cliMark.isFile) return false
        return cliMark.readText().trim() == cliStamp(context)
    }

    /**
     * Unpacks the Freebuff CLI package into [cliDir]. The stamp carries the
     * bundled package's digest, so a rebuilt CLI replaces the installed one
     * even when the app's version name did not change.
     */
    suspend fun installCli(context: Context, force: Boolean = false): Result = withContext(Dispatchers.IO) {
        val target = cliDir(context)
        val stamp = File(target, STAMP)
        val wanted = cliStamp(context) ?: "${BuildConfig.VERSION_NAME}:missing"
        if (!force && isCliInstalled(context) && stamp.isFile && stamp.readText().trim() == wanted) {
            return@withContext Result(true, "The Freebuff CLI is installed.")
        }
        try {
            val assets = runCatching { context.assets.list("")?.toList() }.getOrNull().orEmpty()
            if (CLI_ASSET in assets) {
                if (target.exists()) target.deleteRecursively()
                if (!target.mkdirs() && !target.isDirectory) {
                    return@withContext Result(false, "Could not create ${target.absolutePath}.")
                }
                val root = target.canonicalFile
                context.assets.open(CLI_ASSET).use { input ->
                    ZipInputStream(input.buffered(64 * 1024)).use { zip ->
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            val out = File(target, entry.name)
                            if (out.canonicalPath != root.path &&
                                !out.canonicalPath.startsWith(root.path + File.separator)
                            ) {
                                zip.closeEntry()
                                continue
                            }
                            if (entry.isDirectory) {
                                out.mkdirs()
                            } else {
                                out.parentFile?.mkdirs()
                                out.outputStream().use { output -> zip.copyTo(output) }
                            }
                            zip.closeEntry()
                        }
                    }
                }
            }
            if (!isCliInstalled(context)) {
                return@withContext Result(
                    false,
                    "This build does not bundle the Freebuff CLI (assets/$CLI_ASSET is missing)."
                )
            }
            stamp.writeText(wanted)
            Log.d(TAG, "Freebuff CLI unpacked into ${target.absolutePath} ($wanted)")
            Result(true, "The Freebuff CLI is installed (${target.absolutePath}).")
        } catch (e: Exception) {
            Log.e(TAG, "unpacking the Freebuff CLI failed", e)
            Result(false, "Could not install the Freebuff CLI: ${e.message}")
        }
    }

    /** Unpacks the host and the CLI package, then makes sure Node.js is there. */
    suspend fun ensure(context: Context, force: Boolean = false, onLine: (String) -> Unit = {}): Result {
        val host = install(context, force)
        if (!host.ok) return host
        val cli = installCli(context, force)
        if (!cli.ok) return cli
        val node = ensureNode(context, onLine)
        if (!node.ok) return node
        skillsDir(context).mkdirs()
        return Result(true, "The Freebuff runtime is ready (Node.js + freebuff_host + Freebuff CLI).")
    }

    /** The skill names in [skillsDir] (one folder per skill with a SKILL.md). */
    fun skillNames(context: Context): List<String> = runCatching {
        skillsDir(context).listFiles()
            ?.filter { it.isDirectory && File(it, "SKILL.md").isFile }
            ?.map { it.name }
            ?.sorted()
            .orEmpty()
    }.getOrDefault(emptyList())
}
