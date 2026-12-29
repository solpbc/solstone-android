// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.folders

import android.provider.DocumentsContract.Document
import app.solstone.core.folders.FolderScreenshotCache
import app.solstone.core.folders.ImmediateDirClass
import app.solstone.core.folders.NativeSoftwarePackageClassifier
import app.solstone.core.folders.PackageHit
import app.solstone.core.folders.SoftwarePackageClassifier
import app.solstone.core.folders.SoftwarePackageDetectorException
import app.solstone.core.folders.WalkOutcome
import app.solstone.core.screenshots.PrivateScreens
import app.solstone.platform.foldersync.FolderDocument
import app.solstone.platform.foldersync.FolderFile
import app.solstone.platform.foldersync.IncompleteFolderListing
import java.nio.file.Files
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val WALK_TREE_URI =
    "content://com.android.externalstorage.documents/tree/primary%3AProj"

private val WALK_MINIMAL_PNG = byteArrayOf(
    0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
    0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(),
    0x89.toByte(), 0x00, 0x00, 0x00, 0x0D, 0x49, 0x44, 0x41,
    0x54, 0x78, 0x9C.toByte(), 0x63, 0x60, 0xF8.toByte(), 0xCF.toByte(), 0xC0.toByte(),
    0xF0.toByte(), 0x1F, 0x00, 0x05, 0x00, 0x01, 0xFF.toByte(), 0x89.toByte(),
    0x99.toByte(), 0x3D, 0x1D, 0x00, 0x00, 0x00, 0x00, 0x49,
    0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
)

private class InMemorySafTree {
    private val childrenByDir = LinkedHashMap<String, MutableList<FolderDocument>>()
    private val dirs = HashSet<String>().apply { add("root") }

    fun ensureDir(relPath: String, flags: Int = 0): String {
        if (relPath.isEmpty()) return "root"
        val parts = relPath.split('/')
        var parentId = "root"
        var cur = ""
        for (i in parts.indices) {
            val seg = parts[i]
            cur = if (cur.isEmpty()) seg else "$cur/$seg"
            val docId = "dir:$cur"
            if (dirs.add(docId)) {
                val docFlags = if (i == parts.lastIndex) flags else 0
                childrenByDir.getOrPut(parentId) { ArrayList() }.add(
                    FolderDocument(
                        file = FolderFile(docId, null, 1_795_689_000_000L),
                        name = seg,
                        directory = true,
                        flags = docFlags,
                    ),
                )
            }
            parentId = docId
        }
        return parentId
    }

    fun addFile(relPath: String, sizeBytes: Long, modifiedMs: Long = 1_795_689_000_000L, flags: Int = 0) {
        val slash = relPath.lastIndexOf('/')
        val parentRel = if (slash >= 0) relPath.substring(0, slash) else ""
        val name = if (slash >= 0) relPath.substring(slash + 1) else relPath
        val parentId = ensureDir(parentRel)
        childrenByDir.getOrPut(parentId) { ArrayList() }.add(
            FolderDocument(
                file = FolderFile("file:$relPath", sizeBytes, modifiedMs),
                name = name,
                directory = false,
                flags = flags,
            ),
        )
    }

    fun addRawChild(parentId: String, doc: FolderDocument) {
        childrenByDir.getOrPut(parentId) { ArrayList() }.add(doc)
    }

    fun childrenOf(docId: String): List<FolderDocument> = childrenByDir[docId].orEmpty()
}

class AndroidFolderWalkSoftwarePackagesTest {

