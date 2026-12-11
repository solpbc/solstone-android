// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.os.LocaleList
import android.view.View
import android.view.ViewGroup
import androidx.test.platform.app.InstrumentationRegistry
import androidx.wear.tiles.RequestBuilders
import androidx.wear.watchface.complications.data.ComplicationType
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class WatchCatalogSurfacesTest {
    private fun attach(service: ContextWrapper, base: Context = InstrumentationRegistry.getInstrumentation().targetContext) {
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply {
            isAccessible = true
        }.invoke(service, base)
    }

    private fun localizedContext(tagList: String): Context {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocales(LocaleList.forLanguageTags(tagList))
        return base.createConfigurationContext(cfg)
    }

    private fun collectContentDescriptions(view: View, out: MutableList<String>) {
        view.contentDescription?.toString()?.let(out::add)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                collectContentDescriptions(view.getChildAt(i), out)
            }
        }
    }
    @Test fun tileAndComplicationBuildOutsideTheActivity() {
        val tile = WatchTileService().also { attach(it) }
        val method = WatchTileService::class.java.getDeclaredMethod("onTileRequest", RequestBuilders.TileRequest::class.java).apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val result = method.invoke(tile,RequestBuilders.TileRequest.Builder().build()) as com.google.common.util.concurrent.ListenableFuture<androidx.wear.tiles.TileBuilders.Tile>
        val response = result.get(10,TimeUnit.SECONDS)
        assertNotNull(response.tileTimeline)
        val complication = WatchComplicationService().also { attach(it) }.getPreviewData(ComplicationType.SHORT_TEXT)
        assertNotNull(complication)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val copy = AndroidWatchCopy(context.resources)
        for (message in listOf(WatchMessage.APP_NAME,WatchMessage.OPEN,WatchMessage.START_A_SESSION,WatchMessage.OPEN_SOLSTONE,WatchMessage.TILE_SPOKEN)) {
            assertTrue(message.name, response.toString().contains(copy.text(message)))
        }
        val short = complication as androidx.wear.watchface.complications.data.ShortTextComplicationData
        assertEquals(copy.text(WatchMessage.COMPLICATION_UNKNOWN),short.text.getTextAt(context.resources,java.time.Instant.EPOCH).toString())
        assertEquals(copy.text(WatchMessage.COMPLICATION_SPOKEN),short.contentDescription!!.getTextAt(context.resources,java.time.Instant.EPOCH).toString())
        android.util.Log.i("WatchCatalogProof", "TILE: $response")
        android.util.Log.i("WatchCatalogProof", "COMPLICATION: $complication")
    }
    @Test fun notificationAndOngoingActivityUseTheCatalog() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val copy = AndroidWatchCopy.from(context)
        val n = WearOngoingActivity.build(context,"catalog-test",2001,copy.text(WatchMessage.STARTING))
        assertEquals(copy.text(WatchMessage.APP_NAME),n.extras.getString(android.app.Notification.EXTRA_TITLE))
        assertEquals(copy.text(WatchMessage.STARTING),n.extras.getString(android.app.Notification.EXTRA_TEXT))
        android.util.Log.i("WatchCatalogProof", "NOTIFICATION: ${n.extras}")
    }

    @Test fun liveWearSurfacesHonorZhTwZhFallbackToEnglishAndZhCnToSimplifiedChinese() {
        val zhHansCopy = AndroidWatchCopy.from(localizedContext("zh-Hans"))
        val zhHansOpen = zhHansCopy.text(WatchMessage.OPEN)
        val zhHansStarting = zhHansCopy.text(WatchMessage.STARTING)
        assertNotEquals(EnglishWatchCopy.text(WatchMessage.OPEN), zhHansOpen)
        assertNotEquals(EnglishWatchCopy.text(WatchMessage.STARTING), zhHansStarting)

        val twCtx = localizedContext("zh-TW,zh")
        val tileMethod = WatchTileService::class.java
            .getDeclaredMethod("onTileRequest", RequestBuilders.TileRequest::class.java)
            .apply { isAccessible = true }

        // 1. WatchTileService under [zh-TW, zh] renders English (pinned to EnglishWatchCopy), never zh-Hans.
        val twTile = WatchTileService().also { attach(it, twCtx) }
        @Suppress("UNCHECKED_CAST")
        val twTileResp = (tileMethod.invoke(twTile, RequestBuilders.TileRequest.Builder().build())
            as com.google.common.util.concurrent.ListenableFuture<androidx.wear.tiles.TileBuilders.Tile>)
            .get(10, TimeUnit.SECONDS)
        val twTileStr = twTileResp.toString()
        assertTrue(twTileStr.contains(EnglishWatchCopy.text(WatchMessage.OPEN)))
        assertTrue(twTileStr.contains(EnglishWatchCopy.text(WatchMessage.START_A_SESSION)))
        assertFalse(twTileStr.contains(zhHansOpen))

        // 2. WatchComplicationService under [zh-TW, zh] renders English spoken text.
        val twComp = WatchComplicationService().also { attach(it, twCtx) }
            .getPreviewData(ComplicationType.SHORT_TEXT) as androidx.wear.watchface.complications.data.ShortTextComplicationData
        assertEquals(
            EnglishWatchCopy.text(WatchMessage.COMPLICATION_SPOKEN),
            twComp.contentDescription!!.getTextAt(twCtx.resources, java.time.Instant.EPOCH).toString(),
        )

        // 3. WatchFaceLayout ROW_SPOKEN under [zh-TW, zh] renders English.
        val twFace = WatchFaceLayout(twCtx) {}
        twFace.show(
            WatchFaceModel(
                controlLabel = EnglishWatchCopy.text(WatchMessage.START),
                controlStyle = WatchControlStyle.START,
                controlHint = "",
                pill = null,
                header = EnglishWatchCopy.text(WatchMessage.READY),
                headerSub = null,
                headerSpoken = EnglishWatchCopy.text(WatchMessage.READY),
                rows = listOf("held" to "2"),
                nextStep = null,
                notes = emptyList(),
            ),
        )
        val twDescriptions = mutableListOf<String>()
        collectContentDescriptions(twFace, twDescriptions)
        assertTrue(
            "expected English ROW_SPOKEN in $twDescriptions",
            twDescriptions.contains(EnglishWatchCopy.text(WatchMessage.ROW_SPOKEN, "held", "2")),
        )

        // 4. WearOngoingActivity with AndroidWatchCopy.from(twCtx) STARTING renders English.
        val twNotif = WearOngoingActivity.build(
            twCtx,
            "catalog-test",
            2002,
            AndroidWatchCopy.from(twCtx).text(WatchMessage.STARTING),
        )
        assertEquals(EnglishWatchCopy.text(WatchMessage.STARTING), twNotif.extras.getString(android.app.Notification.EXTRA_TEXT))

        // Negative twin: [zh-TW, zh-CN] renders Simplified Chinese (values-b+zh+Hans).
        val cnCtx = localizedContext("zh-TW,zh-CN")
        val cnTile = WatchTileService().also { attach(it, cnCtx) }
        @Suppress("UNCHECKED_CAST")
        val cnTileResp = (tileMethod.invoke(cnTile, RequestBuilders.TileRequest.Builder().build())
            as com.google.common.util.concurrent.ListenableFuture<androidx.wear.tiles.TileBuilders.Tile>)
            .get(10, TimeUnit.SECONDS)
        assertTrue(cnTileResp.toString().contains(zhHansOpen))
        val cnNotif = WearOngoingActivity.build(
            cnCtx,
            "catalog-test",
            2003,
            AndroidWatchCopy.from(cnCtx).text(WatchMessage.STARTING),
        )
        assertEquals(zhHansStarting, cnNotif.extras.getString(android.app.Notification.EXTRA_TEXT))
    }
}
