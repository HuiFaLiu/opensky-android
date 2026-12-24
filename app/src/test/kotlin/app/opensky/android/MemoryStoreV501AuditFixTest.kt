package app.opensky.android

import app.opensky.android.memory.AesGcmEnvelopeCipher
import app.opensky.android.memory.MemoryStore
import app.opensky.core.FactKind
import app.opensky.core.MemorySource
import app.opensky.core.WriteCandidate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MemoryStoreV501AuditFixTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        MemoryStore.resetSharedForTesting()
    }

    @After
    fun tearDown() {
        MemoryStore.resetSharedForTesting()
    }

    private fun generateAes256Key(): SecretKey {
        val generator = KeyGenerator.getInstance("AES")
        generator.init(256)
        return generator.generateKey()
    }

    private fun newStoreFile(): File = File(tempFolder.newFolder(), MemoryStore.DEFAULT_FILE_NAME)

    @Test
    fun sharedSingletonPreventsSplitBrainAndResurrectAfterDelete() {
        val app = RuntimeEnvironment.getApplication()
        val ref1 = MemoryStore.shared(app)
        val ref2 = MemoryStore.shared(app.baseContext ?: app)
        assertSame("MemoryStore.shared must return the same singleton instance", ref1, ref2)

        // Verify reactive activeFactsFlow + no resurrect-after-delete with encrypted file persistence
        val storageFile = newStoreFile()
        val key = generateAes256Key()
        val store = MemoryStore(storageFile, AesGcmEnvelopeCipher(key))
        assertTrue(store.activeFactsFlow.value.isEmpty())

        val first = store.rememberIfAllowed(
            candidate = WriteCandidate(
                predicate = "coffee.preference",
                objectValue = "冰美式",
                kind = FactKind.PREFERENCE,
                source = MemorySource.USER_EXPLICIT,
                rawText = "记住我喝冰美式"
            ),
            nowMs = 1_700_000_000_000L
        )
        assertTrue(first.accepted)
        assertEquals(1, store.activeFactsFlow.value.size)
        assertEquals("冰美式", store.activeFactsFlow.value.first().objectValue)

        val second = store.rememberIfAllowed(
            candidate = WriteCandidate(
                predicate = "user.alias",
                objectValue = "Kai",
                kind = FactKind.ALIAS,
                source = MemorySource.USER_EXPLICIT,
                rawText = "叫我 Kai"
            ),
            nowMs = 1_700_000_001_000L
        )
        assertTrue(second.accepted)
        assertEquals(2, store.activeFactsFlow.value.size)

        // Forget coffee preference and confirm activeFactsFlow updates immediately
        val removed = store.forgetFact(first.fact!!.id)
        assertEquals(1, removed)
        assertEquals(1, store.activeFactsFlow.value.size)
        assertEquals("user.alias", store.activeFactsFlow.value.first().predicate)

        // Toggle pin and verify flow emits updated pin state
        assertTrue(store.setPinned(second.fact!!.id, true))
        assertTrue(store.activeFactsFlow.value.first().pinned)

        // Subsequent unrelated write must not resurrect forgotten fact
        val third = store.rememberIfAllowed(
            candidate = WriteCandidate(
                predicate = "tea.preference",
                objectValue = "乌龙茶",
                kind = FactKind.PREFERENCE,
                source = MemorySource.USER_EXPLICIT,
                rawText = "记住我喝乌龙茶"
            ),
            nowMs = 1_700_000_002_000L
        )
        assertTrue(third.accepted)
        val reloaded = MemoryStore(storageFile, AesGcmEnvelopeCipher(key))
        assertEquals(2, reloaded.activeFacts().size)
        assertFalse(reloaded.activeFacts().any { it.predicate == "coffee.preference" })

        // Clear all wipes memory, disk, and activeFactsFlow
        store.clearAll()
        assertTrue(store.activeFactsFlow.value.isEmpty())
        assertTrue(store.allFacts().isEmpty())
        assertFalse(storageFile.exists())

        val afterClearWrite = store.rememberIfAllowed(
            candidate = WriteCandidate(
                predicate = "music.genre",
                objectValue = "爵士",
                kind = FactKind.PREFERENCE,
                source = MemorySource.USER_EXPLICIT,
                rawText = "记住我喜欢爵士"
            ),
            nowMs = 1_700_000_003_000L
        )
        assertTrue(afterClearWrite.accepted)
        val reloadedAfterClear = MemoryStore(storageFile, AesGcmEnvelopeCipher(key))
        assertEquals(1, reloadedAfterClear.activeFacts().size)
        assertEquals("music.genre", reloadedAfterClear.activeFacts().first().predicate)
    }

    @Test
    fun ingestUserUtteranceEnforcesPrivacyDenylistWhenForegroundPackagePassed() {
        val storageFile = newStoreFile()
        val store = MemoryStore(storageFile, AesGcmEnvelopeCipher(generateAes256Key()))
        val denylist = setOf("com.example.bank", "com.secret.wallet")

        val blocked = store.ingestUserUtterance(
            utterance = "记住我喝冰拿铁无糖",
            source = MemorySource.USER_EXPLICIT,
            privacyDenylistPackages = denylist,
            nowMs = 1_700_000_010_000L,
            foregroundPackage = "com.example.bank"
        )
        assertTrue("Expected at least one extracted candidate", blocked.isNotEmpty())
        assertTrue(blocked.all { !it.accepted && it.reason == "privacy_denylist_package" })
        assertTrue(store.activeFacts().isEmpty())
        assertTrue(store.activeFactsFlow.value.isEmpty())
        assertFalse("Denylisted package must not write to disk", storageFile.exists())

        val allowed = store.ingestUserUtterance(
            utterance = "记住我喝冰拿铁无糖",
            source = MemorySource.USER_EXPLICIT,
            privacyDenylistPackages = denylist,
            nowMs = 1_700_000_011_000L,
            foregroundPackage = "com.example.coffee"
        )
        assertEquals(1, allowed.size)
        assertTrue(allowed.first().accepted)
        assertEquals(1, store.activeFacts().size)
        assertEquals(1, store.activeFactsFlow.value.size)
        assertTrue(storageFile.exists())
    }

    @Test
    fun corruptOrWrongKeyFactsEncTriggersSelfHealingBackupAndAllowsFreshWrites() {
        val storageFile = newStoreFile()
        val parentDir = storageFile.parentFile!!
        val originalKey = generateAes256Key()
        val wrongKey = generateAes256Key()

        val initialStore = MemoryStore(storageFile, AesGcmEnvelopeCipher(originalKey))
        val initialWrite = initialStore.rememberIfAllowed(
            candidate = WriteCandidate(
                predicate = "coffee.preference",
                objectValue = "热美式",
                kind = FactKind.PREFERENCE,
                source = MemorySource.USER_EXPLICIT,
                rawText = "记住我喝热美式"
            ),
            nowMs = 1_700_000_020_000L
        )
        assertTrue(initialWrite.accepted)
        assertTrue(storageFile.exists())

        // Opening with wrong key triggers AEADBadTagException self-healing + backup
        val healedStore = MemoryStore(storageFile, AesGcmEnvelopeCipher(wrongKey))
        assertTrue(healedStore.activeFacts().isEmpty())
        assertTrue(healedStore.activeFactsFlow.value.isEmpty())
        assertTrue(healedStore.allFacts().isEmpty())

        val backups = parentDir.listFiles { file ->
            file.name.startsWith("${MemoryStore.DEFAULT_FILE_NAME}.corrupt.")
        }
        assertNotNull(backups)
        assertTrue("Expected corrupt backup file after wrong-key decryption failure", backups!!.isNotEmpty())
        assertFalse("Original corrupt facts.enc should be moved out of the way", storageFile.exists())

        // New encrypted writes succeed and reload cleanly with the active key
        val freshWrite = healedStore.rememberIfAllowed(
            candidate = WriteCandidate(
                predicate = "user.alias",
                objectValue = "SoraUser",
                kind = FactKind.ALIAS,
                source = MemorySource.USER_EXPLICIT,
                rawText = "叫我 SoraUser"
            ),
            nowMs = 1_700_000_021_000L
        )
        assertTrue(freshWrite.accepted)
        assertEquals(1, healedStore.activeFactsFlow.value.size)

        val reloaded = MemoryStore(storageFile, AesGcmEnvelopeCipher(wrongKey))
        assertEquals(1, reloaded.activeFacts().size)
        assertEquals("SoraUser", reloaded.activeFacts().first().objectValue)
    }
}
