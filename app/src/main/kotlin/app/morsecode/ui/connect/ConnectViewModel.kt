package app.morsecode.ui.connect

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.morsecode.core.data.repository.DeviceRepository
import app.morsecode.core.data.settings.SettingsRepository
import app.morsecode.core.model.DeviceKind
import app.morsecode.core.model.FeatureArea
import app.morsecode.core.model.FeatureReadiness
import app.morsecode.core.model.MorseFormatters
import app.morsecode.core.model.Peer
import app.morsecode.core.model.RecentDevice
import app.morsecode.core.transfer.session.DiscoveredPeer
import app.morsecode.transfer.LanTransferCoordinator.ConnectionState
import app.morsecode.transfer.LanTransferGateway
import app.morsecode.transfer.PairingPromptState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

public data class ConnectUiState(
    /** Live peers from discovery; empty until the first beacon round lands. */
    val peers: List<Peer> = emptyList(),
    val recentDevices: List<RecentDevice> = emptyList(),
    val deviceName: String = "",
    val webSharePort: Int = 0,
    val webShareRunning: Boolean = false,
    /**
     * False while no discovery transport is delivered, so the radar stays still instead of
     * lying. Derived from [FeatureReadiness], and the peers above stay empty in that world
     * because nothing is feeding them.
     */
    val discoveryLive: Boolean = false,
    val scanning: Boolean = false,
)

/**
 * The Connect destination's live state: real discovery, real pairing, real connection.
 *
 * Discovery starts with this view model (the screen the user opens to find a phone) and is
 * not stopped when it clears: the coordinator's lease outlives the screen so an incoming
 * pairing can still arrive from another tab, and the lease ends with the process or an
 * explicit disconnect. Every prompt and connection transition the screens draw comes from
 * the [LanTransferGateway] flows -- nothing here invents a peer, a scan or a status.
 */
@HiltViewModel
public class ConnectViewModel @Inject constructor(
    private val devices: DeviceRepository,
    settings: SettingsRepository,
    private val formatters: MorseFormatters,
    private val gateway: LanTransferGateway,
) : ViewModel() {

    /** The pairing question awaiting a human, if any. Drives [PairingPromptHost]. */
    public val prompts: StateFlow<PairingPromptState.Prompt?> = gateway.prompts

    /** Where the session lifecycle stands: idle, discovering, connecting, pairing, connected. */
    public val connection: StateFlow<ConnectionState> = gateway.connection

    private val scanning = MutableStateFlow(false)

    public val state: StateFlow<ConnectUiState> = combine(
        devices.observeRecentDevices(),
        settings.settings,
        gateway.peers,
        gateway.connection,
    ) { recent, prefs, discovered, conn ->
        ConnectUiState(
            peers = discovered.map { it.toUiPeer() },
            recentDevices = recent,
            deviceName = prefs.deviceName ?: "",
            webSharePort = prefs.webSharePort,
            webShareRunning = prefs.webShareEnabled && FeatureReadiness.isAvailable(FeatureArea.WEBSHARE_SERVER),
            discoveryLive = FeatureReadiness.isAvailable(FeatureArea.LAN_TRANSPORT) ||
                FeatureReadiness.isAvailable(FeatureArea.NEARBY_TRANSPORT),
            scanning = conn is ConnectionState.Discovering ||
                conn is ConnectionState.Connecting ||
                conn is ConnectionState.Pairing,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS),
        initialValue = ConnectUiState(),
    )

    init {
        // Opening Connect is the user's "find a phone" gesture; discovery is contextual, not
        // a launch-time behaviour.
        gateway.startDiscovery()
    }

    /**
     * (Re)starts discovery. The screen calls this again after the user answers the Nearby
     * runtime-permission request: the coordinator starts exactly the transports that are
     * still missing, so a grant begins Nearby discovery without disturbing LAN.
     */
    public fun startDiscovery() {
        gateway.startDiscovery()
    }

    /** Connects to the discovered peer with this instance id and begins pairing. */
    public fun connect(peerId: String) {
        val peer = gateway.peers.value.firstOrNull { it.peerInstanceId.value == peerId } ?: return
        gateway.connectSelected(peer)
    }

    /** The advertised name for a peer instance id from the latest discovery snapshot. */
    public fun peerNameFor(peerInstanceId: String): String? = gateway.peerNameFor(peerInstanceId)

    /** Withdraws the visible pairing prompt without answering it. */
    public fun dismissPrompt() = gateway.dismissPrompt()

    /** "Clear" on the Recent devices section: a real delete of persisted rows. */
    public fun clearRecentDevices() {
        viewModelScope.launch { devices.clearRecentDevices() }
    }

    public fun forgetDevice(peerId: String) {
        viewModelScope.launch { devices.forget(peerId) }
    }

    public fun relativeTime(epochMillis: Long): String = formatters.relativeTime(epochMillis)

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}

/** The UI's peer shape, honestly derived: name and transport from the advertisement itself. */
private fun DiscoveredPeer.toUiPeer(): Peer {
    val name = advertisement.displayName
    return Peer(
        peerId = peerInstanceId.value,
        displayName = name,
        endpointId = advertisement.endpoint.opaqueValue,
        transport = advertisement.transport,
        deviceKind = DeviceKind.UNKNOWN,
        avatarLetter = name.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar(),
        colorSeed = peerInstanceId.value,
        detail = advertisement.transport.id,
        appVersion = advertisement.appVersion.takeIf { it.isNotBlank() },
        supportsResume = advertisement.capabilities.resumeSupported,
    )
}
