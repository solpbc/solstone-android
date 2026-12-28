// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import app.solstone.core.sources.EmissionSink
import app.solstone.core.sources.SourceCondition
import app.solstone.core.model.SilencedFact
import app.solstone.platform.fgs.CaptureForegroundType
import app.solstone.platform.fgs.PermissionStatus
import app.solstone.platform.fgs.capturePermission
import app.solstone.platform.fgs.capturePermissionGranted
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Something other than a source asks for the microphone and camera, for its own use. Allowing it says
 * nothing about audio or timed photos, so neither may turn on.
 */
class PermissionAskedElsewhereTest {
    private val asked = listOf("audio", "camera")
    private val types = linkedMapOf(
        "audio" to CaptureForegroundType.MICROPHONE,
        "location" to CaptureForegroundType.LOCATION,
        "camera" to CaptureForegroundType.CAMERA,
    )
    private val permissions = asked.map(::permissionOf)

    private inner class Launch(
        store: SourceWishStore,
        status: PermissionStatus = denied(),
        askedElsewhere: (String) -> Boolean = { false },
    ) {
        val fakes = types.mapValues { FakeSourceEngine(conditionValue = stopped()) }
        val f = fixture(permissionStatus = status).also { it.desiredStore.setDesiredOn(true) }
        val registry = SourceRegistry(
            f.controller,
            types.map { (id, type) ->
                SourceRegistration(id, fakes.getValue(id), { capturePermissionGranted(type, it) }, type)
            },
            MainPoster { it() },
            store,
            permissionAskedElsewhere = askedElsewhere,
        )

        init {
            registry.engines.forEach { it.start(EmissionSink { }) }
        }

        fun allow() {
            f.permissions.status = grantedPermissions()
            registry.onPermissionStatus(f.controller.refreshPermissions())
        }

        fun wish(id: String) = registry.snapshot().sources.single { it.sourceId == id }.wish
        fun starts(id: String) = fakes.getValue(id).startCalls
    }

    @Test
    fun aGrantAfterTheChoicesAreSavedTurnsNeitherOnNowOrAtTheNextStart() {
        val file = wishFile()
        val first = Launch(FileSourceWishStore(file))
        assertTrue(first.registry.expressOffBeforeAsking(permissions))
        assertEquals("audio\tOff\ncamera\tOff\n", file.readText())
        first.f.permissions.status = grantedPermissions().copy(locationGranted = false)
        first.registry.onPermissionStatus(first.f.controller.refreshPermissions())

        val second = Launch(FileSourceWishStore(file), grantedPermissions().copy(locationGranted = false))
        for (launch in listOf(first, second)) for (id in asked) {
            assertEquals(SourceWish.Off, launch.wish(id), id)
            assertEquals(0, launch.starts(id), id)
        }
        assertEquals("audio\tOff\ncamera\tOff\n", file.readText())

        second.registry.setWish("audio", SourceWish.On)
        assertEquals(1, second.starts("audio"), "the owner's own switch still turns it on")
        assertEquals("audio\tOn\ncamera\tOff\n", file.readText())
    }

    @Test
    fun onlyTheSourcesAskedAboutGetAnEntry() {
        val file = wishFile()
        val launch = Launch(FileSourceWishStore(file))
        assertTrue(launch.registry.expressOffBeforeAsking(listOf(permissionOf("camera"), "no.source.uses.this")))
        assertEquals("camera\tOff\n", file.readText())
    }

    @Test
    fun aPermissionNoSourceUsesNeedsNoEntry() {
        val file = wishFile()
        assertTrue(Launch(FileSourceWishStore(file)).registry.expressOffBeforeAsking(listOf("no.source.uses.this")))
        assertFalse(file.exists())
    }

    @Test
    fun aSavedChoiceIsKept() {
        val file = wishFile().apply { writeText("audio\tOn\ncamera\tOff\n") }
        val launch = Launch(FileSourceWishStore(file))
        assertTrue(launch.registry.expressOffBeforeAsking(permissions))
        assertEquals("audio\tOn\ncamera\tOff\n", file.readText())
        launch.allow()
        assertEquals(SourceWish.On, launch.wish("audio"))
        assertEquals(SourceWish.Off, launch.wish("camera"))
    }

