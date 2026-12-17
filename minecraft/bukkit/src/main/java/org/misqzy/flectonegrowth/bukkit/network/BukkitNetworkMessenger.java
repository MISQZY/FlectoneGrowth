package org.misqzy.flectonegrowth.bukkit.network;

import lombok.RequiredArgsConstructor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.misqzy.flectonegrowth.common.network.NetworkMessenger;
import org.misqzy.flectonegrowth.common.network.SyncMessage;
import org.misqzy.flectonegrowth.common.network.SyncMessageCodec;

import java.util.function.Consumer;

/**
 * Implements {@link NetworkMessenger} over Bukkit plugin messaging. Bukkit
 * only lets a plugin message be sent <i>through</i> an online player - there is
 * no server-to-proxy channel independent of a player connection - so
 * {@link #broadcast} picks any currently online player on this backend server
 * as the carrier. If this backend server has zero online players at the moment
 * {@link #broadcast} runs, the message cannot be sent and is dropped (sibling
 * servers still pick up persisted DB changes on join/reload).
 */
@RequiredArgsConstructor
public final class BukkitNetworkMessenger implements NetworkMessenger, PluginMessageListener {

    private final JavaPlugin plugin;
    private volatile Consumer<SyncMessage> handler;

    public void register() {
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, SyncMessageCodec.CHANNEL);
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, SyncMessageCodec.CHANNEL, this);
    }

    public void unregister() {
        this.handler = null;
        plugin.getServer().getMessenger().unregisterOutgoingPluginChannel(plugin, SyncMessageCodec.CHANNEL);
        plugin.getServer().getMessenger().unregisterIncomingPluginChannel(plugin, SyncMessageCodec.CHANNEL, this);
    }

    @Override
    public void broadcast(SyncMessage message) {
        Player carrier = Bukkit.getServer().getOnlinePlayers().stream()
                .filter(p -> p.getListeningPluginChannels().contains(SyncMessageCodec.CHANNEL))
                .findAny()
                .orElse(null);
        if (carrier == null) {
            plugin.getLogger().fine("Sync message " + message.type() + " for " + message.playerUuid()
                    + " not relayed: no online player listening on " + SyncMessageCodec.CHANNEL);
            return;
        }
        try {
            carrier.sendPluginMessage(plugin, SyncMessageCodec.CHANNEL, SyncMessageCodec.encode(message));
        } catch (RuntimeException e) {
            org.misqzy.flectonegrowth.common.log.PluginLog.warn(plugin.getLogger(), "Sending sync message", e);
        }
    }

    @Override
    public void onReceive(Consumer<SyncMessage> handler) {
        this.handler = handler;
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] bytes) {
        if (!SyncMessageCodec.CHANNEL.equals(channel)) return;
        Consumer<SyncMessage> currentHandler = handler;
        if (currentHandler == null) return;
        SyncMessage message;
        try {
            message = SyncMessageCodec.decode(bytes);
        } catch (IllegalArgumentException e) {
            org.misqzy.flectonegrowth.common.log.PluginLog.warn(plugin.getLogger(), "Decoding sync message", e);
            return;
        }
        currentHandler.accept(message);
    }
}
