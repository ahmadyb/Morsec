package app.morsecode.transport.lan.di

import android.content.Context
import app.morsecode.core.transfer.session.PeerDiscoveryProvider
import app.morsecode.transport.lan.LanPeerDiscoveryProvider
import app.morsecode.transport.lan.NearbyPeerDiscoveryProvider
import app.morsecode.transport.lan.security.pairing.LanPairingPrompter
import app.morsecode.transport.nearby.GmsNearbyClient
import app.morsecode.transport.nearby.NearbyAvailabilityChecker
import app.morsecode.transport.nearby.NearbyConnectionsTransport
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Qualifier
import javax.inject.Singleton

/** Selects the LAN (UDP/TCP) discovery provider when several providers are bound. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
public annotation class LanDiscoveryProvider

/** Selects the Nearby Connections discovery provider when several providers are bound. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
public annotation class NearbyDiscoveryProvider

/**
 * Production bindings for the two peer discovery providers. Obtaining a binding allocates no
 * sockets, starts no GMS work and takes no Android locks: construction is inert, and each
 * provider does real work only inside its explicit `start`. The coordinator injects both
 * behind `Provider`, so the Nearby provider (and the GMS client inside it) is not even
 * constructed until Nearby discovery is actually started.
 */
@Module
@InstallIn(SingletonComponent::class)
public object LanTransportModule {

    @Provides
    @Singleton
    @LanDiscoveryProvider
    public fun provideLanPeerDiscoveryProvider(
        @ApplicationContext context: Context,
        pairingPrompter: LanPairingPrompter,
    ): PeerDiscoveryProvider = LanPeerDiscoveryProvider(context = context, pairingPrompter = pairingPrompter)

    @Provides
    @Singleton
    @NearbyDiscoveryProvider
    public fun provideNearbyPeerDiscoveryProvider(
        @ApplicationContext context: Context,
        pairingPrompter: LanPairingPrompter,
    ): PeerDiscoveryProvider = NearbyPeerDiscoveryProvider(
        connectionsTransport = NearbyConnectionsTransport(GmsNearbyClient(context)),
        availabilityChecker = NearbyAvailabilityChecker(context),
        pairingPrompter = pairingPrompter,
    )
}
