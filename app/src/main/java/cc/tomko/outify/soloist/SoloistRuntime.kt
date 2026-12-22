package cc.tomko.outify.soloist

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import java.io.File

/**
 * Where Spotify Soloist and its runtime live, and how it is started.
 *
 * Adapted from Square (github.com/Lelonio/Square, GPL-3.0), see soloist/README.md.
 *
 * The runtime is Debian's glibc (loader, libc and the few libraries Soloist links),
 * adjusted for Android's app sandbox, plus libsqaudit/libsqguard (SIGSYS handling)
 * and libsqpulse (a minimal libpulse that hands the PCM to the app over a FIFO).
 * It ships in the APK as native libraries (`libsq*.so`), extracted to the native
 * library dir, the only place an app may run code from. Soloist itself is
 * downloaded from Spotify ([SoloistDownload]) and run from a memfd by libsqlaunch.
 */
object SoloistRuntime {
    private const val TAG = "SoloistRuntime"

    fun home(context: Context) = File(context.filesDir, "soloist")

    fun crossfadeFile(context: Context) = File(home(context), "xfade")

    fun binary(context: Context) = File(home(context), "soloist")

    private fun native(context: Context) = File(context.applicationInfo.nativeLibraryDir)

    /** Soloist is built for arm64 only: elsewhere the APK carries no runtime. */
    fun isSupported(context: Context): Boolean = File(native(context), "libsqlaunch.so").exists()

    private val LINKS = linkedMapOf(
        "ld-linux-aarch64.so.1" to "libsqld.so",
        "libc.so.6" to "libsqc.so",
        "libm.so.6" to "libsqm.so",
        "libpthread.so.0" to "libsqpthread.so",
        "libdl.so.2" to "libsqdl.so",
        "librt.so.1" to "libsqrt.so",
        "libgcc_s.so.1" to "libsqgcc.so",
        "libatomic.so.1" to "libsqatomic.so",
        "libpulse.so.0" to "libsqpulse.so",
    )

    /** Links the runtime libraries under glibc's names; returns Soloist's home dir. */
    fun install(context: Context): File {
        val dst = home(context).apply { mkdirs() }
        linkLibraries(context, dst)
        writeCertificates(dst)
        File(dst, "data").mkdirs()
        File(dst, "cache").mkdirs()
        return dst
    }

    private fun linkLibraries(context: Context, dst: File) {
        val native = native(context)
        val marker = File(dst, "runtime.version")
        val lib = File(dst, "lib")
        if (marker.exists() && marker.readText() == native.path && File(lib, "libc.so.6").exists()) return
        lib.deleteRecursively()
        lib.mkdirs()
        LINKS.forEach { (name, installed) ->
            runCatching { android.system.Os.symlink(File(native, installed).path, File(lib, name).path) }
                .onFailure { Log.w(TAG, "no link for $name: $it") }
        }
        marker.writeText(native.path)
    }

    /** Android's trusted roots as the single PEM bundle Soloist reads. */
    private fun writeCertificates(dst: File) {
        val out = File(dst, "ca.pem")
        val dirs = listOf(File("/apex/com.android.conscrypt/cacerts"), File("/system/etc/security/cacerts"))
        val source = dirs.firstOrNull { it.isDirectory && !it.list().isNullOrEmpty() } ?: return
        val newest = source.listFiles().orEmpty().maxOfOrNull { it.lastModified() } ?: 0
        if (out.exists() && out.length() > 0 && out.lastModified() >= newest) return
        val pem = StringBuilder()
        source.listFiles().orEmpty().sortedBy { it.name }.forEach { file ->
            val text = runCatching { file.readText() }.getOrNull() ?: return@forEach
            val begin = text.indexOf("-----BEGIN CERTIFICATE-----")
            val end = text.indexOf("-----END CERTIFICATE-----")
            if (begin >= 0 && end > begin) pem.append(text, begin, end + 25).append('\n')
        }
        if (pem.isNotEmpty()) out.writeText(pem.toString())
    }

    private const val KEY_ALIAS = "outify_soloist_key"

    private fun cipherKey(): javax.crypto.SecretKey {
        val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? javax.crypto.SecretKey)?.let { return it }
        return javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(
                android.security.keystore.KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                        android.security.keystore.KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
        }.generateKey()
    }

    /** The API key, encrypted with a hardware-backed Keystore key (file: 12-byte IV + ciphertext). */
    fun key(context: Context): String {
        val dir = home(context)
        val plain = File(dir, "key")
        val encrypted = File(dir, "key.enc")
        if (plain.exists()) { // migrate a key stored by an earlier version
            val legacy = plain.readText().trim()
            if (legacy.isNotEmpty()) setKey(context, legacy)
            plain.delete()
        }
        if (!encrypted.exists()) return ""
        return runCatching {
            val bytes = encrypted.readBytes()
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(javax.crypto.Cipher.DECRYPT_MODE, cipherKey(), javax.crypto.spec.GCMParameterSpec(128, bytes, 0, 12))
            }
            String(cipher.doFinal(bytes, 12, bytes.size - 12))
        }.getOrElse {
            Log.w(TAG, "stored key unreadable, asking for it again: $it")
            encrypted.delete()
            ""
        }
    }

    /** The user's own Soloist API key, encrypted and kept only in the app's private data. */
    fun setKey(context: Context, key: String) {
        val dir = home(context).apply { mkdirs() }
        File(dir, "key").delete()
        val file = File(dir, "key.enc")
        if (key.isBlank()) { file.delete(); return }
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(javax.crypto.Cipher.ENCRYPT_MODE, cipherKey())
        }
        file.writeBytes(cipher.iv + cipher.doFinal(key.trim().toByteArray()))
    }

    /** The launcher, which maps Soloist from a memfd, then glibc's loader on it. */
    fun command(context: Context, dir: File): List<String> {
        val native = native(context)
        return listOf(
            File(native, "libsqlaunch.so").path,
            File(dir, "soloist").path,
            File(native, "libsqld.so").path,
            "--library-path", File(dir, "lib").path,
            "@BIN",
        )
    }

    fun environment(context: Context, dir: File, env: MutableMap<String, String>) {
        val native = native(context)
        env["GLIBC_TUNABLES"] = "glibc.pthread.rseq=0"
        // Renamed for the launcher, which runs under Android's linker; see soloist/launch/src/main.rs.
        env["SQ_LD_AUDIT"] = File(native, "libsqaudit.so").path
        env["SQ_LD_PRELOAD"] = File(native, "libsqguard.so").path
        env["SSL_CERT_FILE"] = File(dir, "ca.pem").path
        env["HOME"] = dir.path
        env["TMPDIR"] = context.cacheDir.path
        env["SQUARE_XFADE_CONF"] = crossfadeFile(context).path
    }

    /** Name servers where the patched libc looks for them: `r` in the working dir. */
    fun writeResolver(context: Context, dir: File) {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val servers = runCatching {
            connectivity?.getLinkProperties(connectivity.activeNetwork)?.dnsServers
                ?.mapNotNull { it.hostAddress?.substringBefore('%') }
        }.getOrNull().orEmpty().ifEmpty { listOf("1.1.1.1", "1.0.0.1") }
        File(dir, "r").writeText(servers.joinToString("") { "nameserver $it\n" })
    }
}
