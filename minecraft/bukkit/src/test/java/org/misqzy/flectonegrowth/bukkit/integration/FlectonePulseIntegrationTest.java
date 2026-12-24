package org.misqzy.flectonegrowth.bukkit.integration;

import net.flectone.pulse.AddonInitializer;
import net.flectone.pulse.annotation.Addon;
import org.junit.jupiter.api.Test;
import org.misqzy.flectonegrowth.bukkit.BuildVersion;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FlectonePulseIntegrationTest {

    @Test
    void addonClassHasValidFlectonePulse116MetadataAndNoPublicNoArgConstructor() {
        Class<FlectonePulseLifecycleListener.FlectoneGrowthAddon> clazz =
                FlectonePulseLifecycleListener.FlectoneGrowthAddon.class;

        assertTrue(Modifier.isPublic(clazz.getModifiers()));
        assertTrue(AddonInitializer.class.isAssignableFrom(clazz));

        Addon meta = clazz.getAnnotation(Addon.class);
        assertNotNull(meta, "FlectoneGrowthAddon must be annotated with @Addon");
        assertEquals("flectonegrowth", meta.id());
        assertTrue(AddonInitializer.ID_PATTERN.matcher(meta.id()).matches());
        assertEquals("FlectoneGrowth", meta.name());
        assertEquals(BuildVersion.VERSION, meta.version());
        assertArrayEquals(new String[]{"MISQZY"}, meta.authors());

        // External plugin-registered addons must not expose a public no-arg constructor
        // (AddonAnnotationProcessor treats those as standalone FlectonePulse/addons/ jars).
        for (Constructor<?> ctor : clazz.getDeclaredConstructors()) {
            boolean publicNoArg = Modifier.isPublic(ctor.getModifiers()) && ctor.getParameterCount() == 0;
            assertFalse(publicNoArg, "External addon should not expose a public no-arg constructor");
        }
    }

    @Test
    void outerIntegrationClassesKeepFlectonePulseTypesOutOfSignatures() {
        // Bukkit reflects over Listener methods and softdepend callers must link without FlectonePulse present.
        for (Class<?> outer : List.of(
                FlectonePulseAccess.class,
                FlectonePulseColorResolver.class,
                FlectonePulseHealthCheck.class,
                FlectonePulseLifecycleListener.class,
                FlectonePulseMessageDispatcher.class,
                FlectonePulseServerIdResolver.class
        )) {
            for (Field field : outer.getDeclaredFields()) {
                assertFalse(field.getType().getName().startsWith("net.flectone.pulse."),
                        outer.getSimpleName() + "." + field.getName() + " leaks FlectonePulse type " + field.getType());
            }
            for (Method method : outer.getDeclaredMethods()) {
                assertFalse(method.getReturnType().getName().startsWith("net.flectone.pulse."),
                        outer.getSimpleName() + "#" + method.getName() + " leaks FlectonePulse return type");
                for (Class<?> param : method.getParameterTypes()) {
                    assertFalse(param.getName().startsWith("net.flectone.pulse."),
                            outer.getSimpleName() + "#" + method.getName() + " leaks FlectonePulse param " + param);
                }
            }
        }
    }

    @Test
    void messageDispatcherDisablesChatModerationAndSpamFlagsOn116() {
        List<String> flags = FlectonePulseMessageDispatcher.disabledFlagNames();
        assertTrue(flags.contains("LEGACY_COLOR_CONVERSION"));
        assertTrue(flags.contains("REMOVE_DISABLED_TAGS"));
        assertTrue(flags.contains("VIOLATION_PROCESSING"));
        assertTrue(flags.contains("SPAM_MODULE"));
        assertTrue(flags.contains("USE_CACHE"));
        assertEquals(19, flags.size());
    }

    @Test
    void healthCheckFormatsAddonRegistrationModes() {
        assertEquals("on", FlectonePulseHealthCheck.formatAddonMode(FlectonePulseLifecycleListener.RegistrationMode.ADDON));
        assertEquals("legacy", FlectonePulseHealthCheck.formatAddonMode(FlectonePulseLifecycleListener.RegistrationMode.LEGACY));
        assertEquals("pending", FlectonePulseHealthCheck.formatAddonMode(FlectonePulseLifecycleListener.RegistrationMode.NONE));
        assertEquals("pending", FlectonePulseHealthCheck.formatAddonMode(null));
    }
}
