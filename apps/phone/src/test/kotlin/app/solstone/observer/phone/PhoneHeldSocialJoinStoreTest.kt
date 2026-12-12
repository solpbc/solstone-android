// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneHeldSocialJoinStoreTest {
    private val plcRef = "at:space/did:plc:ewvi7nxzyoun6zhxrhs64oiz/app.solstone.memory.shared/3lbq2zvzm6c2a"
    private val webRef = "at:space/did:web:spaces.example.test/app.solstone.memory.shared/3lbq2zvzm6c2a"
    private val webPortRef = "at:space/did:web:localhost%3A8080/app.solstone.memory.shared/key.with~all:of_-it"

    private fun tempFile(name: String = PhoneHeldSocialJoinStore.FILE_NAME) =
        Files.createTempDirectory("held-social-join-test").toFile().resolve(name)

    @Test
    fun savesAndReadsValidRefsDurablyAcrossInstances() {
        val file = tempFile()
        listOf(plcRef, webRef, webPortRef).forEach { ref ->
            val writer = PhoneHeldSocialJoinStore(file)
            assertTrue(writer.save(ref))
            val reader = PhoneHeldSocialJoinStore(file)
            assertEquals(ref, reader.read())
            assertEquals(socialJoinPathForSpaceRef(ref), reader.readPath())
            assertEquals(reader.readPath(), validSocialJoinPath(reader.readPath()))
        }
    }

    @Test
    fun ordinaryJournalOpenPathCannotOverwriteHeldSocialInvite() {
        val file = tempFile()
        val store = PhoneHeldSocialJoinStore(file)
        assertTrue(store.save(plcRef))

        assertFalse(store.savePath("/app/open/journal_token_012345"))
        assertFalse(store.savePath("/app/health"))
        assertFalse(store.savePath(null))
        assertFalse(store.save("not-a-space-ref"))

        assertEquals(plcRef, store.read())
    }

    @Test
    fun rejectsMalformedCorruptOversizedAndInvalidUtf8FilesOnRead() {
        val file = tempFile()
        val store = PhoneHeldSocialJoinStore(file)

        file.writeText("not-a-space-ref", Charsets.UTF_8)
        assertNull(store.read())
        assertNull(store.readPath())

        file.writeText("$plcRef\n", Charsets.UTF_8)
        assertNull(store.read())

        file.writeText("/app/open/some_token", Charsets.UTF_8)
        assertNull(store.read())

        file.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0xFD.toByte()))
        assertNull(store.read())

        file.writeBytes(ByteArray(3000) { 'a'.code.toByte() })
        assertNull(store.read())
    }

    @Test
    fun clearAndClearIfMatchesRespectNewerInvite() {
        val file = tempFile()
        val store = PhoneHeldSocialJoinStore(file)

        assertTrue(store.save(plcRef))
        assertTrue(store.save(webRef))

        assertEquals(HeldInviteClear.Mismatch, store.clearIfMatches(plcRef))
        assertEquals(webRef, store.read())

        assertEquals(HeldInviteClear.Cleared, store.clearIfMatches(webRef))
        assertNull(store.read())
        assertFalse(file.exists())

        assertTrue(store.save(plcRef))
        store.clear()
        assertNull(store.read())
        assertFalse(file.exists())
    }

    @Test
    fun failedReplacementAndDeletePreserveTheReadableInvite() {
        val file = tempFile()
        val store = PhoneHeldSocialJoinStore(file)
        val parent = file.parentFile!!
        try {
            assertTrue(parent.setWritable(false, false))
            org.junit.Assume.assumeFalse(parent.canWrite())
            assertFalse(store.save(webRef))
            assertNull(store.read())
            assertTrue(parent.setWritable(true))
            assertTrue(store.save(plcRef))
            assertTrue(parent.setWritable(false, false))
            assertFalse(store.save(webRef))
            assertEquals(HeldInviteClear.Failed, store.clearIfMatches(plcRef))
            assertTrue(PhoneHeldSocialJoinStore(file).read() == plcRef)
        } finally {
            assertTrue(parent.setWritable(true))
        }
        assertTrue(store.save(webRef))
        assertTrue(store.read() == webRef)
    }

    @Test
    fun absentIsAlreadyClearButUnreadableIsNot() {
        val file = tempFile()
        val store = PhoneHeldSocialJoinStore(file)
        assertEquals(HeldInviteClear.Cleared, store.clearIfMatches(plcRef))
        file.writeBytes(byteArrayOf(0xff.toByte()))
        assertEquals(HeldInviteClear.Failed, store.clearIfMatches(plcRef))
        assertTrue(file.isFile)
    }

    @Test
    fun toStringNeverRevealsSpaceRef() {
        val store = PhoneHeldSocialJoinStore(tempFile())
        assertTrue(store.save(plcRef))
        assertFalse(store.toString().contains(plcRef))
        assertFalse(store.toString().contains("ewvi7nxzyoun6zhxrhs64oiz"))

        val socialTarget = JournalSheetTarget.SocialJoin(plcRef)
        assertFalse(socialTarget.toString().contains(plcRef))
        assertFalse(socialTarget.toString().contains("ewvi7nxzyoun6zhxrhs64oiz"))

        val normalTarget = JournalSheetTarget.Normal(heldSpaceRef = plcRef)
        assertFalse(normalTarget.toString().contains(plcRef))
        assertFalse(normalTarget.toString().contains("ewvi7nxzyoun6zhxrhs64oiz"))
    }
}
