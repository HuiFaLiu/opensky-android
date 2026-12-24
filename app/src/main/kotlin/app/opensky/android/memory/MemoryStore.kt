package app.opensky.android.memory

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.opensky.core.MemoryFact
import app.opensky.core.MemoryGraph
import app.opensky.core.MemorySource
import app.opensky.core.MemoryWriteGate
import app.opensky.core.PiiScrubber
import app.opensky.core.PreferenceExtractor
import app.opensky.core.UpsertOutcome
import app.opensky.core.WriteCandidate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encryption strategy for at-rest protection of Sora's personal memory graph.
 */
interface EnvelopeCipher {
    fun encrypt(plaintext: ByteArray): ByteArray
    fun decrypt(ciphertext: ByteArray): ByteArray
    fun resetKey() {}
}

/**
 * Standard AES-256-GCM envelope cipher using a 12-byte random IV and 128-bit auth tag.
 * Wire layout: `[12-byte IV][ciphertext + 16-byte GCM auth tag]`.
 *
 * Usable both with Android Keystore keys and pure JVM unit tests.
 */
class AesGcmEnvelopeCipher(
    private val secretKey: SecretKey
) : EnvelopeCipher {

    private val secureRandom = SecureRandom()

    override fun encrypt(plaintext: ByteArray): ByteArray {
        val iv = ByteArray(IV_SIZE_BYTES)
        secureRandom.nextBytes(iv)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(TAG_SIZE_BITS, iv))
        val encrypted = cipher.doFinal(plaintext)

        val output = ByteArray(IV_SIZE_BYTES + encrypted.size)
        System.arraycopy(iv, 0, output, 0, IV_SIZE_BYTES)
        System.arraycopy(encrypted, 0, output, IV_SIZE_BYTES, encrypted.size)
        return output
    }

    override fun decrypt(ciphertext: ByteArray): ByteArray {
        require(ciphertext.size >= IV_SIZE_BYTES + TAG_SIZE_BYTES) {
            "Ciphertext too short (${ciphertext.size} bytes)"
        }

        val iv = ciphertext.copyOfRange(0, IV_SIZE_BYTES)
        val encrypted = ciphertext.copyOfRange(IV_SIZE_BYTES, ciphertext.size)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(TAG_SIZE_BITS, iv))
        return cipher.doFinal(encrypted)
    }

    companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_SIZE_BYTES = 12
        const val TAG_SIZE_BITS = 128
        const val TAG_SIZE_BYTES = TAG_SIZE_BITS / 8
    }
}

/**
 * Android Keystore-backed AES-256-GCM cipher.
 * Lazily retrieves or generates the master key under [keyAlias].
 */
class AndroidKeystoreCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : EnvelopeCipher {

    @Volatile
    private var delegate: AesGcmEnvelopeCipher? = null

    private fun getOrCreateDelegate(): AesGcmEnvelopeCipher {
        delegate?.let { return it }
        synchronized(this) {
            delegate?.let { return it }
            val key = loadOrCreateKey()
            return AesGcmEnvelopeCipher(key).also { delegate = it }
        }
    }

    private fun loadOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            // Allow AesGcmEnvelopeCipher to supply its own 12-byte SecureRandom IV.
            .setRandomizedEncryptionRequired(false)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    override fun encrypt(plaintext: ByteArray): ByteArray =
        getOrCreateDelegate().encrypt(plaintext)

    override fun decrypt(ciphertext: ByteArray): ByteArray =
        getOrCreateDelegate().decrypt(ciphertext)

    override fun resetKey() {
        synchronized(this) {
            delegate = null
            runCatching {
                val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                if (keyStore.containsAlias(keyAlias)) {
                    keyStore.deleteEntry(keyAlias)
                }
            }
        }
    }

    companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val DEFAULT_KEY_ALIAS = "sora_memory_master_key_v1"
    }
}

/**
 * Encrypted, thread-safe, atomically persisted store for Sora's personal memory graph.
 *
 * All candidate writes pass through [MemoryWriteGate.evaluate] before mutating the
 * in-memory [MemoryGraph] or touching disk.
 */
