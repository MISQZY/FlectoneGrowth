package org.misqzy.flectonegrowth.bukkit;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.md_5.bungee.api.ChatColor;
import net.md_5.bungee.api.chat.BaseComponent;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LegacyTextCompatTest {

    @Test
    void serializeForPaperEmitsLegacyCamelCaseAndModernSnakeCaseEvents() {
        Component component = Component.text("Click me")
                .clickEvent(ClickEvent.suggestCommand("/height "))
                .hoverEvent(HoverEvent.showText(Component.text("Set height")));

        String json = LegacyText.serializeForPaper(component);
        // Must include camelCase keys for Paper 1.20.5-1.21.4 (Adventure 4.16-4.19)
        assertTrue(json.contains("\"clickEvent\""), "Missing camelCase clickEvent for Paper 1.20.5-1.21.4: " + json);
        assertTrue(json.contains("\"hoverEvent\""), "Missing camelCase hoverEvent for Paper 1.20.5-1.21.4: " + json);
        // And modern snake_case keys for Paper 1.21.5+ / 26.2 (Adventure 4.20+/5.x)
        assertTrue(json.contains("\"click_event\""), "Missing snake_case click_event for Paper 1.21.5+: " + json);
        assertTrue(json.contains("\"hover_event\""), "Missing snake_case hover_event for Paper 1.21.5+: " + json);
    }

    @Test
    @SuppressWarnings("deprecation")
    void toBungeePreservesHexColorDecorationsClickHoverAndChildren() {
        Component component = Component.text("Height: ")
                .color(TextColor.color(0xA6D8FF))
                .decorate(TextDecoration.BOLD)
                .append(Component.text("1.88 m")
                        .color(TextColor.color(0x5494FF))
                        .clickEvent(ClickEvent.suggestCommand("/height 1.88"))
                        .hoverEvent(HoverEvent.showText(Component.text("Apply height"))));

        BaseComponent[] out = LegacyText.toBungee(component);
        assertEquals(1, out.length);
        BaseComponent root = out[0];
        assertEquals(ChatColor.of("#A6D8FF"), root.getColor());
        assertTrue(root.isBold());
        assertNotNull(root.getExtra());
        assertEquals(1, root.getExtra().size());

        BaseComponent child = root.getExtra().get(0);
        assertEquals(ChatColor.of("#5494FF"), child.getColor());
        assertNotNull(child.getClickEvent());
        assertEquals(net.md_5.bungee.api.chat.ClickEvent.Action.SUGGEST_COMMAND, child.getClickEvent().getAction());
        assertEquals("/height 1.88", child.getClickEvent().getValue());
        assertNotNull(child.getHoverEvent());
        assertEquals(net.md_5.bungee.api.chat.HoverEvent.Action.SHOW_TEXT, child.getHoverEvent().getAction());
    }
}
