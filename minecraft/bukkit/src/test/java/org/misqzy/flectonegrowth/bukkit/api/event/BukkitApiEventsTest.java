package org.misqzy.flectonegrowth.bukkit.api.event;

import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.misqzy.flectonegrowth.common.service.ScaleMath;

import java.lang.reflect.Proxy;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class BukkitApiEventsTest {

    private static Player stubPlayer() {
        UUID id = UUID.randomUUID();
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getName" -> "Tester";
                    default -> null;
                }
        );
    }

    @Test
    void eventsExposeExpectedFieldsAndHandlerLists() {
        Player p = stubPlayer();

        PlayerScaleChangeEvent scale = new PlayerScaleChangeEvent(p, 0.5, 0.8, PlayerScaleChangeEvent.Reason.GROWTH_TICK);
        assertSame(p, scale.getPlayer());
        assertEquals(0.5, scale.getPreviousScale(), 1e-9);
        assertEquals(0.8, scale.getNewScale(), 1e-9);
        assertEquals(ScaleMath.toMeters(0.5), scale.getPreviousHeight(), 1e-9);
        assertEquals(ScaleMath.toMeters(0.8), scale.getNewHeight(), 1e-9);
        assertEquals(PlayerScaleChangeEvent.Reason.GROWTH_TICK, scale.getReason());
        assertSame(PlayerScaleChangeEvent.getHandlerList(), scale.getHandlers());

        PlayerGenderChangeEvent gender = new PlayerGenderChangeEvent(p, "male", "female", PlayerGenderChangeEvent.Reason.COMMAND);
        assertSame(p, gender.getPlayer());
        assertEquals("male", gender.getPreviousGender());
        assertEquals("female", gender.getNewGender());
        assertEquals(PlayerGenderChangeEvent.Reason.COMMAND, gender.getReason());
        assertSame(PlayerGenderChangeEvent.getHandlerList(), gender.getHandlers());

        PlayerMaxGrowthReachedEvent max = new PlayerMaxGrowthReachedEvent(p, "female", 0.9);
        assertSame(p, max.getPlayer());
        assertEquals("female", max.getGender());
        assertEquals(0.9, max.getScale(), 1e-9);
        assertEquals(ScaleMath.toMeters(0.9), max.getHeight(), 1e-9);
        assertSame(PlayerMaxGrowthReachedEvent.getHandlerList(), max.getHandlers());
    }
}