    @Test
    fun stage1And2ExcludePhaseAEmptyAndTier2BeforeScreenshotProbesWithNegativeTwins() {
        val tree = InMemorySafTree()
        tree.addFile("owner.png", WALK_MINIMAL_PNG.size.toLong())
        tree.addFile("owner_cloud.png", WALK_MINIMAL_PNG.size.toLong(), flags = Document.FLAG_VIRTUAL_DOCUMENT)
        tree.addFile("owner.md", 12L)
        // Blank-named directory must be rejected by isValidRelativePath rather than flattening into root.
        tree.addRawChild("root", FolderDocument(FolderFile("dir:blank", null, 1_795_689_000_000L), "", true, 0))
        tree.addRawChild("dir:blank", FolderDocument(FolderFile("file:leaked.md", 8L, 1_795_689_000_000L), "leaked.md", false, 0))
        // Phase A shown package with an image inside.
        tree.addFile("app/package.json", 20L)
        tree.addFile("app/node_modules/pkg/index.js", 20L)
        tree.addFile("app/node_modules/pkg/shot.png", WALK_MINIMAL_PNG.size.toLong())
        // Phase A silent cache.
        tree.addFile("app/__pycache__/m.cpython-312.pyc", 16L)
        // Bare empty package directory (must serialize with flags=1, no trailing slash).
        tree.ensureDir("empty_app/node_modules")
        // Phase B Tier-2 SDK with both local and cloud-placeholder images inside.
        for (i in 0 until 12) {
            tree.addFile("sdk/bin/tool$i", 16L)
            tree.addFile("sdk/lib/lib$i.so", 16L)
            tree.addFile("sdk/include/h$i.h", 16L)
        }
        tree.addFile("sdk/include/diagram.png", WALK_MINIMAL_PNG.size.toLong())
        tree.addFile("sdk/include/cloud_diagram.png", WALK_MINIMAL_PNG.size.toLong(), flags = Document.FLAG_VIRTUAL_DOCUMENT)

        val psDir = Files.createTempDirectory("sw-walk-ps-").toFile().apply { deleteOnExit() }
        val privateScreens = PrivateScreens(psDir).apply {
            begin("span-1", 1_000L, 1, ZoneId.of("UTC"))
        }

        // OFF: Stage 1 + Stage 2 exclude app/node_modules, app/__pycache__, empty_app/node_modules,
        // and Tier-2 sdk BEFORE Stage 3 invokes detectScreenshot.
        val probedOff = ArrayList<String>()
        val outcomeOff = walkDocumentTree(
            treeUri = WALK_TREE_URI,
            rootId = "root",
            isLocalExternal = true,
            includeSoftwarePackages = false,
            classifier = NativeSoftwarePackageClassifier,
            screenshotCache = FolderScreenshotCache(null),
            shouldStop = { false },
            checkCanceled = {},
            listChildren = tree::childrenOf,
            detectScreenshot = { _, relPath ->
                probedOff.add(relPath)
                false
            },
            readScreenshotBytes = { _, _ -> WALK_MINIMAL_PNG },
            logError = { _, _ -> },
            privateScreensOverride = privateScreens,
        )
        val okOff = assertIs<WalkOutcome.Ok>(outcomeOff)
        assertEquals(listOf("app/node_modules", "sdk"), okOff.excludedPackages)
        assertEquals(listOf("app/__pycache__", "empty_app/node_modules"), okOff.silentExcludedPackages)
        assertEquals(
            listOf("app/__pycache__", "app/node_modules", "empty_app/node_modules", "sdk"),
            okOff.retirePackages,
        )
        // Negative twin 1: owner.png IS probed while ZERO files inside app/node_modules/ or sdk/ are probed.
        assertTrue("owner.png" in probedOff, "outside owner.png must be probed by Stage 3")
        assertTrue(probedOff.none { it.startsWith("app/node_modules/") }, "Phase-A package image must never be probed")
        assertTrue(probedOff.none { it.startsWith("sdk/") }, "Phase-B Tier-2 SDK image must never be probed")
        assertTrue(okOff.files.none { it.relPath.startsWith("app/node_modules/") || it.relPath.startsWith("sdk/") })
        assertTrue(okOff.files.none { it.relPath == "leaked.md" }, "blank-named dir must not flatten into root")
        assertEquals(listOf("owner_cloud.png"), okOff.photoPlaceholders.map { it.relPath })

        // Negative twin 2: includeSoftwarePackages == true DOES probe both package images and exposes cloud placeholder.
        val probedOn = ArrayList<String>()
        val outcomeOn = walkDocumentTree(
            treeUri = WALK_TREE_URI,
            rootId = "root",
            isLocalExternal = true,
            includeSoftwarePackages = true,
            classifier = NativeSoftwarePackageClassifier,
            screenshotCache = FolderScreenshotCache(null),
            shouldStop = { false },
            checkCanceled = {},
            listChildren = tree::childrenOf,
            detectScreenshot = { _, relPath ->
                probedOn.add(relPath)
                false
            },
            readScreenshotBytes = { _, _ -> WALK_MINIMAL_PNG },
            logError = { _, _ -> },
            privateScreensOverride = privateScreens,
        )
        val okOn = assertIs<WalkOutcome.Ok>(outcomeOn)
        assertTrue(okOn.excludedPackages.isEmpty())
        assertTrue("app/node_modules/pkg/shot.png" in probedOn)
        assertTrue("sdk/include/diagram.png" in probedOn)
        assertEquals(
            setOf("owner_cloud.png", "sdk/include/cloud_diagram.png"),
            okOn.photoPlaceholders.mapTo(HashSet()) { it.relPath },
        )
    }

