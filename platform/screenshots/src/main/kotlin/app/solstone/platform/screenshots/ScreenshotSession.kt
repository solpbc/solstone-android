// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.screenshots

import app.solstone.core.screenshots.PrivateScreens
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import androidx.work.WorkerParameters
import app.solstone.core.model.SegmentKey
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.fetchJournalCapability
import app.solstone.core.screenshots.DocMark
import app.solstone.core.screenshots.HistoryChoice
import app.solstone.core.screenshots.KnownFile
import app.solstone.core.screenshots.KnownVerdict
import app.solstone.core.screenshots.PauseSpan
import app.solstone.core.screenshots.ReceivedEnd
import app.solstone.core.screenshots.ReceivedHash
import app.solstone.core.screenshots.SCREENSHOT_HEAD_BYTES
import app.solstone.core.screenshots.SCREENSHOT_MAX_BYTES
import app.solstone.core.screenshots.SavedTextFile
import app.solstone.core.screenshots.ScreenshotBook
import app.solstone.core.screenshots.ShotEnd
import app.solstone.core.screenshots.ShotFate
import app.solstone.core.screenshots.ShotRead
import app.solstone.core.screenshots.StagedShot
import app.solstone.core.screenshots.TakenFrom
import app.solstone.core.screenshots.backfillProgress
import app.solstone.core.screenshots.backgroundCheckWanted
import app.solstone.core.screenshots.classifyScreenshot
import app.solstone.core.screenshots.decodeBook
import app.solstone.core.screenshots.decodeKnown
import app.solstone.core.screenshots.eligibleCapture
import app.solstone.core.screenshots.encodeBook
import app.solstone.core.screenshots.encodeKnown
import app.solstone.core.screenshots.fileNameFor
import app.solstone.core.screenshots.headRulesOutScreenshot
import app.solstone.core.screenshots.knownVerdict
import app.solstone.core.screenshots.firstSetupAgain
import app.solstone.core.screenshots.historyLowerBound
import app.solstone.core.screenshots.mediaTypeFor
import app.solstone.core.screenshots.screenshotKeys
import app.solstone.core.screenshots.screenshotsFolderPath
import app.solstone.core.screenshots.screenshotWhen
import app.solstone.core.screenshots.shotFate
import app.solstone.core.segment.SealedSegment
import app.solstone.core.segment.SegmentPayload
import app.solstone.core.sources.PayloadRef
import app.solstone.core.sources.SCREENSHOTS_STREAM
import app.solstone.platform.foldersync.DISCARDED_LOCALLY
import app.solstone.platform.foldersync.DiscardResult
import app.solstone.platform.foldersync.FolderCheckWorker
import app.solstone.platform.foldersync.FolderChecks
import app.solstone.platform.foldersync.FolderDelivery
import app.solstone.platform.foldersync.FolderFile
import app.solstone.platform.foldersync.FolderRead
import app.solstone.platform.foldersync.FolderRuntime
import app.solstone.platform.foldersync.SafFolder
import app.solstone.platform.foldersync.journalHasSegment
import app.solstone.platform.persistence.room.SolstonePersistenceDatabase
import app.solstone.platform.persistence.room.isUnfixableFailedSegment
import java.io.IOException
import java.nio.file.Path
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

const val SCREENSHOTS_WORK_NAME = "solstone-screenshots-check"
private const val SAVE_RETRY_MS = 60_000L

object ScreenshotsRuntimes : FolderRuntime<ScreenshotSession>()

private fun screenshotBookFile(context: Context) = context.filesDir.resolve("screenshots/book.txt")

// Only the selected tree is reopened. Other copies wait until their folder is chosen again.
fun usesScreenshotTree(context: Context, treeUri: String): Boolean {
    val file = screenshotBookFile(context)
    if (java.nio.file.Files.notExists(file.toPath())) return false
    val row = file.useLines { lines -> lines.single { it.substringBefore('\t') == "tree" } }
    check(row.count { it == '\t' } == 1)
    return decodeBook(row).treeUri == treeUri
}

interface ScreenshotsWorkerHost {
    fun screenshotsSessionForWork(): ScreenshotSession?
}

// Keep this class name for WorkManager requests persisted by older installs.
class ScreenshotsCheckWorker(context: Context, params: WorkerParameters) : FolderCheckWorker(context, params) {
    override fun runCheck(stopped: () -> Boolean): Boolean =
        (ScreenshotsRuntimes.current ?: (applicationContext as? ScreenshotsWorkerHost)?.screenshotsSessionForWork())
            ?.runCheckBlocking(stopped) == true
}

data class ScreenshotUi(
    val accessGranted: Boolean = false,
    val accessLost: Boolean = false,
    val folderName: String = "Screenshots",
    val folderPath: String = "Screenshots",
    val enabled: Boolean = false,
    val paused: Boolean = false,
    val sourcePaused: Boolean = false,
    val confirmed: Boolean = false,
    val reconfirm: Boolean = false,
    val firstSetUp: Boolean = true,
    val history: HistoryChoice = HistoryChoice.LAST_30_DAYS,
    val counting: Boolean = false,
    val countFailed: Boolean = false,
    val previewCount: Int? = null,
    val backfillDone: Int = 0,
    val backfillTotal: Int = 0,
    val lastChecked: Long? = null,
    val waiting: Int = 0,
    val capability: Boolean? = null,
    val refusedSize: Int = 0,
    val refusedUnread: Int = 0,
    /** Persisted refusal state while on, so status does not claim caught up before the next check. */
    val hasRefused: Boolean = false,
    /** A previously confirmed screenshots folder was returned to setup and still waits for confirmation. */
    val holdsBack: Boolean = false,
    /** Something the owner chose isn't saved yet; the app keeps retrying. */
    val isChoiceUnsaved: Boolean = false,
    /** Something the owner chose couldn't be saved or applied and is not retried. */
    val isChoiceNotSaved: Boolean = false,
    /** The book or the switch is there and can't be read for now, so all the page can offer is to try again. */
    val isUnread: Boolean = false,
)

/**
 * One actor reads the granted folder, keeps the record of what the journal paired now has, and
 * hands each screenshot to the ordinary spool. The wish stays off until the owner confirms how far
 * back to start.
 */
