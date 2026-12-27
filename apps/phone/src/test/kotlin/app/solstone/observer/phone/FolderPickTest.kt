// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import kotlin.test.Test
import kotlin.test.assertEquals

class FolderPickTest {
    private fun pick(picked: String?, regrantFolderId: String?): List<String> = buildList {
        onFolderPicked(picked, regrantFolderId, add = { add("add $it") }, regrant = { id, tree -> add("regrant $id $tree") })
    }

    @Test
    fun aCancelledPickerChangesNothing() {
        assertEquals(emptyList<String>(), pick(null, "notes"))
        assertEquals(emptyList<String>(), pick(null, null))
    }

    @Test
    fun aPickIsForTheFolderThatAsked() {
        assertEquals(listOf("regrant notes tree"), pick("tree", "notes"))
        assertEquals(listOf("add tree"), pick("tree", null))
    }
}
