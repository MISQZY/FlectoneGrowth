package org.misqzy.flectonegrowth.velocity;

import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.ChannelIdentifier;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;

/**
 * Pure byte relay for the {@code flectonegrowth:sync} plugin-messaging
 * channel. Deliberately has no dependency on core: it never decodes a
 * {@code SyncMessage}, it just forwards whatever bytes arrive on this
 * channel from one backend server to every other connected backend server.
 */
@Plugin(
        id = "flectonegrowth",
        name = "FlectoneGrowth-Velocity",
        version = BuildVersion.VERSION,
        authors = {"MISQZY"},
        description = "Relays FlectoneGrowth cross-server cache-invalidation messages between backend servers."
)
@RequiredArgsConstructor(onConstructor_ = @Inject)
public final class FlectoneGrowthVelocityPlugin {

    private static final ChannelIdentifier CHANNEL = MinecraftChannelIdentifier.from("flectonegrowth:sync");
    /** Matches {@code SyncMessageCodec.MAX_PAYLOAD_BYTES} to prevent amplification of oversized/empty frames. */
    static final int MAX_PAYLOAD_BYTES = 1024;

    private final ProxyServer server;
    private final Logger logger;

    @Subscribe
    public void onProxyInitialize(ProxyInitializeEvent event) {
        server.getChannelRegistrar().register(CHANNEL);
        logger.info("Enabled v{} (sync channel: {})", BuildVersion.VERSION, CHANNEL.getId());
    }

    @Subscribe
    public void onPluginMessage(PluginMessageEvent event) {
        if (!event.getIdentifier().equals(CHANNEL)) return;
        if (!event.getResult().isAllowed()) return;

        // ALWAYS consume every packet on this internal channel BEFORE inspecting
        // the source: Velocity's default ForwardResult is forward(), so returning
        // early for a client-originated packet would let a modded client spoof
        // SyncMessages straight into the backend server.
        event.setResult(PluginMessageEvent.ForwardResult.handled());

        if (!(event.getSource() instanceof ServerConnection source)) {
            logger.debug("Dropped non-server plugin message on {} from {}", CHANNEL.getId(), event.getSource());
            return;
        }

        RegisteredServer sourceServer = source.getServer();
        var sourceInfo = sourceServer.getServerInfo();
        byte[] data = event.getData();
        if (data == null || data.length == 0 || data.length > MAX_PAYLOAD_BYTES) {
            logger.warn("Dropped invalid sync payload ({} bytes) on {} from server {}",
                    data == null ? 0 : data.length, CHANNEL.getId(), sourceInfo.getName());
            return;
        }
        for (RegisteredServer other : server.getAllServers()) {
            if (other.equals(sourceServer) || other.getServerInfo().equals(sourceInfo)) continue;
            try {
                other.sendPluginMessage(CHANNEL, data);
            } catch (RuntimeException e) {
                logger.warn("Failed to relay sync message to server {}: {}",
                        other.getServerInfo().getName(), e.getMessage());
            }
        }
    }
}
