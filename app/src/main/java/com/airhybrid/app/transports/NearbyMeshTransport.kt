package com.airhybrid.app.transports

import android.content.Context
import com.airhybrid.app.core.HybridPacket
import com.airhybrid.app.core.Peer
import com.airhybrid.app.core.RouteMode
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Google Nearby Connections API (Strategy.P2P_CLUSTER) offline mesh transport.
 *
 * - NO API key required (free Google Play Services local P2P over Wi-Fi/Wi-Fi Direct/BLE).
 * - Gracefully disables itself if Google Play Services is absent, falling back automatically
 *   to LanTransport + legacy Wi-Fi Direct/Bluetooth MeshTransport.
 * - Automatically advertises, discovers, connects, and exchanges encrypted HybridPackets
 *   plus triggers onPeerConnected so pending DTN/Store-and-Forward packets flush instantly.
 */
class NearbyMeshTransport(
    context: Context,
    private val localDeviceId: String,
    private val localDisplayName: () -> String,
    private val localUsername: () -> String,
    private val localUserId: () -> String = { "" },
    private val onPeerDiscovered: (Peer) -> Unit,
    private val onPeerConnected: (String) -> Unit,
    private val onPacketReceived: (HybridPacket) -> Unit
) {

    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    private val connectedEndpoints = ConcurrentHashMap<String, String>() // endpointId -> displayName
    private var connectionsClient: ConnectionsClient? = null

    fun isAvailable(): Boolean {
        return runCatching {
            GoogleApiAvailability.getInstance()
                .isGooglePlayServicesAvailable(appContext) == ConnectionResult.SUCCESS
        }.getOrDefault(false)
    }

    fun hasConnectedPeers(): Boolean = connectedEndpoints.isNotEmpty()

    fun connectedCount(): Int = connectedEndpoints.size

    fun start() {
        if (!isAvailable()) return
        if (!running.compareAndSet(false, true)) return
        runCatching {
            val client = Nearby.getConnectionsClient(appContext)
            connectionsClient = client
            startAdvertising(client)
            startDiscovery(client)
        }.onFailure {
            running.set(false)
        }
    }

    fun restartDiscovery() {
        if (!isAvailable()) return
        val client = connectionsClient ?: run {
            start()
            return
        }
        runCatching {
            client.stopDiscovery()
            startDiscovery(client)
            client.stopAdvertising()
            startAdvertising(client)
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching {
            connectionsClient?.stopAdvertising()
            connectionsClient?.stopDiscovery()
            connectionsClient?.stopAllEndpoints()
        }
        connectedEndpoints.clear()
        connectionsClient = null
    }

    fun sendPacket(packet: HybridPacket): Boolean {
        val client = connectionsClient ?: return false
        if (connectedEndpoints.isEmpty()) return false
        val bytes = packet.toJson().toByteArray(Charsets.UTF_8)
        val payload = Payload.fromBytes(bytes)
        var sentAny = false
        connectedEndpoints.keys.toList().forEach { endpointId ->
            runCatching {
                client.sendPayload(endpointId, payload)
                sentAny = true
            }
        }
        return sentAny
    }

    fun sendPacketToEndpoint(endpointId: String, packet: HybridPacket): Boolean {
        val client = connectionsClient ?: return false
        val bytes = packet.toJson().toByteArray(Charsets.UTF_8)
        return runCatching {
            client.sendPayload(endpointId, Payload.fromBytes(bytes))
            true
        }.getOrDefault(false)
    }

    private fun startAdvertising(client: ConnectionsClient) {
        val endpointMeta = buildEndpointMeta()
        val options = AdvertisingOptions.Builder()
            .setStrategy(Strategy.P2P_CLUSTER)
            .build()
        client.startAdvertising(endpointMeta, SERVICE_ID, lifecycleCallback, options)
    }

    private fun startDiscovery(client: ConnectionsClient) {
        val options = DiscoveryOptions.Builder()
            .setStrategy(Strategy.P2P_CLUSTER)
            .build()
        client.startDiscovery(SERVICE_ID, discoveryCallback, options)
    }

    private fun buildEndpointMeta(): String {
        val name = localDisplayName().take(16).replace("|", "")
        val user = localUsername().take(16).replace("|", "")
        val uid = localUserId().take(10).replace("|", "")
        return "$localDeviceId|$user|$name|$uid"
    }

    private fun parseEndpointMeta(endpointId: String, raw: String): Peer {
        val parts = raw.split("|")
        val id = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: "nb_$endpointId"
        val user = parts.getOrNull(1).orEmpty()
        val name = parts.getOrNull(2)?.takeIf { it.isNotBlank() } ?: user.ifBlank { "Nearby" }
        val uid = parts.getOrNull(3).orEmpty()
        return Peer(
            id = id,
            name = name,
            username = user,
            userId = uid,
            lastSeen = System.currentTimeMillis(),
            route = RouteMode.MESH,
            meshEndpointId = endpointId
        )
    }

    private val discoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            val peer = parseEndpointMeta(endpointId, info.endpointName)
            if (peer.id == localDeviceId) return
            onPeerDiscovered(peer)

            // Automatically connect in P2P_CLUSTER mode (no manual "Find" or tap needed!)
            runCatching {
                connectionsClient?.requestConnection(
                    buildEndpointMeta(),
                    endpointId,
                    lifecycleCallback
                )
            }
        }

        override fun onEndpointLost(endpointId: String) {
            connectedEndpoints.remove(endpointId)
        }
    }

    private val lifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            val peer = parseEndpointMeta(endpointId, info.endpointName)
            if (peer.id == localDeviceId) {
                runCatching { connectionsClient?.rejectConnection(endpointId) }
                return
            }
            onPeerDiscovered(peer)
            connectedEndpoints[endpointId] = info.endpointName
            // Seamless auto-accept for encrypted blind-relay mesh
            runCatching {
                connectionsClient?.acceptConnection(endpointId, payloadCallback)
            }
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            when (result.status.statusCode) {
                ConnectionsStatusCodes.STATUS_OK -> {
                    onPeerConnected(endpointId)
                }
                ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED,
                ConnectionsStatusCodes.STATUS_ERROR -> {
                    connectedEndpoints.remove(endpointId)
                }
            }
        }

        override fun onDisconnected(endpointId: String) {
            connectedEndpoints.remove(endpointId)
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (payload.type == Payload.Type.BYTES) {
                val bytes = payload.asBytes() ?: return
                val text = String(bytes, Charsets.UTF_8)
                HybridPacket.fromJson(text)?.let(onPacketReceived)
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {}
    }

    companion object {
        const val SERVICE_ID = "com.airhybrid.app.MESH_CLUSTER_V2"
    }
}
