// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.i18n.phoneText

import android.Manifest
import app.solstone.core.sources.PHONE_STREAM
import app.solstone.observer.formfactor.phone.createPhonePairingMarkView
import app.solstone.observer.formfactor.phone.phoneOwnerButtonStyle
import app.solstone.observer.formfactor.phone.phoneOwnerTextStyle
import app.solstone.observer.formfactor.phone.PairingMismatchResult
import app.solstone.observer.formfactor.shared.QrBackend
import app.solstone.observer.scaffold.FormFactorSpec
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.platform.work.confirmCurrentJournal
import app.solstone.platform.work.SyncScheduler
import app.solstone.platform.work.forgetPushAfterCleared
import app.solstone.platform.work.revokeThisDeviceOnJournal
import app.solstone.platform.work.syncStores
import kotlinx.coroutines.Dispatchers

import app.solstone.core.identity.PairingLease
import app.solstone.core.pl.DirectEndpoint as PlDirectEndpoint
import app.solstone.platform.pl.transport.conscrypt.openAuthenticatedClient
import app.solstone.platform.pl.transport.conscrypt.openRelaySyncClient

val PHONE_DECLARED_CAPTURE_FOREGROUND_TYPES = setOf("microphone", "location", "camera", "mediaProjection")

val phoneSpec = FormFactorSpec(
    stream = PHONE_STREAM,
    deviceLabel = phoneText("android.phone.solstone.phone"),
    currentDeviceLabel = { phoneText("android.phone.solstone.phone") },
    handlesPairLinks = true,
    qrBackend = QrBackend.Camera2,
    previewHeightPx = 480,
    ownerButtonStyle = ::phoneOwnerButtonStyle,
    ownerTextStyle = ::phoneOwnerTextStyle,
    declaredCaptureForegroundTypes = PHONE_DECLARED_CAPTURE_FOREGROUND_TYPES,
    matchForegroundTypesToWishes = true,
    registerScreenSource = true,
    registerCalendarSource = true,
    registerObsidianSource = true,
    registerScreenshotsSource = true,
    registerFoldersSource = true,
    permissionAskedElsewhere = ::glowAskedForSource,
    permissions = { sdkInt ->
        if (sdkInt >= 33) {
            arrayOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.CAMERA,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        } else {
            arrayOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.CAMERA,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            )
        }
    },
    pairingAccessoryFactory = { context, onConfirmed ->
        val stores = syncStores(context)
        val displayedPairing = currentPairing(stores)
        createPhonePairingMarkView(
            context = context,
            coordinator = stores.journalIdentityCoordinator,
            onConfirmed = onConfirmed,
            currentPairing = { currentPairing(stores) },
            requestMark = { requestPairingMark(stores) },
            onMismatch = {
                displayedPairing?.let { performPhoneMismatch(stores, it) } ?: PairingMismatchResult.LocalFailure
            },
            onYes = { presented ->
                performPhoneConfirm(context, stores, presented.clientCertFingerprint)
            },
            onHelp = {
                context.openUrl(app.solstone.observer.formfactor.phone.SUPPORT_SITE_URL)
            },
        )
    },
)
