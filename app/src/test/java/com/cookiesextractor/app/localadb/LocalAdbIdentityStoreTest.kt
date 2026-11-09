package com.cookiesextractor.app.localadb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** COK-48.2: identity storage behavior with a fake encryptor on a temp dir. */
class LocalAdbIdentityStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private class FakeEncryptor : IdentityEncryptor {
        var failOpen = false
        override fun seal(plain: ByteArray): ByteArray = plain.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()

        override fun open(sealed: ByteArray): ByteArray {
            if (failOpen) throw IdentityEncryptionException(RuntimeException("unreadable"))
            return sealed.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        }
    }

    private fun store() = FileLocalAdbIdentityStore(folder.newFolder(), FakeEncryptor())

    @Test
    fun loadWithoutStoredIdentityIsAbsent() {
        assertEquals(IdentityLoadResult.Absent, store().load())
    }

    @Test
    fun storeThenLoadRoundTripsTheIdentity() {
        val store = store()
        val identity = LocalAdbIdentity(byteArrayOf(1, 2, 3), "-----CERT-----")
        store.store(identity)
        val loaded = store.load()
        assertTrue(loaded is IdentityLoadResult.Present)
        assertEquals(identity, (loaded as IdentityLoadResult.Present).identity)
    }

    @Test
    fun unreadableCiphertextIsCorruptNotAbsent() {
        val dir = folder.newFolder()
        FileLocalAdbIdentityStore(dir, FakeEncryptor()).store(LocalAdbIdentity(byteArrayOf(1), "CERT"))
        val failing = FileLocalAdbIdentityStore(dir, FakeEncryptor().apply { failOpen = true })
        assertEquals(IdentityLoadResult.Corrupt, failing.load())
    }

    @Test
    fun garbageFileContentIsCorrupt() {
        val dir = folder.newFolder()
        val store = FileLocalAdbIdentityStore(dir, FakeEncryptor())
        dir.resolve("identity.bin").writeBytes(byteArrayOf(9, 9, 9))
        assertEquals(IdentityLoadResult.Corrupt, store.load())
    }

    @Test
    fun peerPinRoundTripsAndForgetClearsEverything() {
        val store = store()
        store.store(LocalAdbIdentity(byteArrayOf(4), "CERT"))
        store.storePeerPin("peer-xyz")
        assertEquals("peer-xyz", store.peerPin())
        store.forget()
        assertEquals(IdentityLoadResult.Absent, store.load())
        assertNull(store.peerPin())
    }

    @Test
    fun forgetOnEmptyStoreIsSafe() {
        val store = store()
        store.forget()
        assertEquals(IdentityLoadResult.Absent, store.load())
    }
}
