// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.tilehost

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class TileHostFoundationTest {
    @Test
    fun aQueuedReplyRechecksItsHostAndSessionOnDelivery() {
        val closed = AtomicBoolean(false)
        var admitted = true
        val delivered = mutableListOf<String>()
        val success = tileReply(closed, { admitted }) { delivered += "stale data" }
        val error = tileReply(closed, { admitted }) { delivered += "stale error" }
        admitted = false
        error.run()
        closed.set(true)
        admitted = true
        success.run()
        tileReply(AtomicBoolean(false), { admitted }) { delivered += "replacement" }.run()
        assertEquals(listOf("replacement"), delivered)
    }

    @Test
    fun proxyAdmissionRequiresTheCurrentOpeningsOwnAcknowledgement() {
        val gate = TileProxyGate()
        gate.prepare(false) { error("unsupported") }()
        gate.requireReady(false)
        assertFailsWith<TileHostException> { gate.requireReady(true) }

        lateinit var late: java.util.concurrent.CompletableFuture<Unit>
        assertFailsWith<java.util.concurrent.TimeoutException> { gate.prepare(true, 0) { late = it } }
        assertFailsWith<java.util.concurrent.ExecutionException> {
            gate.prepare(true) { it.completeExceptionally(IllegalStateException()) }
        }
        gate.prepare(true) { it.complete(Unit) }
        // The old activity finished before it could accept the acknowledgement.
        assertFailsWith<TileHostException> { gate.requireReady(true) }
        val accept = gate.prepare(true) {
            late.complete(Unit)
            assertFalse(it.isDone)
            assertFailsWith<TileHostException> { gate.requireReady(true) }
            it.complete(Unit)
        }
        assertFailsWith<TileHostException> { gate.requireReady(true) }
        accept()
        gate.requireReady(true)
        gate.prepare(true) { error("already installed") }()
    }

    @Test
    fun webViewMajorParsesQualifiedVersionsAndRefusesMalformed() {
        assertEquals(152, SolstoneTileHost.parseWebViewMajorVersion("152.0.0.0"))
        assertEquals(157, SolstoneTileHost.parseWebViewMajorVersion("157.0.8103.50"))
        assertEquals(151, SolstoneTileHost.parseWebViewMajorVersion("151.0.0.0"))
        assertNull(SolstoneTileHost.parseWebViewMajorVersion(null))
        assertNull(SolstoneTileHost.parseWebViewMajorVersion(""))
        assertNull(SolstoneTileHost.parseWebViewMajorVersion("malformed"))
        assertNull(SolstoneTileHost.parseWebViewMajorVersion("nope.1"))
    }

    @Test
    fun platformShortfallNamesThePartThatIsTooOld() {
        assertEquals("android", SolstoneTileHost.platformShortfall(29, "157.0.0.0"))
        assertEquals("android", SolstoneTileHost.platformShortfall(29, "151.0.0.0"))
        assertEquals("webview", SolstoneTileHost.platformShortfall(30, "151.0.0.0"))
        assertEquals("webview", SolstoneTileHost.platformShortfall(36, null))
        assertNull(SolstoneTileHost.platformShortfall(30, "152.0.0.0"))
        assertFalse(SolstoneTileHost.platformAdmits(30, "151.0.0.0"))
        assertTrue(SolstoneTileHost.platformAdmits(30, "152.0.0.0"))
    }

    @Test
    fun gateStatusShortfallPicksTheNotice() {
        fun status(api: Int = 36, major: Int = 157, sockets: Boolean = true, profiles: Boolean = true) = TileProcessGateStatus(
            apiLevel = api, processName = "app.solstone.phone:tile", isTileProcess = true,
            inet4SocketDenied = sockets, inet4Errno = "EACCES", inet6SocketDenied = sockets, inet6Errno = "EACCES",
            webViewPackage = "com.google.android.webview", webViewVersion = "$major.0.0.0", webViewMajor = major,
            multiProfileSupported = profiles, proxyOverrideSupported = true, webMessageListenerSupported = true,
            documentStartSupported = true,
        )
        assertNull(status().shortfall())
        assertEquals("android", status(api = 29).shortfall())
        assertEquals("webview", status(major = 151).shortfall())
        assertEquals("webview", status(profiles = false).shortfall())
        assertEquals("other", status(sockets = false).shortfall())
    }

    @Test
    fun processGateRefusesOldSdkAndOldWebView() {
        assertFalse(SolstoneTileHost.isProcessGateSatisfied(26, "157.0.8103.50"))
        assertFalse(SolstoneTileHost.isProcessGateSatisfied(29, "152.0.0.0"))
        assertFalse(SolstoneTileHost.isProcessGateSatisfied(30, "151.0.0.0"))
        assertFalse(SolstoneTileHost.isProcessGateSatisfied(36, null))
        assertFalse(SolstoneTileHost.isProcessGateSatisfied(36, "malformed"))
        assertTrue(SolstoneTileHost.isProcessGateSatisfied(30, "152.0.0.0"))
        assertTrue(SolstoneTileHost.isProcessGateSatisfied(36, "157.0.8103.50"))
        assertTrue(SolstoneTileHost.isProcessGateSatisfied(37, "157.0.8103.50"))
    }

    @Test
    fun cidV1AcceptsRawAndDrislAndRejectsTamperOrMismatch() {
        val bytes = "tile-bytes".toByteArray()
        val raw = TilePackage.computeCidV1(0x55, bytes)
        val drisl = TilePackage.computeCidV1(0x71, bytes)
        assertTrue(TilePackage.verifyCidV1(raw, bytes, allowDrisl = false))
        assertTrue(TilePackage.verifyCidV1(drisl, bytes, allowDrisl = true))
        assertFalse(TilePackage.verifyCidV1(drisl, bytes, allowDrisl = false))
        assertFalse(TilePackage.verifyCidV1(raw, bytes + byteArrayOf(1), allowDrisl = false))

        val manifest = "manifest".toByteArray()
        val manifestCid = TilePackage.computeCidV1(0x71, manifest)
        val body = "<p>ok</p>".toByteArray()
        val bodyCid = TilePackage.computeCidV1(0x55, body)
        val loaded = TilePackage.fromVerifiedInputs(
            manifest,
            manifestCid,
            listOf(TilePackageInput("/", "text/html; charset=utf-8", body, bodyCid)),
        )
        assertEquals(manifestCid, loaded.manifestCid)
        assertEquals(bodyCid, loaded.get("/")?.cid)

        val mismatch = assertFailsWith<TileHostException> {
            TilePackage.fromVerifiedInputs(
                manifest,
                TilePackage.computeCidV1(0x71, "other".toByteArray()),
                listOf(TilePackageInput("/", "text/html", body, bodyCid)),
            )
        }
        assertEquals("bad_manifest_cid", mismatch.code)

        val tamperedBlob = assertFailsWith<TileHostException> {
            TilePackage.fromVerifiedInputs(
                manifest,
                manifestCid,
                listOf(TilePackageInput("/", "text/html", body + byteArrayOf(9), bodyCid)),
            )
        }
        assertEquals("bad_blob_cid", tamperedBlob.code)
    }

    @Test
    fun pathsRejectTraversalReservedAndInvalidForms() {
        val rejected = listOf(
            "/../secret",
            "/foo/../bar",
            "/./here",
            "/a/../../b",
            "relative",
            "/has?query",
            "/has#fragment",
            "/has\\backslash",
            "/has\u0000null",
            "/double//slash",
            "/.well-known/web-tiles/data.js",
            "/.well-known/web-tiles/solstone.js",
            "/.WELL-KNOWN/web-tiles/solstone.js",
            "/.WELL-KNOWN/web-tiles/pin-store.js",
        )
        for (path in rejected) {
            val error = assertFailsWith<TileHostException>("path $path") {
                TilePackage.validatePath(path)
            }
            if (path.lowercase().startsWith(TilePackage.WELL_KNOWN_PREFIX)) {
                assertEquals("reserved_well_known", error.code, "path $path")
            } else {
                assertEquals("invalid_path", error.code, "path $path")
            }
        }
        TilePackage.validatePath("/")
        TilePackage.validatePath("/index.html")
    }

    @Test
    fun extraCspRejectsControlsAndReportingAndKeepsAValidPolicy() {
        for (bad in listOf("script-src 'self'\r", "script-src 'self'\n", "script-src 'self'\u0000")) {
            val error = assertFailsWith<TileHostException> { TilePackage.validateExtraCsp(bad) }
            assertEquals("bad_csp", error.code)
        }
        for (bad in listOf(
            "report-uri https://example.invalid",
            "default-src 'none'; report-to csp-group",
            "script-src 'self'; Report-URI https://example.invalid",
        )) {
            val error = assertFailsWith<TileHostException> { TilePackage.validateExtraCsp(bad) }
            assertEquals("forbidden_csp_reporting", error.code)
        }
        assertNull(TilePackage.validateExtraCsp(null))
        assertNull(TilePackage.validateExtraCsp("   "))
        assertEquals("script-src 'self'", TilePackage.validateExtraCsp("  script-src 'self'  "))
    }

    @Test
    fun hostCspAndResponseHeadersStayClosed() {
        assertTrue(SolstoneTileHost.HOST_CSP.contains("script-src 'self' 'unsafe-inline'"))
        assertTrue(SolstoneTileHost.HOST_CSP.contains("worker-src 'none'"))
        val headers = SolstoneTileHost.synthesizedHeaders("text/html; charset=utf-8", null)
        assertEquals("(response-origin)", headers["Connection-Allowlist"])
        assertEquals("no-referrer", headers["Referrer-Policy"])
        assertEquals("off", headers["X-DNS-Prefetch-Control"])
        assertEquals("no-store", headers["Cache-Control"])
        assertFalse(headers.keys.any { it.equals("Report-To", ignoreCase = true) })
        assertFalse(headers.keys.any { it.equals("Reporting-Endpoints", ignoreCase = true) })
        assertFalse(headers.keys.any { it.equals("NEL", ignoreCase = true) })
        val csp = headers["Content-Security-Policy"] ?: error("missing CSP")
        assertTrue(csp.contains("script-src 'self' 'unsafe-inline'"))
        assertTrue(csp.contains("worker-src 'none'"))
    }

    @Test
    fun solstoneMarkerDispatchAndClosedRejection() {
        val manifest = "manifest".toByteArray()
        val manifestCid = TilePackage.computeCidV1(0x71, manifest)
        val body = "<p>ok</p>".toByteArray()
        val bodyCid = TilePackage.computeCidV1(0x55, body)
        val pkg = TilePackage.fromVerifiedInputs(
            manifest,
            manifestCid,
            listOf(TilePackageInput("/", "text/html; charset=utf-8", body, bodyCid)),
        )
        val origin = "https://11111111-2222-4333-8444-555555555555.tile.invalid"

        assertEquals("/.well-known/web-tiles/solstone.js", TilePackage.SOLSTONE_MODULE_PATH)
        assertEquals(
            "export const proto = 'solstone.journal.tile'\nexport const v = 1\n",
            SolstoneTileHost.SOLSTONE_MODULE_SOURCE,
        )

        fun resolve(
            path: String,
            closed: Boolean = false,
            authorized: Boolean = true,
            method: String = "GET",
            reqOrigin: String = origin,
            hasQuery: Boolean = false,
        ) = SolstoneTileHost.resolveIntercept(
            closed = closed,
            authorized = authorized,
            method = method,
            reqOrigin = reqOrigin,
            expectedOrigin = origin,
            hasQuery = hasQuery,
            path = path,
            pkg = pkg,
        )

        assertEquals(SolstoneTileHost.InterceptDecision.SolstoneModule, resolve(TilePackage.SOLSTONE_MODULE_PATH))
        assertEquals(SolstoneTileHost.InterceptDecision.DataModule, resolve(TilePackage.DATA_MODULE_PATH))
        assertEquals(SolstoneTileHost.InterceptDecision.PinStoreModule, resolve(TilePackage.PIN_STORE_MODULE_PATH))
        val root = resolve("/")
        assertTrue(root is SolstoneTileHost.InterceptDecision.PackageAsset && root.resource.path == "/")
        assertEquals(
            SolstoneTileHost.InterceptDecision.NotFound("/.well-known/web-tiles/unknown.js"),
            resolve("/.well-known/web-tiles/unknown.js"),
        )

        // Closed, deauthorized, query-string, non-GET, or wrong-origin requests return 403, never 404.
        assertEquals(
            SolstoneTileHost.InterceptDecision.Forbidden(recordMiss = false),
            resolve(TilePackage.SOLSTONE_MODULE_PATH, closed = true),
        )
        assertEquals(
            SolstoneTileHost.InterceptDecision.Forbidden(recordMiss = false),
            resolve(TilePackage.SOLSTONE_MODULE_PATH, authorized = false),
        )
        assertEquals(
            SolstoneTileHost.InterceptDecision.Forbidden(recordMiss = true),
            resolve(TilePackage.SOLSTONE_MODULE_PATH, hasQuery = true),
        )
        assertEquals(
            SolstoneTileHost.InterceptDecision.Forbidden(recordMiss = true),
            resolve(TilePackage.SOLSTONE_MODULE_PATH, method = "POST"),
        )
        assertEquals(
            SolstoneTileHost.InterceptDecision.Forbidden(recordMiss = true),
            resolve(TilePackage.SOLSTONE_MODULE_PATH, reqOrigin = "https://other.tile.invalid"),
        )
    }

    @Test
    fun payloadAndPreferenceLimitsUseTheExistingConstants() {
        val messageLimit = SolstoneTileHost.MAX_MESSAGE_BYTES
        assertEquals(65_536, messageLimit)
        assertEquals(65_536, LocalTileSession.MAX_MSG_BYTES)
        assertTrue(SolstoneTileHost.fitsBridgeFrame("a".repeat(messageLimit + 1024)))
        assertFalse(SolstoneTileHost.fitsBridgeFrame("a".repeat(messageLimit + 1025)))
        val exact = "a".repeat(messageLimit)
        assertTrue(SolstoneTileHost.fitsMessagePayload(exact))
        assertFalse(SolstoneTileHost.fitsMessagePayload(exact + "a"))
        val under = "a".repeat(messageLimit - 2)
        assertTrue(SolstoneTileHost.fitsMessagePayload(under + "é"))
        assertFalse(SolstoneTileHost.fitsMessagePayload(under + "éé"))

        val keyLimit = SolstoneTileHost.MAX_PREF_KEY_BYTES
        val valueLimit = SolstoneTileHost.MAX_PREF_VALUE_BYTES
        assertTrue(SolstoneTileHost.fitsPreference("k", "v"))
        assertFalse(SolstoneTileHost.fitsPreference("", "v"))
        assertTrue(SolstoneTileHost.fitsPreference("k".repeat(keyLimit), "v".repeat(valueLimit)))
        assertFalse(SolstoneTileHost.fitsPreference("k".repeat(keyLimit + 1), "v"))
        assertFalse(SolstoneTileHost.fitsPreference("k", "v".repeat(valueLimit + 1)))
    }

    @Test
    fun tileProcessNameMatchesTheExactSuffix() {
        assertTrue(TileProcessSupport.isTileProcessName("app.solstone.observer.phone:tile"))
        assertFalse(TileProcessSupport.isTileProcessName("app.solstone.observer.phone"))
        assertFalse(TileProcessSupport.isTileProcessName("app.solstone.observer.phone:tile2"))
        assertFalse(TileProcessSupport.isTileProcessName(null))
        assertTrue(TileProcessSupport.isTileProcessName(":tile"))
    }

    @Test
    fun onlyTheOwnersOwnAccessibilityGesturesCountAsInput() {
        // A service moves its focus by itself, following the page's own focus: that keeps nothing open.
        for (action in listOf(
            android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
            android.view.accessibility.AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS,
            android.view.accessibility.AccessibilityNodeInfo.ACTION_FOCUS,
            android.view.accessibility.AccessibilityNodeInfo.ACTION_SELECT,
            android.R.id.accessibilityActionShowOnScreen,
        )) assertFalse(countsAsOwnerInput(action), "action $action")
        for (action in listOf(
            android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK,
            android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
            android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT,
            android.view.accessibility.AccessibilityNodeInfo.ACTION_NEXT_HTML_ELEMENT,
        )) assertTrue(countsAsOwnerInput(action), "action $action")
    }

    @Test
    fun aTileCantHoldTheScreenOn() {
        assertTrue("screen-wake-lock=()" in SolstoneTileHost.PERMISSIONS_POLICY)
    }
}
