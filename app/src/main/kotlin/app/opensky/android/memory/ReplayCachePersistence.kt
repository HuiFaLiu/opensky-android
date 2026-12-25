package app.opensky.android.memory

import app.opensky.core.ActionStep
import app.opensky.core.BatchGuardPolicy
import app.opensky.core.GoalTemplateNormalizer
import app.opensky.core.MobileAction
import app.opensky.core.PiiScrubber
import app.opensky.core.ReplayControlFingerprint
import app.opensky.core.RiskEffect
import app.opensky.core.TransitionEdge
import app.opensky.core.TransitionReplayCache
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Privacy gate protecting persisted replay transition caches from leaking
 * credentials, PII, phone numbers, risky actions, or literal chat bodies.
 */
object ReplayPrivacySanitizer {
    private val CN_PHONE_REGEX = Regex("""(?<!\d)1[3-9]\d{9}(?!\d)""")

    private val SENSITIVE_CHAT_PACKAGES = setOf(
        "com.tencent.mm",
        "com.tencent.mobileqq",
        "com.alibaba.android.rimet",
        "com.ss.android.lark",
        "com.whatsapp",
        "org.telegram.messenger"
    )

    fun isSafeToPersist(edge: TransitionEdge): Boolean {
        val step = edge.actionTemplate
        if (step.effect != RiskEffect.NONE || step.submit) {
            return false
        }

        val textFields = listOfNotNull(
            edge.normalizedGoalTemplate,
            step.text,
            edge.targetControlFingerprint?.text
        )
        for (text in textFields) {
            val scrub = PiiScrubber.scrub(text)
            if (scrub.blocked || scrub.matchedCategories.isNotEmpty()) {
                return false
            }
            if (CN_PHONE_REGEX.containsMatchIn(text)) {
                return false
            }
        }

        if (edge.packageName.lowercase() in SENSITIVE_CHAT_PACKAGES &&
            step.action == MobileAction.TYPE
        ) {
            if (step.text != GoalTemplateNormalizer.PARAM_TOKEN) {
                return false
            }
        }

        return true
    }

    fun sanitizeEdgesForDisk(edges: List<TransitionEdge>): List<TransitionEdge> =
        edges.filter { isSafeToPersist(it) }
}

/**
 * Persistence layer for [TransitionReplayCache].
 *
 * Uses a lossless Base64-framed UTF-8 line format (no Android `org.json` dependency)
 * with pluggable encryption callbacks or built-in AES-256-GCM helpers.
 *
 * SECURITY: The default no-op callbacks on this constructor exist ONLY for backward
 * compatibility with unit tests. Production callers MUST use [createEncrypted]
 * (Android Keystore AES-256-GCM) or [createWithKey] (JVM tests) so
 * `sora_transition_replay.dat` is never written as plaintext Base64.
 */
