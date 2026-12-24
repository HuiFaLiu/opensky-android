package app.opensky.android

import app.opensky.android.memory.AesGcmEnvelopeCipher
import app.opensky.android.memory.MemoryStore
import app.opensky.core.FactKind
import app.opensky.core.MemorySource
import app.opensky.core.WriteCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class MemoryStoreV49Test {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun generateAes256Key(): SecretKey {
        val generator = KeyGenerator.getInstance("AES")
        generator.init(256)
        return generator.generateKey()
    }

    private fun newStoreFile(): File = File(tempFolder.newFolder(), "facts.enc")

    @Test
    fun encryptedFileOnDiskDoesNotContainPlaintextPreferences() {
        val storageFile = newStoreFile()
        val cipher = AesGcmEnvelopeCipher(generateAes256Key())
        val store = MemoryStore(storageFile, cipher)

        val outcome = store.rememberIfAllowed(
            candidate = WriteCandidate(
                predicate = "coffee.preference",
                objectValue = "冰美式少冰无糖",
                kind = FactKind.PREFERENCE,
                source = MemorySource.USER_EXPLICIT,
                rawText = "记住我喝冰美式少冰无糖"
            ),
            nowMs = 1_700_000_000_000L
        )
        assertTrue(outcome.accepted)
        assertTrue(storageFile.exists())

        val diskText = String(storageFile.readBytes(), Charsets.UTF_8)
        assertFalse("Plaintext preference leaked onto disk", diskText.contains("冰美式少冰无糖"))
        assertFalse("Plaintext predicate leaked onto disk", diskText.contains("coffee.preference"))
    }

    @Test
    fun reloadFromDiskDecryptsAndRestoresAllFacts() {
        val storageFile = newStoreFile()
        val key = generateAes256Key()
        val store1 = MemoryStore(storageFile, AesGcmEnvelopeCipher(key))

        val r1 = store1.ingestUserUtterance(
            utterance = "记住我喝拿铁少冰半糖",
            source = MemorySource.USER_EXPLICIT,
            nowMs = 1_700_000_000_100L
        )
        assertEquals(1, r1.size)
        assertTrue(r1.first().accepted)

        val r2 = store1.rememberIfAllowed(
            candidate = WriteCandidate(
                predicate = "user.alias",
                objectValue = "Alex",
                kind = FactKind.ALIAS,
                source = MemorySource.USER_EXPLICIT,
                rawText = "叫我 Alex"
            ),
            nowMs = 1_700_000_000_200L,
            pinned = true
        )
        assertTrue(r2.accepted)

        // Fresh instance reads from encrypted file on disk
        val store2 = MemoryStore(storageFile, AesGcmEnvelopeCipher(key))
        val active = store2.activeFacts()
        assertEquals(2, active.size)
        assertTrue(active.any { it.predicate == "coffee.preference" && it.objectValue.contains("拿铁") })
        val alias = active.firstOrNull { it.predicate == "user.alias" }
        assertNotNull(alias)
        assertEquals("Alex", alias?.objectValue)
        assertTrue(alias?.pinned == true)

        val md = store2.exportMarkdown()
        assertTrue(md.contains("Alex"))
        assertTrue(store2.exportRedactedJson().contains("Alex"))
    }

    @Test
    fun tamperedCiphertextFailsGracefullyWithoutCrashing() {
        val storageFile = newStoreFile()
        val key = generateAes256Key()
        val store1 = MemoryStore(storageFile, AesGcmEnvelopeCipher(key))

        val outcome = store1.rememberIfAllowed(
            candidate = WriteCandidate(
                predicate = "drink.sugar",
                objectValue = "无糖",
                kind = FactKind.PREFERENCE,
                source = MemorySource.USER_EXPLICIT,
                rawText = "记住我喝无糖"
            )
        )
        assertTrue(outcome.accepted)

        // Flip bytes in the GCM payload/tag
        val bytes = storageFile.readBytes()
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x5A).toByte()
        storageFile.writeBytes(bytes)

        // Must catch AEADBadTagException cleanly and start empty
        val store2 = MemoryStore(storageFile, AesGcmEnvelopeCipher(key))
        assertTrue(store2.activeFacts().isEmpty())
        assertTrue(store2.allFacts().isEmpty())
    }

    @Test
    fun forgetFactPersistsDeletionAcrossReload() {
        val storageFile = newStoreFile()
        val key = generateAes256Key()
        val store1 = MemoryStore(storageFile, AesGcmEnvelopeCipher(key))

        val first = store1.rememberIfAllowed(
            candidate = WriteCandidate(
                predicate = "coffee.preference",
                objectValue = "热美式",
                kind = FactKind.PREFERENCE,
                source = MemorySource.USER_EXPLICIT
            ),
            nowMs = 1_700_000_000_000L
        )
        val second = store1.rememberIfAllowed(
            candidate = WriteCandidate(
                predicate = "coffee.preference",
                objectValue = "冰拿铁",
                kind = FactKind.PREFERENCE,
                source = MemorySource.USER_EXPLICIT
            ),
            nowMs = 1_700_000_005_000L
        )
        val keep = store1.rememberIfAllowed(
            candidate = WriteCandidate(
                predicate = "user.alias",
                objectValue = "SoraFan",
                kind = FactKind.ALIAS,
                source = MemorySource.USER_EXPLICIT
            ),
            nowMs = 1_700_000_006_000L
        )
        assertTrue(first.accepted && second.accepted && keep.accepted)

        val removed = store1.forgetFact(second.fact!!.id)
        assertEquals(2, removed)

        val store2 = MemoryStore(storageFile, AesGcmEnvelopeCipher(key))
        assertEquals(1, store2.activeFacts().size)
        assertEquals("user.alias", store2.activeFacts().first().predicate)
        assertEquals(1, store2.allFacts().size)
    }

    @Test
    fun untrustedScreenAndPiiCandidatesAreRejectedBeforeTouchingDisk() {
        val storageFile = newStoreFile()
        val store = MemoryStore(storageFile, AesGcmEnvelopeCipher(generateAes256Key()))

        val untrusted = store.rememberIfAllowed(
            candidate = WriteCandidate(
                predicate = "coffee.preference",
                objectValue = "冰美式",
                kind = FactKind.PREFERENCE,
                source = MemorySource.UNTRUSTED_SCREEN,
                rawText = "记住我喜欢冰美式"
            )
        )
        assertFalse(untrusted.accepted)
        assertEquals("untrusted_screen_quarantine", untrusted.reason)
        assertFalse("Rejected untrusted write must not touch disk", storageFile.exists())

        val pii = store.rememberIfAllowed(
            candidate = WriteCandidate(
                predicate = "user.note",
                objectValue = "验证码 123456 银行卡 6222021234567890123",
                kind = FactKind.FACT,
                source = MemorySource.USER_EXPLICIT,
                rawText = "记住我的验证码 123456"
            )
        )
        assertFalse(pii.accepted)
        assertFalse("Rejected PII write must not touch disk", storageFile.exists())
        assertTrue(store.allFacts().isEmpty())
    }
}