class MemoryStore(
    private val storageFile: File,
    private val cipher: EnvelopeCipher
) {

    constructor(context: Context) : this(
        storageFile = File(File(context.filesDir, DEFAULT_DIR_NAME), DEFAULT_FILE_NAME),
        cipher = AndroidKeystoreCipher()
    )

    private val graph = MemoryGraph()
    private val _activeFactsFlow = MutableStateFlow<List<MemoryFact>>(emptyList())
    val activeFactsFlow: StateFlow<List<MemoryFact>> = _activeFactsFlow.asStateFlow()

    init {
        loadFromDiskLocked()
        _activeFactsFlow.value = graph.activeFacts()
    }

    @Synchronized
    fun rememberIfAllowed(
        candidate: WriteCandidate,
        privacyDenylistPackages: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis(),
        pinned: Boolean = false
    ): UpsertOutcome {
        val decision = MemoryWriteGate.evaluate(candidate, privacyDenylistPackages)
        if (!decision.allowed) {
            return UpsertOutcome(
                accepted = false,
                fact = null,
                supersededFactId = null,
                reason = decision.reason
            )
        }

        val outcome = graph.upsert(
            subject = "user",
            predicate = candidate.predicate,
            objectValue = decision.scrubbedValue.ifBlank { candidate.objectValue },
            kind = candidate.kind,
            source = candidate.source,
            nowMs = nowMs,
            pinned = pinned,
            rawSnippet = PiiScrubber.redactForLog(candidate.rawText)
        )
        if (outcome.accepted) {
            persistLocked()
            _activeFactsFlow.value = graph.activeFacts()
        }
        return outcome
    }

    @Synchronized
    fun ingestUserUtterance(
        utterance: String,
        source: MemorySource = MemorySource.USER_EXPLICIT,
        privacyDenylistPackages: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis(),
        foregroundPackage: String = ""
    ): List<UpsertOutcome> {
        val extracted = PreferenceExtractor.extractFromUserUtterance(utterance, source)
        if (extracted.isEmpty()) return emptyList()

        val outcomes = extracted.map { pref ->
            rememberIfAllowed(
                candidate = WriteCandidate(
                    predicate = pref.predicate,
                    objectValue = pref.objectValue,
                    kind = pref.kind,
                    source = pref.source,
                    originPackage = foregroundPackage.ifBlank { null },
                    rawText = pref.rawText
                ),
                privacyDenylistPackages = privacyDenylistPackages,
                nowMs = nowMs
            )
        }
        if (outcomes.any { it.accepted }) {
            _activeFactsFlow.value = graph.activeFacts()
        }
        return outcomes
    }

    @Synchronized
    fun activeFacts(): List<MemoryFact> = graph.activeFacts()

    @Synchronized
    fun allFacts(): List<MemoryFact> = graph.allFacts()

    @Synchronized
    fun forgetFact(factId: String): Int {
        val removed = graph.forgetFactAndHistory(factId)
        if (removed > 0) {
            persistLocked()
            _activeFactsFlow.value = graph.activeFacts()
        }
        return removed
    }

    @Synchronized
    fun setPinned(factId: String, pinned: Boolean): Boolean {
        val updated = graph.setPinned(factId, pinned)
        if (updated) {
            persistLocked()
            _activeFactsFlow.value = graph.activeFacts()
        }
        return updated
    }

    @Synchronized
    fun clearAll() {
        graph.clearAll()
        runCatching { if (storageFile.exists()) storageFile.delete() }
        runCatching {
            val tmp = tempFileFor(storageFile)
            if (tmp.exists()) tmp.delete()
        }
        _activeFactsFlow.value = graph.activeFacts()
    }

    @Synchronized
    fun exportMarkdown(): String = graph.exportMarkdown()

    @Synchronized
    fun exportRedactedJson(): String {
        val array = JSONArray(graph.toJsonString())
        val redacted = JSONArray()
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            obj.put("subject", PiiScrubber.redactForLog(obj.optString("subject", "")))
            obj.put("predicate", PiiScrubber.redactForLog(obj.optString("predicate", "")))
            obj.put("objectValue", PiiScrubber.redactForLog(obj.optString("objectValue", "")))
            if (obj.has("rawSnippet")) {
                obj.put("rawSnippet", PiiScrubber.redactForLog(obj.optString("rawSnippet", "")))
            }
            redacted.put(obj)
        }
        return redacted.toString()
    }

    private fun loadFromDiskLocked() {
        if (!storageFile.exists() || !storageFile.isFile) return
        try {
            val ciphertext = storageFile.readBytes()
            if (ciphertext.isEmpty()) return
            val plaintext = cipher.decrypt(ciphertext)
            graph.loadFromJsonString(String(plaintext, Charsets.UTF_8))
        } catch (e: AEADBadTagException) {
            quarantineCorruptFileLocked()
        } catch (e: GeneralSecurityException) {
            quarantineCorruptFileLocked()
        } catch (e: IllegalArgumentException) {
            quarantineCorruptFileLocked()
        } catch (e: Exception) {
            quarantineCorruptFileLocked()
        }
    }

    private fun quarantineCorruptFileLocked() {
        val backupFile = File(storageFile.parentFile, "${storageFile.name}.corrupt.${System.currentTimeMillis()}")
        runCatching {
            if (!storageFile.renameTo(backupFile)) {
                backupFile.writeBytes(storageFile.readBytes())
                storageFile.delete()
            }
        }
        // Reset invalidated keystore entry (if any) and start empty on tampered/corrupt payload.
        runCatching { cipher.resetKey() }
        graph.clearAll()
    }

    private fun persistLocked() {
        val parent = storageFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val plaintext = graph.toJsonString().toByteArray(Charsets.UTF_8)
        val ciphertext = cipher.encrypt(plaintext)

        val tmp = tempFileFor(storageFile)
        tmp.writeBytes(ciphertext)
        if (storageFile.exists()) storageFile.delete()
        if (!tmp.renameTo(storageFile)) {
            storageFile.writeBytes(tmp.readBytes())
            tmp.delete()
        }
    }

    private fun tempFileFor(target: File): File =
        File(target.parentFile, "${target.name}.tmp")

    companion object {
        const val DEFAULT_DIR_NAME = "sora_memory"
        const val DEFAULT_FILE_NAME = "facts.enc"

        @Volatile
        private var sharedInstance: MemoryStore? = null

        fun shared(context: Context): MemoryStore {
            sharedInstance?.let { return it }
            val appCtx = context.applicationContext ?: context
            return synchronized(this) {
                sharedInstance ?: MemoryStore(appCtx).also { sharedInstance = it }
            }
        }

        internal fun resetSharedForTesting() {
            synchronized(this) { sharedInstance = null }
        }
    }
}