class ReplayCachePersistence(
    private val file: File,
    private val encryptFn: (ByteArray) -> ByteArray = { it },
    private val decryptFn: (ByteArray) -> ByteArray = { it }
) {
    fun save(cache: TransitionReplayCache): Int {
        val safeEdges = ReplayPrivacySanitizer.sanitizeEdgesForDisk(cache.snapshot())
        val payloadText = safeEdges.joinToString(separator = "\n") { serializeEdge(it) }
        val plainBytes = payloadText.toByteArray(Charsets.UTF_8)
        val encryptedBytes = encryptFn(plainBytes)

        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }

        val tmp = File(parent, "${file.name}.tmp")
        tmp.writeBytes(encryptedBytes)
        if (file.exists()) {
            file.delete()
        }
        if (!tmp.renameTo(file)) {
            file.writeBytes(tmp.readBytes())
            tmp.delete()
        }

        return safeEdges.size
    }

    fun loadInto(cache: TransitionReplayCache): Int {
        if (!file.exists()) {
            return 0
        }

        val plainBytes = try {
            val raw = file.readBytes()
            if (raw.isEmpty()) return 0
            decryptFn(raw)
        } catch (_: Exception) {
            return 0
        }

        val text = plainBytes.toString(Charsets.UTF_8)
        val validEdges = mutableListOf<TransitionEdge>()
        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            val parsed = parseEdgeLine(line) ?: continue
            if (ReplayPrivacySanitizer.isSafeToPersist(parsed)) {
                validEdges.add(parsed)
            }
        }

        cache.restore(validEdges)
        return validEdges.size
    }

    private fun serializeEdge(edge: TransitionEdge): String {
        val s = edge.actionTemplate
        val fp = edge.targetControlFingerprint
        val optionsEncoded = s.options.joinToString(separator = ",") { encodeRaw(it) }

        return listOf(
            FORMAT_VERSION,
            encodeRaw(edge.packageName),
            encodeRaw(edge.normalizedGoalTemplate),
            encodeRaw(edge.structuralUiSignature),
            s.action.name,
            s.x?.toString().orEmpty(),
            s.y?.toString().orEmpty(),
            s.x2?.toString().orEmpty(),
            s.y2?.toString().orEmpty(),
            s.w?.toString().orEmpty(),
            s.h?.toString().orEmpty(),
            s.dy?.toString().orEmpty(),
            encodeOpt(s.text),
            optionsEncoded,
            s.number?.toString().orEmpty(),
            s.submit.toString(),
            s.durationMs?.toString().orEmpty(),
            s.effect.name,
            encodeOpt(s.reason),
            encodeOpt(s.evidence),
            s.abortPolicy?.name.orEmpty(),
            s.scale?.toString().orEmpty(),
            if (fp != null) "1" else "0",
            encodeOpt(fp?.text),
            encodeOpt(fp?.role),
            encodeOpt(fp?.packageName),
            encodeOpt(edge.expectedNextSignature),
            encodeOpt(edge.parameterPlaceholder),
            edge.hitCount.toString(),
            edge.lastUsedEpochMs.toString()
        ).joinToString(separator = FIELD_SEPARATOR)
    }

    private fun parseEdgeLine(line: String): TransitionEdge? {
        return try {
            val parts = line.split(FIELD_SEPARATOR)
            if (parts.size != EXPECTED_FIELD_COUNT || parts[0] != FORMAT_VERSION) {
                return null
            }

            val packageName = decodeRaw(parts[1])
            val normalizedGoalTemplate = decodeRaw(parts[2])
            val structuralUiSignature = decodeRaw(parts[3])
            val action = MobileAction.valueOf(parts[4])

            val options = if (parts[13].isEmpty()) {
                emptyList()
            } else {
                parts[13].split(",").map { decodeRaw(it) }
            }

            val abortPolicy = parts[20].takeIf { it.isNotEmpty() }?.let { BatchGuardPolicy.valueOf(it) }

            val actionTemplate = ActionStep(
                action = action,
                x = parts[5].takeIf { it.isNotEmpty() }?.toInt(),
                y = parts[6].takeIf { it.isNotEmpty() }?.toInt(),
                x2 = parts[7].takeIf { it.isNotEmpty() }?.toInt(),
                y2 = parts[8].takeIf { it.isNotEmpty() }?.toInt(),
                w = parts[9].takeIf { it.isNotEmpty() }?.toInt(),
                h = parts[10].takeIf { it.isNotEmpty() }?.toInt(),
                dy = parts[11].takeIf { it.isNotEmpty() }?.toInt(),
                text = decodeOpt(parts[12]),
                options = options,
                number = parts[14].takeIf { it.isNotEmpty() }?.toInt(),
                submit = parts[15].toBooleanStrict(),
                durationMs = parts[16].takeIf { it.isNotEmpty() }?.toInt(),
                effect = RiskEffect.valueOf(parts[17]),
                reason = decodeOpt(parts[18]),
                evidence = decodeOpt(parts[19]),
                abortPolicy = abortPolicy,
                scale = parts[21].takeIf { it.isNotEmpty() }?.toFloat()
            )

            val fingerprint = when (parts[22]) {
                "1" -> ReplayControlFingerprint(
                    text = decodeOpt(parts[23]) ?: return null,
                    role = decodeOpt(parts[24]) ?: return null,
                    packageName = decodeOpt(parts[25]) ?: return null
                )
                "0" -> null
                else -> return null
            }

            TransitionEdge(
                packageName = packageName,
                normalizedGoalTemplate = normalizedGoalTemplate,
                structuralUiSignature = structuralUiSignature,
                actionTemplate = actionTemplate,
                targetControlFingerprint = fingerprint,
                expectedNextSignature = decodeOpt(parts[26]),
                parameterPlaceholder = decodeOpt(parts[27]),
                hitCount = parts[28].toInt(),
                lastUsedEpochMs = parts[29].toLong()
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun encodeRaw(value: String): String =
        Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun decodeRaw(encoded: String): String =
        String(Base64.getDecoder().decode(encoded), Charsets.UTF_8)

    private fun encodeOpt(value: String?): String =
        if (value == null) "" else OPT_PRESENT_PREFIX + encodeRaw(value)

    private fun decodeOpt(encoded: String): String? = when {
        encoded.isEmpty() -> null
        encoded.startsWith(OPT_PRESENT_PREFIX) -> decodeRaw(encoded.removePrefix(OPT_PRESENT_PREFIX))
        else -> throw IllegalArgumentException("Invalid optional field encoding")
    }

    companion object {
        private const val FORMAT_VERSION = "v1"
        private const val FIELD_SEPARATOR = "|"
        private const val OPT_PRESENT_PREFIX = "B:"
        private const val EXPECTED_FIELD_COUNT = 30

        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val AES_GCM_IV_BYTES = 12
        private const val AES_GCM_TAG_BITS = 128
        private const val AES_GCM_TAG_BYTES = AES_GCM_TAG_BITS / 8

        private val secureRandom = SecureRandom()

        /**
         * Encrypts [plain] using AES-GCM with a random 12-byte IV prepended
         * and a 128-bit authentication tag.
         */
        fun aesGcmEncrypt(plain: ByteArray, keyBytes: ByteArray): ByteArray {
            validateKeyBytes(keyBytes)
            val iv = ByteArray(AES_GCM_IV_BYTES)
            secureRandom.nextBytes(iv)

            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            val keySpec = SecretKeySpec(keyBytes, "AES")
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(AES_GCM_TAG_BITS, iv))
            val encrypted = cipher.doFinal(plain)

            val out = ByteArray(AES_GCM_IV_BYTES + encrypted.size)
            System.arraycopy(iv, 0, out, 0, AES_GCM_IV_BYTES)
            System.arraycopy(encrypted, 0, out, AES_GCM_IV_BYTES, encrypted.size)
            return out
        }

        /**
         * Decrypts a payload produced by [aesGcmEncrypt].
         */
        fun aesGcmDecrypt(cipher: ByteArray, keyBytes: ByteArray): ByteArray {
            validateKeyBytes(keyBytes)
            require(cipher.size >= AES_GCM_IV_BYTES + AES_GCM_TAG_BYTES) {
                "Ciphertext too short (${cipher.size} bytes)"
            }

            val iv = cipher.copyOfRange(0, AES_GCM_IV_BYTES)
            val encrypted = cipher.copyOfRange(AES_GCM_IV_BYTES, cipher.size)

            val jceCipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            val keySpec = SecretKeySpec(keyBytes, "AES")
            jceCipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(AES_GCM_TAG_BITS, iv))
            return jceCipher.doFinal(encrypted)
        }

        const val DEFAULT_KEY_ALIAS = "sora_replay_cache_aes_key"

        /**
         * Production factory backed by Android Keystore AES-256-GCM via [AndroidKeystoreCipher].
         * Ensures `sora_transition_replay.dat` is never persisted as plaintext Base64.
         */
        fun createEncrypted(
            file: File,
            keyAlias: String = DEFAULT_KEY_ALIAS
        ): ReplayCachePersistence {
            val cipher = AndroidKeystoreCipher(keyAlias = keyAlias)
            return ReplayCachePersistence(
                file = file,
                encryptFn = cipher::encrypt,
                decryptFn = cipher::decrypt
            )
        }

        /**
         * JVM test factory that wires [aesGcmEncrypt] and [aesGcmDecrypt] with an explicit key.
         */
        fun createWithKey(file: File, key: ByteArray): ReplayCachePersistence {
            validateKeyBytes(key)
            val keyCopy = key.copyOf()
            return ReplayCachePersistence(
                file = file,
                encryptFn = { plain -> aesGcmEncrypt(plain, keyCopy) },
                decryptFn = { cipher -> aesGcmDecrypt(cipher, keyCopy) }
            )
        }

        private fun validateKeyBytes(keyBytes: ByteArray) {
            require(keyBytes.size == 16 || keyBytes.size == 24 || keyBytes.size == 32) {
                "AES key must be 16, 24, or 32 bytes (got ${keyBytes.size})"
            }
        }
    }
}