    @Test
    fun aFailedSaveSaysNotToAsk() {
        val launch = Launch(FailingStore())
        assertFalse(launch.registry.expressOffBeforeAsking(permissions))
        asked.forEach { assertFalse(launch.registry.isWishExpressed(it), it) }
    }

    @Test
    fun aFileThatCannotBeReadSaysNotToAskAndLeavesWhatIsRunningAlone() {
        val file = wishFile().apply { mkdir() }
        val launch = Launch(FileSourceWishStore(file), grantedPermissions())
        assertFalse(launch.registry.expressOffBeforeAsking(permissions))
        assertTrue(file.isDirectory, "nothing is written over it")
        asked.forEach {
            assertEquals(SourceWish.On, launch.wish(it), it)
            assertEquals(1, launch.starts(it), it)
            assertEquals(0, launch.fakes.getValue(it).stopCalls, it)
        }
    }

    @Test
    fun aFileThatReadsAgainKeepsItsChoicesAndOnlyFillsTheGap() {
        val file = wishFile().apply { mkdir() }
        val launch = Launch(FileSourceWishStore(file))
        assertTrue(file.delete())
        file.writeText("audio\tOn\n")
        assertTrue(launch.registry.expressOffBeforeAsking(permissions))
        assertEquals("audio\tOn\ncamera\tOff\n", file.readText())
    }

    /** A build that asked without saving a choice first can hand over a grant. The update restarts the app. */
    @Test
    fun aGrantAnOlderBuildAskedForElsewhereStartsOff() {
        val file = wishFile()
        val launch = Launch(FileSourceWishStore(file), grantedPermissions(), askedElsewhere = { it == "audio" })
        assertEquals(SourceWish.Off, launch.wish("audio"))
        assertEquals(0, launch.starts("audio"))
        assertEquals(SourceWish.On, launch.wish("camera"), "nothing else asked for this one, so it was already on")
        assertEquals(1, launch.starts("camera"))
        assertEquals("audio\tOff\nlocation\tOn\ncamera\tOn\n", file.readText())
        launch.registry.setWish("audio", SourceWish.On)
        assertEquals(1, launch.starts("audio"), "the owner's own switch still turns it on")
    }

    @Test
    fun anOlderGrantNeverChangesASavedChoice() {
        val file = wishFile().apply { writeText("audio\tOn\n") }
        val launch = Launch(FileSourceWishStore(file), grantedPermissions(), askedElsewhere = { it in asked })
        assertEquals(SourceWish.On, launch.wish("audio"))
        assertEquals(1, launch.starts("audio"))
    }

    @Test
    fun anOlderGrantTurnsNothingOnWhenItCannotBeSaved() {
        val launch = Launch(FailingStore(), grantedPermissions(), askedElsewhere = { it in asked })
        asked.forEach {
            assertEquals(SourceWish.Off, launch.wish(it), it)
            assertEquals(0, launch.starts(it), it)
        }
    }

    /** It ran only because the file couldn't be read. Once it reads and has no entry, it stops. */
    @Test
    fun anOlderGrantStopsWhenAFileThatReadsAgainHasNoEntry() {
        val file = wishFile().apply { mkdir() }
        val launch = Launch(FileSourceWishStore(file), grantedPermissions(), askedElsewhere = { it == "audio" })
        assertEquals(1, launch.starts("audio"))
        assertTrue(file.delete())
        file.writeText("location\tOff\n")
        launch.registry.clearExpressedWish("camera")
        assertEquals(SourceWish.Off, launch.wish("audio"))
        assertEquals(1, launch.fakes.getValue("audio").stopCalls)
        assertTrue("audio\tOff\n" in file.readText())
    }

    private fun wishFile(): File = Files.createTempDirectory("asked-elsewhere").toFile().resolve("source-wishes")

    private fun permissionOf(id: String) = checkNotNull(capturePermission(types.getValue(id)))

    private fun denied() = grantedPermissions().copy(
        microphoneGranted = false,
        cameraGranted = false,
        locationGranted = false,
    )

    private fun stopped() = SourceCondition(
        desiredOn = true,
        running = false,
        available = true,
        needsAttention = false,
        paused = false,
        silenced = SilencedFact.NOT_SILENCED,
    )

    private class FailingStore : SourceWishStore {
        override fun read(): WishStoreState = WishStoreState.Absent
        override fun saveAll(wishes: Map<String, SourceWish>): WishSaveOutcome = WishSaveOutcome.OriginalIntact
    }
}
