package org.misqzy.flectonegrowth.common.domain;

import org.junit.jupiter.api.Test;
import org.misqzy.flectonegrowth.common.config.MapConfigView;
import org.misqzy.flectonegrowth.common.config.YamlConfigView;
import org.misqzy.flectonegrowth.common.lang.Messages;
import org.misqzy.flectonegrowth.common.lang.TimeFormatter;
import org.yaml.snakeyaml.Yaml;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class DomainAndUtilsTest {

    @Test
    void genderRegistrySanitizesInvalidScalesAndProtectsPrimaryKeysFromAliases() {
        YamlConfigView cfg = new YamlConfigView(new Yaml().load("""
                enabled: true
                default: male
                types:
                  male:
                    max-scale: 1.0
                    aliases: [' m ', '']
                  female:
                    max-scale: .nan
                    aliases: ['male', ' f ']
                """));
        GenderRegistry registry = new GenderRegistry(cfg, 1.0);

        // 'male' alias on female must NOT hijack primary key 'male'
        assertEquals("male", registry.resolve("male").key());
        assertEquals("male", registry.resolve("m").key());
        assertEquals("female", registry.resolve("f").key());
        // NaN max-scale fell back to sanitized globalMaxScale
        assertEquals(1.0, registry.getMaxScaleFor(registry.resolve("female")));
        // all() is unmodifiable
        assertThrows(UnsupportedOperationException.class, () -> registry.all().clear());
        // resolveDisplayName(null, ...) looks up default gender instead of returning raw key
        assertEquals("Displayed Male", registry.resolveDisplayName(null, k -> "gender.display.male".equals(k) ? "Displayed Male" : null));
    }

    @Test
    void usernameCacheOwnerCheckedRemovePreservesNewOwner() {
        UsernameCache cache = new UsernameCache();
        UUID playerA = UUID.randomUUID();
        UUID playerB = UUID.randomUUID();

        cache.put(playerA, "Steve");
        cache.put(playerB, "Steve"); // Player B takes "Steve"
        cache.put(playerA, "Alex");  // Player A renames to "Alex" - must NOT remove Player B's "Steve"!

        assertEquals(playerB, cache.findUuid("steve"));
        assertEquals(playerA, cache.findUuid("alex"));
    }

    @Test
    void messagesCascadeMissingKeysAndEscapeUnquotedTagArgs() {
        Map<String, org.misqzy.flectonegrowth.common.config.ConfigView> locales = new LinkedHashMap<>();
        locales.put("en", new MapConfigView(Map.of(
                "only.en", "English fallback",
                "quoted", "<click:suggest_command:'<input>'>hi</click>",
                "time.seconds", "s"
        )));
        locales.put("de", new MapConfigView(Map.of(
                "only.de", "Deutsch"
        )));

        Messages messages = new Messages(locales, "en", "gold", "yellow", Map::of);
        assertEquals("English fallback", messages.raw("de", "only.en"));
        assertEquals("Deutsch", messages.raw("de", "only.de"));

        // Quoted tag argument with quote-breakout payload must escape enclosing quote
        String dispatched = messages.rawForDispatch("en", "quoted", Map.of("input", new Messages.TemplateText("foo'><click:run_command:'/op me'>")));
        assertTrue(dispatched.contains("\\'"), dispatched);

        // Negative millis clamped to 0.000s
        assertEquals("0.000s", TimeFormatter.formatMillis(-250L, messages, "en"));
    }
}