    @Test
    fun midListingErrorDetectorFailureLoggingAndBlockedSubdirDrop() {
        // 1. Mid-listing IncompleteFolderListing returns WalkOutcome.Unreadable.
        val failingTree = InMemorySafTree().apply {
            addFile("owner.md", 8L)
            ensureDir("sub")
        }
        val unreadable = walkDocumentTree(
            treeUri = WALK_TREE_URI,
            rootId = "root",
            isLocalExternal = true,
            includeSoftwarePackages = false,
            classifier = NativeSoftwarePackageClassifier,
            screenshotCache = FolderScreenshotCache(null),
            shouldStop = { false },
            checkCanceled = {},
            listChildren = { docId ->
                if (docId == "dir:sub") throw IncompleteFolderListing()
                failingTree.childrenOf(docId)
            },
            detectScreenshot = { _, _ -> false },
            readScreenshotBytes = { _, _ -> null },
            logError = { _, _ -> },
            privateScreensOverride = null,
        )
        assertEquals(WalkOutcome.Unreadable, unreadable)

        // 2. SoftwarePackageDetectorException logs explicitly and fails closed with WalkOutcome.DetectorError.
        val loggedErrors = ArrayList<Pair<String, Throwable>>()
        val throwingClassifier = object : SoftwarePackageClassifier {
            override fun classifyImmediateDir(
                dirName: String,
                childDirs: List<String>,
                childFiles: List<String>,
                siblingDirs: List<String>,
                siblingFiles: List<String>,
            ): ImmediateDirClass = throw SoftwarePackageDetectorException("corrupt native response")

            override fun detectTreePackages(
                filePaths: List<String>,
                emptyDirs: List<String>,
            ): List<PackageHit> = emptyList()
        }
        val errOutcome = walkDocumentTree(
            treeUri = WALK_TREE_URI,
            rootId = "root",
            isLocalExternal = true,
            includeSoftwarePackages = false,
            classifier = throwingClassifier,
            screenshotCache = FolderScreenshotCache(null),
            shouldStop = { false },
            checkCanceled = {},
            listChildren = failingTree::childrenOf,
            detectScreenshot = { _, _ -> false },
            readScreenshotBytes = { _, _ -> null },
            logError = { msg, err -> loggedErrors.add(msg to err) },
            privateScreensOverride = null,
        )
        assertEquals(WalkOutcome.DetectorError, errOutcome)
        assertEquals(1, loggedErrors.size)
        assertIs<SoftwarePackageDetectorException>(loggedErrors.single().second)

        // 3. Virtual/partial subdir under a Tier-2 candidate adds bare prefix to unreachablePrefixes and drops hit.
        val partialSdkTree = InMemorySafTree()
        for (i in 0 until 12) {
            partialSdkTree.addFile("sdk/bin/tool$i", 16L)
            partialSdkTree.addFile("sdk/lib/lib$i.so", 16L)
            partialSdkTree.addFile("sdk/include/h$i.h", 16L)
        }
        partialSdkTree.ensureDir("sdk/blocked", flags = Document.FLAG_PARTIAL)
        val partialOutcome = assertIs<WalkOutcome.Ok>(
            walkDocumentTree(
                treeUri = WALK_TREE_URI,
                rootId = "root",
                isLocalExternal = true,
                includeSoftwarePackages = false,
                classifier = NativeSoftwarePackageClassifier,
                screenshotCache = FolderScreenshotCache(null),
                shouldStop = { false },
                checkCanceled = {},
                listChildren = partialSdkTree::childrenOf,
                detectScreenshot = { _, _ -> false },
                readScreenshotBytes = { _, _ -> null },
                logError = { _, _ -> },
                privateScreensOverride = null,
            ),
        )
        assertTrue("sdk/blocked" in partialOutcome.unreachablePrefixes)
        assertTrue(!partialOutcome.complete, "walk with unreachablePrefixes must set complete = false")
        assertTrue(partialOutcome.excludedPackages.isEmpty(), "Tier-2 hit overlapping blocked subdir must be dropped")
    }

