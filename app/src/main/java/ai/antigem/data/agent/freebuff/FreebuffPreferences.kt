package ai.antigem.data.agent.freebuff

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The Freebuff account on this phone.
 *
 * The API key is the account's credential, so it is never written in plain text:
 * [AccountKeyStore] seals it with an AES-256-GCM key that lives in Android
 * Keystore (the TEE / StrongBox where the phone has one), and only the sealed
 * blob (IV + ciphertext) is kept in SharedPreferences. The app can read the key
 * back to send it to the loopback bridge, which is the only place it goes; the
 * runtime host never writes it to disk, and nothing logs it.
 *
 * The account email is not a credential and is kept as-is so the account row can
 * show who is signed in.
 */
class FreebuffPreferences private constructor(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val keys = AccountKeyStore()

    private val _email = MutableStateFlow(prefs.getString(KEY_EMAIL, null))
    /** The signed-in account's email, when Freebuff reports one. */
    val email: StateFlow<String?> = _email.asStateFlow()

    private val _connected = MutableStateFlow(prefs.getBoolean(KEY_SIGNED_IN, false))
    /**
     * The Freebuff CLI on this phone reported a signed-in account. The session
     * itself lives in the CLI's own credential store (`~/.config/manicode`),
     * written by the browser sign-in; nothing secret is kept in this class.
     */
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val _selectedModelId = MutableStateFlow(prefs.getString(KEY_MODEL, "") ?: "")
    /** The catalog `key` of the chosen model ("" = the agent's own default). */
    val selectedModelId: StateFlow<String> = _selectedModelId.asStateFlow()

    private val _workspace = MutableStateFlow(prefs.getString(KEY_WORKSPACE, "") ?: "")
    /** The folder the Freebuff agent works in ("" = the bridge's default project folder). */
    val workspace: StateFlow<String> = _workspace.asStateFlow()

    private val _effort = MutableStateFlow(prefs.getString(KEY_EFFORT, "") ?: "")
    /** How much the engine spends on a turn: "lite", "normal", "max", or "" for its own default. */
    val effort: StateFlow<String> = _effort.asStateFlow()

    /** The stored API key, or null when no account is connected. */
    fun apiKey(): String? {
        val sealed = prefs.getString(KEY_API_KEY, null) ?: return null
        return keys.open(sealed)?.takeIf { it.isNotBlank() }
    }

    /** Records what the CLI's sign-in reported (the session stays in the CLI's own store). */
    fun setSignedIn(email: String?) {
        prefs.edit().putBoolean(KEY_SIGNED_IN, true).putString(KEY_EMAIL, email).apply()
        _email.value = email
        _connected.value = true
    }

    /** Stores a key that Freebuff already accepted. */
    fun connect(apiKey: String, email: String?) {
        val sealed = keys.seal(apiKey.trim())
        if (sealed == null) {
            Log.w(TAG, "could not seal the Freebuff key; the account was not saved")
            return
        }
        prefs.edit().putString(KEY_API_KEY, sealed).putString(KEY_EMAIL, email).apply()
        _email.value = email
        _connected.value = true
    }

    /** Forgets the account: the sealed key and the cached account are removed. */
    fun disconnect() {
        prefs.edit().remove(KEY_API_KEY).remove(KEY_EMAIL).remove(KEY_SIGNED_IN).apply()
        _email.value = null
        _connected.value = false
    }

    fun setSelectedModel(id: String) {
        prefs.edit().putString(KEY_MODEL, id).apply()
        _selectedModelId.value = id
    }

    fun setWorkspace(path: String) {
        prefs.edit().putString(KEY_WORKSPACE, path).apply()
        _workspace.value = path
    }

    /** One of [EFFORTS], or "" to leave the effort to the engine. */
    fun setEffort(value: String) {
        val cleaned = value.trim().lowercase().takeIf { it in EFFORTS } ?: ""
        prefs.edit().putString(KEY_EFFORT, cleaned).apply()
        _effort.value = cleaned
    }

    private class AccountKeyStore {
        private fun key(): SecretKey? = try {
            val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey ?: generate()
        } catch (e: Exception) {
            Log.w(TAG, "Android Keystore is unavailable: ${e.javaClass.simpleName}")
            null
        }

        private fun generate(): SecretKey? = try {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
            generator.init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            generator.generateKey()
        } catch (e: Exception) {
            Log.w(TAG, "could not create the account key: ${e.javaClass.simpleName}")
            null
        }

        /** `iv:ct` in Base64, or null when the key cannot be sealed. */
        fun seal(value: String): String? = try {
            val secret = key() ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secret)
            val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
                Base64.encodeToString(encrypted, Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w(TAG, "could not seal the account key: ${e.javaClass.simpleName}")
            null
        }

        fun open(sealed: String): String? = try {
            val secret = key() ?: return null
            val (ivPart, ctPart) = sealed.split(":", limit = 2).takeIf { it.size == 2 } ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                secret,
                GCMParameterSpec(128, Base64.decode(ivPart, Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(ctPart, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Exception) {
            // A key that can no longer be opened (a restored backup, a wiped
            // Keystore) is treated as no account rather than a crash.
            Log.w(TAG, "the stored account key cannot be opened: ${e.javaClass.simpleName}")
            null
        }
    }

    companion object {
        private const val TAG = "FreebuffAccount"
        private const val PREFS = "freebuff_prefs"
        private const val KEY_API_KEY = "api_key_sealed"
        private const val KEY_EMAIL = "account_email"
        private const val KEY_SIGNED_IN = "cli_signed_in"
        private const val KEY_MODEL = "selected_model"
        private const val KEY_WORKSPACE = "workspace"
        private const val KEY_EFFORT = "effort"
        /** The effort levels the runtime host accepts (its cost modes). */
        val EFFORTS = listOf("lite", "normal", "max")
        private const val KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "antigem_freebuff_account"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        @Volatile private var instance: FreebuffPreferences? = null

        /** What the settings page shows for the chosen effort. */
        fun effortLabel(value: String): String = when (value) {
            "lite" -> "Lite"
            "normal" -> "Normal"
            "max" -> "Max"
            else -> "Default"
        }

        fun get(context: Context): FreebuffPreferences =
            instance ?: synchronized(this) {
                instance ?: FreebuffPreferences(context).also { instance = it }
            }
    }
}
