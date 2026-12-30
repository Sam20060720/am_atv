package dev.amatv.integration

import org.junit.Assert.*
import org.junit.Test

/** The same contract as the preferences store, without Android. */
internal class MemoryLookupStore(vararg saved: Pair<String, String>) : LookupStore {
    val values = mutableMapOf(*saved)
    override fun read(key: String): String? = values[key]
    override fun write(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
}

class LookupStoreTest {
    @Test fun oneCiphertextIsDecryptedOnceUntilItChangesOrIsRemoved() {
        val decrypted = mutableListOf<String>()
        val memo = DecryptionMemo { decrypted += it; "plain-$it" }
        repeat(3) { assertEquals("plain-a", memo.read("user", "a")) }
        assertEquals("plain-b", memo.read("user", "b"))
        assertNull(memo.read("user", null))
        assertEquals("plain-b", memo.read("user", "b"))
        assertEquals(listOf("a", "b", "b"), decrypted)
    }

    @Test fun aFailedDecryptionIsTriedAgainAndNeverServesTheOldAnswer() {
        var broken = false
        val memo = DecryptionMemo { if (broken) error("Keystore unavailable") else "plain-$it" }
        assertEquals("plain-a", memo.read("user", "a"))
        broken = true
        assertTrue(runCatching { memo.read("user", "b") }.isFailure)
        broken = false
        assertEquals("plain-b", memo.read("user", "b"))
    }
}
