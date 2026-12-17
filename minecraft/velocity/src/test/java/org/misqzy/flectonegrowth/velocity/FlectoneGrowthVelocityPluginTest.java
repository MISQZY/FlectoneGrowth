package org.misqzy.flectonegrowth.velocity;

import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.ChannelIdentifier;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerInfo;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FlectoneGrowthVelocityPluginTest {

    private static final ChannelIdentifier CHANNEL = MinecraftChannelIdentifier.from("flectonegrowth:sync");

    private static RegisteredServer fakeServer(String name, List<byte[]> received) {
        ServerInfo info = new ServerInfo(name, InetSocketAddress.createUnresolved("127.0.0.1", 25565));
        return (RegisteredServer) Proxy.newProxyInstance(
                RegisteredServer.class.getClassLoader(),
                new Class<?>[]{RegisteredServer.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getServerInfo" -> info;
                    case "sendPluginMessage" -> {
                        received.add((byte[]) args[1]);
                        yield true;
                    }
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "FakeServer(" + name + ")";
                    default -> null;
                });
    }

    private static ProxyServer fakeProxy(List<RegisteredServer> servers) {
        return (ProxyServer) Proxy.newProxyInstance(
                ProxyServer.class.getClassLoader(),
                new Class<?>[]{ProxyServer.class},
                (proxy, method, args) -> "getAllServers".equals(method.getName()) ? servers : null);
    }

    private static ServerConnection fakeServerConnection(RegisteredServer server) {
        return (ServerConnection) Proxy.newProxyInstance(
                ServerConnection.class.getClassLoader(),
                new Class<?>[]{ServerConnection.class},
                (proxy, method, args) -> "getServer".equals(method.getName()) ? server : null);
    }

    private static Player fakePlayer() {
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (proxy, method, args) -> "toString".equals(method.getName()) ? "FakePlayer" : null);
    }

    @Test
    void dropsClientOriginatedPacketsAndMarksHandled() {
        List<byte[]> s1Inbox = new ArrayList<>();
        List<byte[]> s2Inbox = new ArrayList<>();
        RegisteredServer s1 = fakeServer("s1", s1Inbox);
        RegisteredServer s2 = fakeServer("s2", s2Inbox);
        FlectoneGrowthVelocityPlugin plugin = new FlectoneGrowthVelocityPlugin(
                fakeProxy(List.of(s1, s2)), LoggerFactory.getLogger("test"));

        Player client = fakePlayer();
        ServerConnection target = fakeServerConnection(s1);
        PluginMessageEvent event = new PluginMessageEvent(client, target, CHANNEL, new byte[]{1, 2, 3});

        plugin.onPluginMessage(event);

        assertFalse(event.getResult().isAllowed(), "Client-originated sync packet MUST be consumed (handled), not forwarded");
        assertTrue(s1Inbox.isEmpty());
        assertTrue(s2Inbox.isEmpty());
    }

    @Test
    void relaysValidServerPacketsToOtherServersAndDropsOversizedPayloads() {
        List<byte[]> s1Inbox = new ArrayList<>();
        List<byte[]> s2Inbox = new ArrayList<>();
        RegisteredServer s1 = fakeServer("s1", s1Inbox);
        RegisteredServer s2 = fakeServer("s2", s2Inbox);
        FlectoneGrowthVelocityPlugin plugin = new FlectoneGrowthVelocityPlugin(
                fakeProxy(List.of(s1, s2)), LoggerFactory.getLogger("test"));

        ServerConnection source = fakeServerConnection(s1);
        Player carrier = fakePlayer();

        byte[] payload = new byte[]{1, 2, 3, 4};
        PluginMessageEvent validEvent = new PluginMessageEvent(source, carrier, CHANNEL, payload);
        plugin.onPluginMessage(validEvent);

        assertFalse(validEvent.getResult().isAllowed(), "Server sync packet must not leak to the player client");
        assertTrue(s1Inbox.isEmpty(), "Source server must not receive its own echo");
        assertEquals(1, s2Inbox.size());
        assertArrayEquals(payload, s2Inbox.get(0));

        // Oversized (> 1024 bytes) and empty payloads must be dropped before relay
        PluginMessageEvent oversized = new PluginMessageEvent(source, carrier, CHANNEL,
                new byte[FlectoneGrowthVelocityPlugin.MAX_PAYLOAD_BYTES + 1]);
        plugin.onPluginMessage(oversized);
        PluginMessageEvent empty = new PluginMessageEvent(source, carrier, CHANNEL, new byte[0]);
        plugin.onPluginMessage(empty);

        assertEquals(1, s2Inbox.size(), "Oversized and empty payloads must not be relayed");
    }
}
