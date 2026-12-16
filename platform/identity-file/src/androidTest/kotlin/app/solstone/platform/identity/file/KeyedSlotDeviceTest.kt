// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.identity.file

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.crypto.sha256
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import kotlin.test.*

@RunWith(AndroidJUnit4::class)
class KeyedSlotDeviceTest {
    @Test fun slotRequiresItsOwnNonExportableAliasAcrossReopen() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(context.packageName.endsWith(".test"))
        val root = context.noBackupFilesDir
        val target = File(root, "spl2.sealed")
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val other = "app.solstone.test.other"
        check(!target.exists() && !keys.containsAlias(KeyedSlot.ALIAS) && !keys.containsAlias(other))
        try {
            val first = KeyedSlot.open(context)
            val vacant = first.current()
            val leaf = byteArrayOf(3, 4)
            val staged = first.stage(vacant, KeyedMaterial(
                PublicIdentity("ba0305ce-1729-8fe9-8f35-9129d3342be6", byteArrayOf(1), leaf, byteArrayOf(2), sha256(leaf)),
                ByteArray(16) { 2 }, ByteArray(64) { 5 }, ByteArray(32) { 7 },
                listOf("10.1.1.1"), 7657, "", byteArrayOf(),
            ))
            val approved = first.change(staged, KeyedChange.Approve)
            val bytes = target.readBytes()
            val key = assertNotNull(keys.getKey(KeyedSlot.ALIAS, null))
            assertNull(key.encoded)
            val wrong = KeyedSlot(root, AndroidKeyStoreProtector(other))
            assertFailsWith<SlotUnavailable> { wrong.current() }
            assertContentEquals(bytes, target.readBytes())
            val reopened = KeyedSlot.open(context)
            assertEquals(approved.revision, reopened.current().revision)
            reopened.withProof(approved) { assertContentEquals(ByteArray(32) { 7 }, it.device) }
            keys.deleteEntry(KeyedSlot.ALIAS)
            val missing = KeyedSlot.open(context)
            assertFailsWith<SlotUnavailable> { missing.current() }
            assertFailsWith<SlotUnavailable> {
                missing.stage(vacant, KeyedMaterial(
                    checkNotNull(approved.identity), ByteArray(16), ByteArray(64), ByteArray(32),
                    listOf("10.1.1.1"), 7657, "", byteArrayOf(),
                ))
            }
            assertContentEquals(bytes, target.readBytes())
        } finally {
            target.delete()
            keys.deleteEntry(other)
            keys.deleteEntry(KeyedSlot.ALIAS)
        }
    }
}
