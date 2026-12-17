package org.misqzy.flectonegrowth.bukkit;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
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
}