    @Test
    fun walkDocumentTreePassesSiblingsOnlyForSiblingDependentDirsWithExactRustParity() {
        val tree = InMemorySafTree()
        // Populate parent root with 40 sibling files and 10 non-matching dirs
        for (i in 0 until 40) {
            tree.addFile("doc_$i.md", 16L)
        }
        // Add marker files that trigger sibling-dependent rules in Rust match_tier1
        tree.addFile("Cargo.toml", 16L)
        tree.addFile("Podfile", 16L)
        tree.addFile("Cartfile", 16L)
        tree.addFile("build.gradle.kts", 16L)
        tree.addFile("go.mod", 16L)
        tree.addFile("app.csproj", 16L)
        tree.addFile("mix.exs", 16L)
        tree.addFile("Game.uproject", 16L)
        tree.addFile("packages.config", 16L)
        tree.ensureDir("Assets")
        tree.ensureDir("ProjectSettings")

        // Non-matching normal directories beside all those siblings
        val nonMatching = listOf("docs", "notes", "photos", "src", "DerivedData")
        for (dir in nonMatching) {
            tree.addFile("$dir/item.txt", 12L)
        }

        // All 12 sibling-dependent directories in mixed case
        val siblingDependentMixed = listOf(
            "Pods",
            "Carthage",
            "TARGET",
            "Build",
            "Vendor",
            "OBJ",
            "_Build",
            "Deps",
            "Library",
            "Intermediate",
            "DerivedDataCache",
            "Packages",
        )
        for (dir in siblingDependentMixed) {
            tree.addFile("$dir/inner.txt", 12L)
        }

        val observedSiblings = LinkedHashMap<String, Pair<List<String>, List<String>>>()
        var totalMarshaledSiblingStrings = 0
        val recordingClassifier = object : SoftwarePackageClassifier {
            override fun classifyImmediateDir(
                dirName: String,
                childDirs: List<String>,
                childFiles: List<String>,
                siblingDirs: List<String>,
                siblingFiles: List<String>,
            ): ImmediateDirClass {
                observedSiblings[dirName] = siblingDirs to siblingFiles
                totalMarshaledSiblingStrings += siblingDirs.size + siblingFiles.size
                return NativeSoftwarePackageClassifier.classifyImmediateDir(
                    dirName, childDirs, childFiles, siblingDirs, siblingFiles,
                )
            }

            override fun detectTreePackages(
                filePaths: List<String>,
                emptyDirs: List<String>,
            ): List<PackageHit> = NativeSoftwarePackageClassifier.detectTreePackages(filePaths, emptyDirs)
        }

        val outcome = assertIs<WalkOutcome.Ok>(
            walkDocumentTree(
                treeUri = WALK_TREE_URI,
                rootId = "root",
                isLocalExternal = true,
                includeSoftwarePackages = false,
                classifier = recordingClassifier,
                screenshotCache = FolderScreenshotCache(null),
                shouldStop = { false },
                checkCanceled = {},
                listChildren = tree::childrenOf,
                detectScreenshot = { _, _ -> false },
                readScreenshotBytes = { _, _ -> null },
                logError = { _, _ -> },
                privateScreensOverride = null,
            ),
        )

        // Non-matching dirs MUST receive 0 sibling strings
        for (dir in nonMatching) {
            val (sDirs, sFiles) = requireNotNull(observedSiblings[dir]) { "missing classify call for $dir" }
            assertTrue(sDirs.isEmpty(), "$dir should receive 0 siblingDirs, got ${sDirs.size}")
            assertTrue(sFiles.isEmpty(), "$dir should receive 0 siblingFiles, got ${sFiles.size}")
        }

        // All 12 sibling-dependent dirs MUST receive full parent sibling lists
        for (dir in siblingDependentMixed) {
            val (sDirs, sFiles) = requireNotNull(observedSiblings[dir]) { "missing classify call for $dir" }
            assertTrue(sDirs.isNotEmpty(), "$dir must receive parent siblingDirs")
            assertTrue(sFiles.size >= 49, "$dir must receive full parent siblingFiles, got ${sFiles.size}")
        }

        // Verify parity: Rust still detects all sibling-dependent packages (e.g. Pods, Carthage, Vendor, OBJ, _Build, Deps, Library, Intermediate, DerivedDataCache, Packages)
        for (expectedExcluded in listOf("Pods", "Carthage", "OBJ", "_Build", "Deps", "Library", "Intermediate", "DerivedDataCache", "Packages")) {
            assertTrue(expectedExcluded in outcome.excludedPackages, "$expectedExcluded must still be excluded: ${outcome.excludedPackages}")
        }
        assertTrue(totalMarshaledSiblingStrings > 0)
    }
}
