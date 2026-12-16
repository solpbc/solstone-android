// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.identity.file

import android.content.Context
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.IdentityStore
import app.solstone.core.identity.PersistenceIssue
import app.solstone.core.identity.StoreInspectResult
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.EndpointStore

class PairingBoundary internal constructor(internal val slot: KeyedSlot) {
    companion object {
        fun device(context: Context) = PairingBoundary(KeyedSlot.open(context))
    }

    internal fun permitsLegacy(): Boolean = try {
        slot.permitsLegacy()
    } catch (_: Exception) {
        false
    }
}

// SyncStores also supplies the old standalone store interfaces. Never let
// these readers bypass the graph when a sealed or mixed record is present.
private val blocked = StoreInspectResult.Unreadable(PersistenceIssue.PERSISTENCE_FAILED, "pairing unavailable")

internal fun FilePairingGraph.identities(store: IdentityStore) = object : IdentityStore {
    override fun load() = legacyRead(store::load)
    override fun inspect() = legacyRead(store::inspect) ?: blocked
    override fun clear() = legacyWrite(store::clear)
    override fun save(home: PairedHome) = legacyWrite { store.save(home) }
}

internal fun FilePairingGraph.credentials(store: ClientCredentialStore) = object : ClientCredentialStore {
    override fun load() = legacyRead(store::load)
    override fun inspect() = legacyRead(store::inspect) ?: blocked
    override fun clear() = legacyWrite(store::clear)
    override fun save(credential: ClientCredential) = legacyWrite { store.save(credential) }
}

internal fun FilePairingGraph.endpoints(store: EndpointStore) = object : EndpointStore {
    override fun load() = legacyRead(store::load)
    override fun loadAll() = legacyRead(store::loadAll).orEmpty()
    override fun inspect() = legacyRead(store::inspect) ?: blocked
    override fun clear() = legacyWrite(store::clear)
    override fun save(endpoint: DirectEndpoint) = legacyWrite { store.save(endpoint) }
}