class ScreenshotSession internal constructor(
    context: Context,
    database: SolstonePersistenceDatabase,
    spoolDir: Path,
    private val wishOn: () -> Boolean,
    private val setEnabled: (Boolean) -> Boolean,
    private val ownerStopped: () -> Boolean,
    private val onSealed: () -> Unit,
    private val onChanged: () -> Unit,
    private val folder: SafFolder,
    private val currentJournalId: () -> String? = { null },
    private val isTurnedOff: () -> Boolean = { !wishOn() },
    private val hasher: (ByteArray) -> String = ::sha256,
) {
    /** [isTurnedOff] is true once the switch was read and isn't on, and not while it can't be read. */
    constructor(
        context: Context,
        database: SolstonePersistenceDatabase,
        spoolDir: Path,
        wishOn: () -> Boolean,
        setEnabled: (Boolean) -> Boolean,
        ownerStopped: () -> Boolean,
        onSealed: () -> Unit,
        onChanged: () -> Unit,
        currentJournalId: () -> String? = { null },
        isTurnedOff: () -> Boolean = { !wishOn() },
    ) : this(
        context, database, spoolDir, wishOn, setEnabled, ownerStopped, onSealed, onChanged,
        SafFolder(context.applicationContext.contentResolver), currentJournalId, isTurnedOff,
    )

    private val appContext = context.applicationContext
    private val delivery = FolderDelivery(spoolDir, database)
    private val bookFile = SavedTextFile(screenshotBookFile(appContext))
    // The check time has its own record, so a check that finds nothing new rewrites neither the book nor the known list.
    private val checkedFile = SavedTextFile(appContext.filesDir.resolve("screenshots").resolve("checked.txt"))
    private var book = load()
    private val knownFile = SavedTextFile(appContext.filesDir.resolve("screenshots").resolve("known.txt"))
    private var known: MutableMap<String, KnownFile> = loadKnown()
    private var capability: Boolean? = null
    private var accessLost = false
    private var counting = false
    private var countFailed = false
    private var previewCount: Int? = null
    private var refusedSize = 0
    private var refusedUnread = 0
    private var retryUnread = false

    /**
     * The book is there and can't be read for now. Until it can, nothing is known about this source, so
     * nothing is saved and the switch stays as it is. [book] keeps an Off and pauses from that time.
     */
    private val isBookUnread: Boolean get() = bookFile.isUnread

    /** The book couldn't be saved yet. What is in it counts either way. */
    private var bookUnsaved = false
    private var knownUnsaved = false

    /** Something the owner chose isn't saved yet; the app keeps retrying. */
    private var choiceUnsaved = false

    /** Something the owner chose couldn't be saved or applied and is not retried. */
    private var choiceNotSaved = false
    private var owedLook = false

    /** Off and pauses still waiting for their turn. They hold what is sent from the tap. */
    private val waitingHolds = AtomicInteger()
    @Volatile var ui = ScreenshotUi(
        hasRefused = !isBookUnread && book.confirmed && wishOn() && book.hasRefused,
        holdsBack = !isBookUnread && book.treeUri != null && !book.confirmed && book.returningSetup,
        isUnread = isBookUnread,
    )
        private set
    @Volatile private var listener: () -> Unit = {}

    private val checks = FolderChecks(
        appContext, SCREENSHOTS_WORK_NAME, ScreenshotsCheckWorker::class.java, "screenshots-read",
        check = ::checkNow, onFailure = ::recordFailure,
        backgroundWanted = { backgroundCheckWanted(book, wishOn()) || owesSave() },
        foregroundDelayMs = { if (owesSave()) SAVE_RETRY_MS else null },
        workerTimeoutMs = 120_000,
    )

    init {
        ScreenshotsRuntimes.register(this)
        checks.submit {
            keepOff()
            refresh()
        }
    }

    fun setListener(next: () -> Unit) { listener = next }
    fun hasAccess(): Boolean = book.treeUri != null && !accessLost && grantHeld()
    fun grantedTreeUri(): String? = book.treeUri
    fun isPaused(): Boolean = pausedNow() || book.pauses.any { it.endExclusiveMs == null }
    fun hasRefused(): Boolean = ui.hasRefused
    fun holdsBack(): Boolean = ui.holdsBack
    private fun pausedNow(): Boolean = ownerStopped() || book.sourcePaused

    /** Off counts from the moment it is chosen, also while the wish can't be saved. */
    private fun isOn(): Boolean = book.confirmed && wishOn()
    private fun owesSave(): Boolean = isBookUnread || bookUnsaved || wishOn() != book.confirmed

    /** Asked before each screenshot goes. Doesn't wait for the look that runs now. */
    fun allowsDelivery(): Boolean =
        waitingHolds.get() == 0 && !ownerStopped() && ui.let { it.enabled && !it.paused }

    /** Only the drainer asks about a specific segment, immediately before claiming it. */
    fun allowsDelivery(segmentId: String?): Boolean {
        if (segmentId == null) return allowsDelivery()
        if (!allowsDelivery()) return false
        return checks.blocking(30) {
            val staged = book.staged.firstOrNull { it.segmentId == segmentId } ?: return@blocking false
            val tree = book.treeUri ?: return@blocking false
            // Keep a previous folder’s copy until its file can be checked again.
            if (staged.treeUri != null && staged.treeUri != tree) return@blocking false
            val uri = Uri.parse(tree)
            if (!hasAccess()) return@blocking false
            val signal = CancellationSignal()
            val file = folder.documentMetadata(uri, staged.documentId, signal)?.file ?: return@blocking false
            val current = currentHash(uri, file, signal) ?: return@blocking false
            if (current == staged.sha256) return@blocking true
            discardReplaced(staged)
            save()
            refresh()
            false
        } == true && allowsDelivery()
    }

    /** A failed read proves nothing. An oversized file cannot be the one we sealed. */
    private fun currentHash(uri: Uri, file: FolderFile, signal: CancellationSignal): String? = try {
        when (val read = folder.read(uri, file, signal, SCREENSHOT_MAX_BYTES.toInt())) {
            is FolderRead.Stable -> hasher(read.bytes)
            is FolderRead.TooLarge -> ""
            FolderRead.Unavailable -> null
        }
    } catch (cancelled: OperationCanceledException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun discardReplaced(staged: StagedShot, batch: BookBatch? = null) {
        when (delivery.discardUnsent(staged.segmentId)) {
            DiscardResult.IN_FLIGHT -> return
            DiscardResult.ALREADY_DELIVERED -> {
                if (batch != null) {
                    batch.receive(staged.sha256, ReceivedEnd.DELIVERED)
                    batch.mark(staged.documentId, ReceivedEnd.DELIVERED)
                } else {
                    receive(staged.sha256, ReceivedEnd.DELIVERED)
                    mark(staged.documentId, ReceivedEnd.DELIVERED)
                }
            }
            DiscardResult.DISCARDED, DiscardResult.NOT_FOUND -> Unit
        }
        if (batch != null) {
            batch.removeStaged(staged)
        } else {
            book = book.copy(staged = book.staged - staged)
        }
    }

    private fun submitHold(action: () -> Unit) {
        waitingHolds.incrementAndGet()
        checks.submitChoice {
            try {
                action()
            } finally {
                waitingHolds.decrementAndGet()
            }
        }
    }

    fun onProcessStart() = checks.submit { checks.scheduleBackground(); refresh() }
    fun onForeground(value: Boolean) {
        checks.onForeground(value)
        if (!value) {
            checks.submit {
                if (owesSave()) {
                    settleWhatIsOwed()
                    refresh()
                }
            }
        }
    }
    fun onOwnerStopRequested() = checks.submit { notePause(stopped = true); refresh() }
    fun onPauseChanged() = checks.submit { notePause(pausedNow()); refresh() }

    /** Reconciles saved book state and scheduling right after `source-wishes` recovers or resets. */
    fun onSwitchesReadable() = checks.submit {
        settleWhatIsOwed()
        if (book.confirmed && wishOn()) {
            checks.scheduleBackground(backgroundCheckWanted(book, wishOn = true))
            checks.reschedule()
        } else if (!owesSave()) {
            checks.stopScheduling()
        }
        refresh()
    }

    /** The owner's own pause of this source. A screenshot taken while it holds never comes in. */
    fun pause() = submitHold {
        if (!canChangeBook() || !book.confirmed) return@submitHold
        book = book.copy(sourcePaused = true)
        notePause(true)
        saveChoice()
        refresh()
    }

    /** Resume starts from now: the paused window stays closed to every later folder read. */
    fun resume() = checks.submitChoice {
        if (!canChangeBook()) return@submitChoice
        book = book.copy(sourcePaused = false)
        notePause(pausedNow())
        saveChoice()
        checks.checkNow()
    }
    fun check() = checks.submit { checks.checkNow() }

    /** Reads which staged screenshots the journal now holds, without reading the folder. */
    fun observeDelivery() = checks.submit {
        if (book.staged.isEmpty()) return@submit
        observeStaged()
        save()
        refresh()
    }

    fun choose(uri: Uri) = checks.submitChoice(uri) {
        if (!canChangeBook()) return@submitChoice
        try {
            folder.persist(uri)
            val name = folder.root(uri)?.name?.takeIf { it.isNotBlank() } ?: "Screenshots"
            val wasConfirmed = book.confirmed
            val previousTree = book.treeUri
            val nextTree = uri.toString()
            val staged = if (previousTree != null && previousTree != nextTree) {
                known.clear()
                saveKnown()
                book.staged.map { if (it.treeUri == null) it.copy(treeUri = previousTree) else it }
            } else {
                book.staged
            }
            book = book.copy(
                treeUri = nextTree,
                folderName = name,
                confirmed = false,
                reconfirm = wasConfirmed || book.reconfirm,
                returningSetup = wasConfirmed || book.returningSetup,
                hasRefused = false,
                frozen = emptySet(),
                staged = staged,
                marks = emptyList(),
            )
            if (wasConfirmed) {
                // A new folder asks how far back again, so the source is `ready to set up` until the
                // confirm, as after turning it off: never `on` over a chooser nobody has answered.
                book = book.copy(period = book.period + 1, pauses = emptyList(), sourcePaused = false)
            }
            accessLost = false
            countFailed = false
            saveChoice()
            if (wasConfirmed && !owesSave()) checks.stopScheduling()
            checks.checkNow()
        } catch (_: SecurityException) {
            accessLost = true
            refresh()
        }
    }

    fun setHistory(choice: HistoryChoice) = checks.submitChoice {
        if (!canChangeBook() || book.confirmed) return@submitChoice
        book = book.copy(history = choice)
        saveChoice()
        checks.checkNow()
    }

    fun confirm() = checks.submitChoice {
        if (!canChangeBook()) return@submitChoice
        val uri = book.treeUri?.let(Uri::parse) ?: return@submitChoice
        if (accessLost || countFailed || book.confirmed) return@submitChoice
        val zone = ZoneId.systemDefault()
        val lower = historyLowerBound(book.history, LocalDate.now(zone), zone)
        if (!folder.hasReadGrant(uri) || folder.root(uri)?.directory != true) {
            accessLost = true
            refresh()
            return@submitChoice
        }
        val ids = eligibleIds(uri, lower)
        if (accessLost) {
            refresh()
            return@submitChoice
        }
        val before = book
        book = book.copy(
            confirmed = true,
            reconfirm = false,
            returningSetup = false,
            hasRefused = false,
            lowerBoundMs = lower,
            frozen = ids,
            marks = emptyList(),
        )
        // On counts only once it is saved.
        if (!save() || !setEnabled(true)) {
            book = before
            save()
            if (!owesSave()) choiceUnsaved = false
            choiceNotSaved = true
            refresh()
            return@submitChoice
        }
        refusedSize = 0
        refusedUnread = 0
        choiceUnsaved = false
        choiceNotSaved = false
        checks.scheduleBackground(backgroundCheckWanted(book, wishOn = true))
        checks.checkNow()
    }

    fun turnOff() = submitHold {
        refusedSize = 0
        refusedUnread = 0
        if (isBookUnread && !readBookAgain()) {
            // The switch alone saves it until the book can be read.
            book = book.turnedOff()
            choiceUnsaved = !setEnabled(false)
            if (!choiceUnsaved) choiceNotSaved = false
            refresh()
            return@submitHold
        }
        book = book.turnedOff()
        saveChoice()
        if (!owesSave()) checks.stopScheduling()
        refresh()
    }

    /**
     * A new pairing: the page asks how far back again, with a fresh count, and nothing comes in until
     * the owner confirms. Runs before the pairing is confirmed, so it is saved before anything can go
     * to the new journal. Returns once saved, or false if that did not happen in time.
     */
    fun restartFirstSetup(): Boolean {
        return checks.restartFirstSetup reset@{
            if (isBookUnread && !readBookAgain()) return@reset false
            // Anything that reached a journal so far reached the last one: settle it before the
            // record is cleared, so it is not taken for something the new journal has.
            observeStaged()
            book = firstSetupAgain(book)
            known.values.removeAll { it.verdict == KnownVerdict.InJournal }
            val isKnownSaved = saveKnown()
            bookUnsaved = true
            settleWhatIsOwed()
            if (!owesSave()) checks.stopScheduling()
            capability = null
            previewCount = null
            refusedSize = 0
            refusedUnread = 0
            refresh()
            isKnownSaved && !owesSave()
        }
    }

    fun retryUnread() = checks.submitChoice {
        retryUnread = true
        checks.checkNow()
    }

    fun prepareDelivery(client: PlHttpClient, pairingCurrent: () -> Boolean, fingerprint: String = ""): Boolean {
        fun isAllowed() = pairingCurrent() && isOn() && !isPaused() && hasAccess()
        if (checks.blocking(30) { isAllowed() } != true) return false
        // Asked from here, so a choice the owner makes meanwhile doesn't wait for the journal's answer.
        val answer = try {
            fetchJournalCapability(client, SCREENSHOTS_STREAM, fingerprint)
        } catch (_: Exception) {
            return false
        }
        return checks.blocking(30) {
            if (!isAllowed()) return@blocking false
            capability = answer
            if (answer == true) reconcileStagedBeforeDelivery()
            refresh()
            answer == true && pairingCurrent()
        } ?: false
    }

    fun runCheckBlocking(stopped: () -> Boolean = { false }): Boolean = checks.runFromWorker(stopped)

    fun close() {
        ScreenshotsRuntimes.unregister(this)
        checks.close()
    }

    private fun checkNow(signal: CancellationSignal) {
        settleWhatIsOwed()
        notePause(pausedNow())
        if (owesSave() && !isOn()) {
            // Nothing can be set up until this is saved, and nothing comes in while the switch can't be read.
            refresh()
            return
        }
        val uri = book.treeUri?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: run {
            refresh()
            return
        }
        if (!folder.hasReadGrant(uri)) {
            accessLost = true
            refresh()
            return
        }
        counting = !book.confirmed
        countFailed = false
        refresh()
        val files = try {
            if (folder.root(uri, signal)?.directory != true) {
                accessLost = true
                counting = false
                refresh()
                return
            }
            folder.walk(uri, signal) { document, _ -> document.file }
        } catch (_: SecurityException) {
            accessLost = true
            counting = false
            countFailed = true
            refresh()
            return
        }
        accessLost = false
        val zone = ZoneId.systemDefault()
        val lowerBoundMs = if (book.confirmed) book.lowerBoundMs else historyLowerBound(book.history, LocalDate.now(zone), zone)
        val seen = mutableSetOf<String>()
        var preview = 0
        var tooBig = 0
        var unread = 0
        var refusedType = 0
        var stagedNow = false
        var knownDirty = false
        observeStaged()
        val batch = BookBatch(book)
        val waiting = batch.staged.filter { it.treeUri == null || it.treeUri == uri.toString() }
            .groupBy { it.documentId }
        fun rememberTracking(file: FolderFile, verdict: KnownVerdict) {
            if (remember(file, verdict)) knownDirty = true
        }
        try {
            for (file in files) {
                signal.throwIfCanceled()
                // A waiting choice, such as Off, goes before the files that are left. The next look finds them.
                if (checks.hasWaitingChoice) throw OperationCanceledException()
                seen += file.documentId
                val copies = waiting[file.documentId].orEmpty()
                // Setup only counts. Use the ordinary preview read (including access
                // loss handling) until the owner confirms which history to include.
                if (book.confirmed && copies.isNotEmpty()) {
                    val current = currentHash(uri, file, signal) ?: continue
                    for (copy in copies) if (copy.sha256 != current) discardReplaced(copy, batch)
                    if (copies.any { it.sha256 == current }) continue
                    if (known.remove(file.documentId) != null) knownDirty = true
                }
                val marked = batch.markOf(file.documentId)
                val retrying = retryUnread && marked?.end == ReceivedEnd.UNREADABLE
                when (val cached = knownVerdict(known[file.documentId], file.size, file.modifiedMs)) {
                    KnownVerdict.NotScreenshot -> {
                        batch.mark(file.documentId, ReceivedEnd.GONE)
                        continue
                    }
                    KnownVerdict.InJournal -> {
                        batch.mark(file.documentId, ReceivedEnd.DELIVERED)
                        continue
                    }
                    is KnownVerdict.Header -> {
                        if (PrivateScreens.current?.excludes(cached.localDateTime, cached.offset, file.modifiedMs) == true) {
                            continue
                        }
                        if (!(cached.end == ShotEnd.UNREADABLE && retryUnread)) {
                            val cachedWhen = screenshotWhen(cached.localDateTime, file.modifiedMs, zone, cached.offset)
                            val cachedFate = shotFate(
                                read = cached.toShotRead(),
                                atMs = cachedWhen?.epochMs,
                                sha256 = null,
                                receivedHashes = emptySet(),
                                lowerBoundMs = lowerBoundMs,
                                pauses = book.pauses,
                                confirmed = book.confirmed,
                            )
                            val resolvedFromCache = when (cachedFate) {
                                ShotFate.SKIP -> true
                                ShotFate.COUNT -> if (batch.receivedBySha.isEmpty()) {
                                    preview++
                                    true
                                } else {
                                    false
                                }
                                ShotFate.REFUSED_SIZE -> if (book.confirmed || batch.receivedBySha.isEmpty()) {
                                    tooBig++
                                    if (!book.confirmed) preview++ else batch.mark(file.documentId, ReceivedEnd.REFUSED_SIZE)
                                    true
                                } else {
                                    false
                                }
                                ShotFate.REFUSED_TYPE -> if (book.confirmed || batch.receivedBySha.isEmpty()) {
                                    refusedType++
                                    if (!book.confirmed) preview++ else batch.mark(file.documentId, ReceivedEnd.REFUSED_TYPE)
                                    true
                                } else {
                                    false
                                }
                                ShotFate.UNREADABLE -> if (book.confirmed || batch.receivedBySha.isEmpty()) {
                                    unread++
                                    if (!book.confirmed) preview++ else if (!retrying) batch.mark(file.documentId, ReceivedEnd.UNREADABLE)
                                    true
                                } else {
                                    false
                                }
                                ShotFate.SEND, ShotFate.ALREADY -> false
                            }
                            if (resolvedFromCache) continue
                        }
                    }
                    null -> Unit
                }
                val read = when (val probe = readShot(uri, file, signal)) {
                    null -> continue
                    NOT_A_SCREENSHOT -> {
                        batch.mark(file.documentId, ReceivedEnd.GONE)
                        rememberTracking(file, KnownVerdict.NotScreenshot)
                        continue
                    }
                    else -> probe
                }
                // Cache strictly immutable header facts before checking dynamic PrivateScreens spans.
                read.toKnownHeader()?.let { rememberTracking(file, it) }
                if (PrivateScreens.current?.excludes(read.localDateTime, read.offset, file.modifiedMs) == true) continue
                val whenShot = screenshotWhen(read.localDateTime, file.modifiedMs, zone, read.offset)
                val full = read.bytes
                val eligible = whenShot != null && eligibleCapture(whenShot.epochMs, lowerBoundMs, book.pauses)
                val sha = if (eligible && full != null) hasher(full) else null
                val fate = shotFate(
                    read = read.classified,
                    atMs = whenShot?.epochMs,
                    sha256 = sha,
                    receivedHashes = batch.receivedBySha.keys,
                    lowerBoundMs = lowerBoundMs,
                    pauses = book.pauses,
                    confirmed = book.confirmed,
                )
                when (fate) {
                    ShotFate.SKIP -> Unit
                    ShotFate.COUNT -> preview++
                    ShotFate.ALREADY -> {
                        val receivedEnd = sha?.let { batch.receivedBySha[it] } ?: ReceivedEnd.DELIVERED
                        batch.mark(file.documentId, receivedEnd)
                        if (receivedEnd == ReceivedEnd.DELIVERED) {
                            rememberTracking(file, KnownVerdict.InJournal)
                        }
                        if (receivedEnd == ReceivedEnd.REFUSED_SIZE) {
                            tooBig++
                        }
                        if (receivedEnd == ReceivedEnd.REFUSED_TYPE) {
                            refusedType++
                        }
                        if (receivedEnd == ReceivedEnd.UNREADABLE) {
                            unread++
                        }
                    }
                    ShotFate.REFUSED_SIZE -> {
                        tooBig++
                        if (!book.confirmed) preview++ else batch.mark(file.documentId, ReceivedEnd.REFUSED_SIZE)
                    }
                    ShotFate.REFUSED_TYPE -> {
                        refusedType++
                        if (!book.confirmed) preview++ else batch.mark(file.documentId, ReceivedEnd.REFUSED_TYPE)
                    }
                    ShotFate.UNREADABLE -> {
                        unread++
                        if (!book.confirmed) preview++ else if (!retrying) batch.mark(file.documentId, ReceivedEnd.UNREADABLE)
                    }
                    ShotFate.SEND -> {
                        if (full == null || whenShot == null || sha == null) {
                            unread++
                            batch.mark(file.documentId, ReceivedEnd.UNREADABLE)
                        } else if (marked?.end == ReceivedEnd.UNREADABLE && !retrying) {
                            unread++
                        } else {
                            val segmentId = seal(full, read.classified as ShotRead.Shot, whenShot.capturedAt, whenShot.takenFrom)
                            if (segmentId != null) {
                                batch.addStaged(
                                    StagedShot(
                                        file.documentId, sha, whenShot.capturedAt, whenShot.takenFrom.name.lowercase(),
                                        segmentId, whenShot.epochMs, uri.toString(),
                                    ),
                                )
                                stagedNow = true
                            }
                        }
                    }
                }
            }
            signal.throwIfCanceled()
        } catch (error: Exception) {
            // A cancelled check can already have handed complete items to the spool or mutated book/known.
            val flushed = batch.flushInto(book)
            val bookChanged = flushed !== book
            if (bookChanged) book = flushed
            if (bookChanged || stagedNow) save()
            if (stagedNow) onSealed()
            if (knownDirty || knownUnsaved) saveKnown()
            throw error
        }
        book = batch.flushInto(book)
        retryUnread = false
        dropDeletedStaged(uri.toString(), seen)
        if (book.confirmed && book.frozen.isNotEmpty()) {
            val missingBatch = BookBatch(book)
            for (id in book.frozen) {
                if (id !in seen) missingBatch.mark(id, ReceivedEnd.GONE)
            }
            book = missingBatch.flushInto(book)
        }
        if (known.keys.retainAll(seen) || knownDirty || knownUnsaved) {
            saveKnown()
        }
        previewCount = preview
        refusedSize = tooBig
        refusedUnread = unread
        counting = false
        val checkedAt = System.currentTimeMillis()
        book = book.copy(
            lastCheckedMs = checkedAt,
            hasRefused = book.confirmed && (tooBig > 0 || unread > 0 || refusedType > 0),
        )
        runCatching { checkedFile.replace(checkedAt.toString()) }
        save()
        if (stagedNow) onSealed()
        refresh()
    }

    private data class ReadShot(
        val classified: ShotRead,
        val bytes: ByteArray?,
        val localDateTime: String?,
        val offset: String?,
    )

    /** Read and proven not to be a screenshot, as against a read that failed (null). */
    private val NOT_A_SCREENSHOT = ReadShot(ShotRead.NotScreenshot, null, null, null)

    private fun readShot(uri: Uri, file: FolderFile, signal: CancellationSignal): ReadShot? {
        val read = try {
            // A photo or video is ruled out by its first bytes, so it is never read whole.
            val first = folder.read(uri, file, signal, SCREENSHOT_HEAD_BYTES, SCREENSHOT_HEAD_BYTES)
            when (first) {
                FolderRead.Unavailable -> return null
                is FolderRead.Stable -> return readShotFrom(classifyScreenshot(first.bytes), first.bytes, oversize = false)
                is FolderRead.TooLarge -> {
                    if (headRulesOutScreenshot(first.head)) return NOT_A_SCREENSHOT
                    if ((file.size ?: 0L) > SCREENSHOT_MAX_BYTES) first
                    else folder.read(uri, file, signal, SCREENSHOT_MAX_BYTES.toInt(), SCREENSHOT_HEAD_BYTES)
                }
            }
        } catch (cancelled: android.os.OperationCanceledException) {
            throw cancelled
        } catch (_: SecurityException) {
            accessLost = true
            return null
        } catch (_: Exception) {
            return null
        }
        val head = when (read) {
            FolderRead.Unavailable -> return null
            is FolderRead.Stable -> read.bytes
            is FolderRead.TooLarge -> read.head
        }
        val oversize = read is FolderRead.TooLarge
        val classified = if (oversize) {
            when (val probed = classifyScreenshot(head)) {
                is ShotRead.Shot -> ShotRead.Ended(probed.kind, ShotEnd.REFUSED_SIZE)
                is ShotRead.Ended -> when (probed.end) {
                    ShotEnd.REFUSED_SIZE -> probed
                    ShotEnd.UNREADABLE -> ShotRead.Ended(probed.kind, ShotEnd.REFUSED_SIZE)
                    ShotEnd.REFUSED_TYPE -> ShotRead.NotScreenshot
                }
                ShotRead.NotScreenshot -> ShotRead.NotScreenshot
            }
        } else {
            classifyScreenshot(head)
        }
        return readShotFrom(classified, head, oversize)
    }

    private fun readShotFrom(classified: ShotRead, bytes: ByteArray, oversize: Boolean): ReadShot? {
        if (classified is ShotRead.NotScreenshot) return NOT_A_SCREENSHOT
        val shot = classified as? ShotRead.Shot
        return ReadShot(classified, if (oversize) null else bytes, shot?.localDateTime, shot?.offset)
    }

    private fun ReadShot.toKnownHeader(): KnownVerdict.Header? = when (val c = classified) {
        is ShotRead.Shot -> KnownVerdict.Header(c.kind, localDateTime, offset, null)
        is ShotRead.Ended -> KnownVerdict.Header(c.kind, localDateTime, offset, c.end)
        ShotRead.NotScreenshot -> null
    }

    private fun KnownVerdict.Header.toShotRead(): ShotRead =
        end?.let { ShotRead.Ended(kind, it) } ?: ShotRead.Shot(kind, localDateTime, 0, 0, offset)

    private fun eligibleIds(uri: Uri, lower: Long): Set<String> {
        val zone = ZoneId.systemDefault()
        val signal = CancellationSignal()
        return folder.walk(uri, signal) { document, _ -> document.file }.mapNotNull { file ->
            if (checks.mustMakeWay) throw OperationCanceledException()
            val classified: ShotRead
            val localDateTime: String?
            val offset: String?
            when (val cached = knownVerdict(known[file.documentId], file.size, file.modifiedMs)) {
                KnownVerdict.NotScreenshot -> return@mapNotNull null
                is KnownVerdict.Header -> {
                    classified = cached.toShotRead()
                    localDateTime = cached.localDateTime
                    offset = cached.offset
                }
                KnownVerdict.InJournal, null -> {
                    val shot = readShot(uri, file, signal)?.takeIf { it !== NOT_A_SCREENSHOT } ?: return@mapNotNull null
                    classified = shot.classified
                    localDateTime = shot.localDateTime
                    offset = shot.offset
                }
            }
            if (PrivateScreens.current?.excludes(localDateTime, offset, file.modifiedMs) == true) return@mapNotNull null
            val at = screenshotWhen(localDateTime, file.modifiedMs, zone, offset)?.epochMs ?: return@mapNotNull null
            val fate = shotFate(classified, at, null, emptySet(), lower, book.pauses, confirmed = false)
            when (fate) {
                ShotFate.COUNT, ShotFate.REFUSED_SIZE, ShotFate.REFUSED_TYPE, ShotFate.UNREADABLE -> file.documentId
                else -> null
            }
        }.toSet()
    }

    private fun seal(bytes: ByteArray, shot: ShotRead.Shot, capturedAt: String, takenFrom: TakenFrom): String? {
        val keys = screenshotKeys(capturedAt)
        val name = fileNameFor(shot.kind)
        val segment = SealedSegment(
            stream = SCREENSHOTS_STREAM,
            key = SegmentKey(keys.day, keys.segment),
            wireKeys = keys,
            payloads = listOf(
                SegmentPayload(
                    sourceId = SCREENSHOTS_STREAM,
                    ref = PayloadRef(name, mediaTypeFor(shot.kind), bytes.size.toLong(), null),
                    captureStartEpochMs = keys.startEpochMs,
                    captureEndEpochMs = keys.endEpochMs,
                ),
            ),
            gaps = emptyList(),
            metadata = mapOf(
                "screenshotCapturedAt" to capturedAt,
                "screenshotTakenFrom" to takenFrom.name.lowercase(),
            ),
        )
        return delivery.seal(segment, bytes)
    }

    private fun reconcileStagedBeforeDelivery() {
        val currentTree = book.treeUri ?: return
        if (book.staged.none { it.treeUri == null || it.treeUri == currentTree }) return
        val uri = runCatching { Uri.parse(currentTree) }.getOrNull() ?: return
        if (!folder.hasReadGrant(uri)) return
        val signal = CancellationSignal()
        val files = try {
            if (folder.root(uri, signal)?.directory != true) return
            folder.walk(uri, signal) { document, _ -> document.file }
        } catch (_: IOException) {
            return
        } catch (_: SecurityException) {
            return
        } catch (_: OperationCanceledException) {
            return
        } catch (_: RuntimeException) {
            return
        }
        val seen = files.mapTo(HashSet()) { it.documentId }
        val before = book
        dropDeletedStaged(currentTree, seen)
        if (book.confirmed && book.frozen.isNotEmpty()) {
            val missingBatch = BookBatch(book)
            for (id in book.frozen) {
                if (id !in seen) missingBatch.mark(id, ReceivedEnd.GONE)
            }
            book = missingBatch.flushInto(book)
        }
        if (book != before) save()
    }

    private fun dropDeletedStaged(currentTree: String, seen: Set<String>) {
        if (book.staged.isEmpty()) return
        val batch = BookBatch(book)
        val kept = mutableListOf<StagedShot>()
        var stagedChanged = false
        for (staged in book.staged) {
            val sameFolder = staged.treeUri == null || staged.treeUri == currentTree
            if (!sameFolder || staged.documentId in seen) {
                kept += staged
                continue
            }
            when (delivery.discardUnsent(staged.segmentId)) {
                DiscardResult.DISCARDED, DiscardResult.NOT_FOUND -> stagedChanged = true
                DiscardResult.ALREADY_DELIVERED -> {
                    batch.receive(staged.sha256, ReceivedEnd.DELIVERED)
                    batch.mark(staged.documentId, ReceivedEnd.DELIVERED)
                    stagedChanged = true
                }
                DiscardResult.IN_FLIGHT -> kept += staged
            }
        }
        if (stagedChanged) {
            batch.replaceStaged(kept)
            book = batch.flushInto(book)
        }
    }

    private fun observeStaged() {
        if (book.staged.isEmpty()) return
        val batch = BookBatch(book)
        val still = mutableListOf<StagedShot>()
        var stagedChanged = false
        var stagedRefused = false
        for (staged in book.staged) {
            val row = delivery.receipt(staged.segmentId)
            when {
                row == null -> still += staged
                row.journalHasSegment() || row.lastError?.startsWith("local copy unproven:") == true -> {
                    batch.receive(staged.sha256, ReceivedEnd.DELIVERED)
                    batch.mark(staged.documentId, ReceivedEnd.DELIVERED)
                    stagedChanged = true
                }
                row.lastError == DISCARDED_LOCALLY || row.lastError == "removed_in_journal" -> {
                    batch.receive(staged.sha256, ReceivedEnd.DISCARDED)
                    batch.mark(staged.documentId, ReceivedEnd.DISCARDED)
                    stagedChanged = true
                }
                row.lastError == "screenshot_invalid" -> {
                    batch.receive(staged.sha256, ReceivedEnd.REFUSED_TYPE)
                    batch.mark(staged.documentId, ReceivedEnd.REFUSED_TYPE)
                    stagedRefused = true
                    stagedChanged = true
                }
                row.lastError == "multipart_part_too_large" -> {
                    batch.receive(staged.sha256, ReceivedEnd.REFUSED_SIZE)
                    batch.mark(staged.documentId, ReceivedEnd.REFUSED_SIZE)
                    stagedRefused = true
                    stagedChanged = true
                }
                else -> still += staged
            }
        }
        if (stagedChanged) {
            batch.replaceStaged(still)
            val flushed = batch.flushInto(book)
            book = if (stagedRefused && flushed.confirmed) flushed.copy(hasRefused = true) else flushed
        }
    }

    private class BookBatch(initial: ScreenshotBook) {
        private val frozen = initial.frozen
        private val marksList = initial.marks.toMutableList()
        private val marksById = HashMap<String, DocMark>(initial.marks.size * 2 + 1).apply {
            for (m in initial.marks) put(m.documentId, m)
        }
        private val receivedList = initial.received.toMutableList()
        val receivedBySha = HashMap<String, ReceivedEnd>(initial.received.size * 2 + 1).apply {
            for (r in initial.received) put(r.sha256, r.end)
        }
        val staged: MutableList<StagedShot> = initial.staged.toMutableList()
        private var changed = false

        fun markOf(documentId: String): DocMark? = marksById[documentId]

        fun mark(documentId: String, end: ReceivedEnd) {
            if (documentId !in frozen || documentId in marksById) return
            val docMark = DocMark(documentId, end)
            marksList.add(docMark)
            marksById[documentId] = docMark
            changed = true
        }

        fun receive(sha: String, end: ReceivedEnd) {
            if (sha in receivedBySha) return
            receivedList.add(ReceivedHash(sha, end))
            receivedBySha[sha] = end
            changed = true
        }

        fun addStaged(shot: StagedShot) {
            staged.add(shot)
            changed = true
        }

        fun removeStaged(shot: StagedShot) {
            if (staged.remove(shot)) changed = true
        }

        fun replaceStaged(next: List<StagedShot>) {
            staged.clear()
            staged.addAll(next)
            changed = true
        }

        fun flushInto(current: ScreenshotBook): ScreenshotBook =
            if (!changed) {
                current
            } else {
                changed = false
                current.copy(
                    marks = marksList.toList(),
                    received = receivedList.toList(),
                    staged = staged.toList(),
                )
            }
    }

    private fun mark(documentId: String, end: ReceivedEnd) {
        if (documentId !in book.frozen) return
        if (book.marks.any { it.documentId == documentId }) return
        book = book.copy(marks = book.marks + DocMark(documentId, end))
    }

    private fun receive(sha: String, end: ReceivedEnd) {
        if (book.received.any { it.sha256 == sha }) return
        book = book.copy(received = book.received + ReceivedHash(sha, end))
    }

    private fun notePause(stopped: Boolean) {
        val now = System.currentTimeMillis()
        val open = book.pauses.indexOfFirst { it.endExclusiveMs == null }
        if (stopped && open < 0) {
            book = book.copy(pauses = book.pauses + PauseSpan(now, null))
            save()
        } else if (!stopped && open >= 0) {
            val next = book.pauses.toMutableList()
            next[open] = next[open].copy(endExclusiveMs = now)
            book = book.copy(pauses = next)
            save()
        }
    }

    private fun refresh() {
        val owesSave = owesSave()
        if (owesSave != owedLook) {
            owedLook = owesSave
            checks.reschedule()
        }
        val progress = backfillProgress(book)
        val instance = currentJournalId()
        val waiting = book.staged.count { staged ->
            val row = delivery.receipt(staged.segmentId)
            row == null || (
                row.state != app.solstone.core.model.QueueState.UPLOADED &&
                    row.state != app.solstone.core.model.QueueState.EVICTED &&
                    row.lastError != DISCARDED_LOCALLY &&
                    row.lastError != "removed_in_journal" &&
                    !isUnfixableFailedSegment(row, instance)
                )
        }
        ui = ScreenshotUi(
            accessGranted = book.treeUri != null && !accessLost,
            accessLost = accessLost && book.treeUri != null,
            folderName = book.folderName,
            folderPath = screenshotsFolderPath(
                book.treeUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
                    ?.takeIf { it.authority == "com.android.externalstorage.documents" }
                    ?.let { runCatching { android.provider.DocumentsContract.getTreeDocumentId(it) }.getOrNull() },
                book.folderName,
            ),
            enabled = isOn(),
            paused = isPaused(),
            sourcePaused = book.sourcePaused,
            confirmed = book.confirmed,
            reconfirm = book.reconfirm,
            firstSetUp = book.period == 1 && !book.confirmed,
            history = book.history,
            counting = counting,
            countFailed = countFailed,
            previewCount = previewCount,
            backfillDone = progress.first,
            backfillTotal = progress.second,
            lastChecked = book.lastCheckedMs,
            waiting = waiting,
            capability = capability,
            refusedSize = refusedSize,
            refusedUnread = refusedUnread,
            hasRefused = !isBookUnread && isOn() && book.confirmed && book.hasRefused,
            holdsBack = !isBookUnread && book.treeUri != null && !book.confirmed && book.returningSetup,
            isChoiceUnsaved = choiceUnsaved,
            isChoiceNotSaved = choiceNotSaved,
            // Off is saved in the book too, so a book that is on without its switch means an unread switch.
            isUnread = isBookUnread || (book.confirmed && !wishOn()),
        )
        onChanged()
        listener()
    }

    private fun grantHeld(): Boolean {
        val uri = book.treeUri?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return false
        return folder.hasReadGrant(uri)
    }

    private fun recordFailure(error: Exception) {
        if (error is SecurityException) accessLost = true
        countFailed = error !is android.os.OperationCanceledException
        if (!book.confirmed && countFailed) previewCount = null
        counting = false
        refresh()
    }

    private fun remember(file: FolderFile, verdict: KnownVerdict): Boolean {
        val size = file.size ?: return false
        val modified = file.modifiedMs ?: return false
        val next = KnownFile(file.documentId, size, modified, verdict)
        if (known[file.documentId] == next) return false
        known[file.documentId] = next
        return true
    }

    private fun loadKnown(): MutableMap<String, KnownFile> =
        knownFile.read()?.let { text -> runCatching { decodeKnown(text).toMutableMap() }.getOrNull() } ?: linkedMapOf()

    private fun saveKnown(): Boolean {
        val ok = runCatching { knownFile.replace(encodeKnown(known.values)) }.isSuccess
        knownUnsaved = !ok
        return ok
    }

    private fun load(): ScreenshotBook {
        // A book saved before the check time had its own record carries it inline.
        val saved = bookFile.read()?.let { text -> runCatching { decodeBook(text) }.getOrNull() } ?: ScreenshotBook()
        val checked = checkedFile.read()?.trim()?.toLongOrNull()
        return saved.copy(lastCheckedMs = listOfNotNull(saved.lastCheckedMs, checked).maxOrNull())
    }

    private fun readBookAgain(): Boolean {
        val meanwhile = book
        val read = load()
        if (isBookUnread) return false
        book = (if (meanwhile.reconfirm) read.turnedOff() else read).withLaterPauses(meanwhile.pauses)
        bookUnsaved = true
        keepOff()
        return true
    }

    /**
     * While the book can't be read there is nothing to change, and the page asks to try again. A choice
     * made then was made without seeing the book, so it isn't applied to one that has just been read.
     */
    private fun canChangeBook(): Boolean {
        if (!isBookUnread) return true
        readBookAgain()
        choiceNotSaved = true
        refresh()
        return false
    }

    /** What can't be saved now is tried again at the next look. */
    private fun save(): Boolean {
        if (isBookUnread) return false
        bookUnsaved = runCatching { bookFile.replace(encodeBook(book)) }.isFailure
        return !bookUnsaved
    }

    /** Save something the owner chose. It counts either way, and the page says so while it isn't saved. */
    private fun saveChoice() {
        choiceNotSaved = false
        choiceUnsaved = true
        bookUnsaved = true
        settleWhatIsOwed()
    }

    /** Each is saved on its own: after a restart, either the book or the switch alone keeps an Off. */
    private fun settleWhatIsOwed() {
        if (isBookUnread && !readBookAgain()) {
            if (book.reconfirm && wishOn()) choiceUnsaved = !setEnabled(false)
            return
        }
        keepOff()
        if (bookUnsaved) save()
        if (wishOn() && !book.confirmed) setEnabled(false)
        if (!owesSave()) choiceUnsaved = false
    }

    /** The switch isn't on, and the book couldn't be saved with it. */
    private fun keepOff() {
        if (!book.confirmed || !isTurnedOff()) return
        book = book.turnedOff()
        bookUnsaved = true
    }
}

/** Adds the pauses from while the book couldn't be read. The first of them goes on from one still open in it. */
private fun ScreenshotBook.withLaterPauses(later: List<PauseSpan>): ScreenshotBook {
    val open = pauses.firstOrNull { it.endExclusiveMs == null } ?: return copy(pauses = pauses + later)
    if (sourcePaused || later.isEmpty()) return this
    return copy(pauses = pauses - open + later.first().copy(startInclusiveMs = open.startInclusiveMs) + later.drop(1))
}

/** After Off the page asks how far back again. */
private fun ScreenshotBook.turnedOff() = copy(
    confirmed = false,
    reconfirm = true,
    returningSetup = false,
    hasRefused = false,
    period = period + 1,
    pauses = emptyList(),
    frozen = emptySet(),
    marks = emptyList(),
    sourcePaused = false,
)

private fun sha256(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
}
