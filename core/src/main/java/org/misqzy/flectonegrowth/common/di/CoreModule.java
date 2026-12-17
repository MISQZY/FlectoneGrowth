package org.misqzy.flectonegrowth.common.di;

import com.google.inject.AbstractModule;
import com.google.inject.Provides;
import com.google.inject.Singleton;
import lombok.RequiredArgsConstructor;
import org.misqzy.flectonegrowth.common.network.NetworkMessenger;
import org.misqzy.flectonegrowth.common.platform.Platform;
import org.misqzy.flectonegrowth.common.platform.PlayerLookup;
import org.misqzy.flectonegrowth.common.platform.Scheduler;
import org.misqzy.flectonegrowth.common.config.CoreConfig;
import org.misqzy.flectonegrowth.common.domain.GenderRegistry;
import org.misqzy.flectonegrowth.common.domain.ProfileCache;
import org.misqzy.flectonegrowth.common.domain.UsernameCache;
import org.misqzy.flectonegrowth.common.storage.Storage;

import java.util.function.Supplier;

/**
 * Binds the pieces every platform shares. {@link Platform},
 * {@link Scheduler}, {@link NetworkMessenger}
 * and {@link PlayerLookup} are intentionally
 * <b>not</b> bound here - each platform module supplies its own Guice module
 * for those, since only the platform knows how to implement them.
 *
 * <p>{@link CoreConfig}, {@link Storage} and {@link GenderRegistry} are
 * provided dynamically via suppliers backed by {@link FlectoneGrowthCore}'s
 * atomic state snapshot (not {@code @Singleton}), so any injector lookup after
 * {@code /flectonegrowth reload} sees the current reloaded instances instead of
 * stale startup objects.</p>
 */
@RequiredArgsConstructor
public final class CoreModule extends AbstractModule {

    private final Supplier<CoreConfig> configSupplier;
    private final Supplier<Storage> storageSupplier;
    private final Supplier<GenderRegistry> genderRegistrySupplier;

    @Override
    protected void configure() {
        bind(ProfileCache.class).in(Singleton.class);
        bind(UsernameCache.class).in(Singleton.class);
    }

    @Provides
    CoreConfig provideConfig() {
        return configSupplier.get();
    }

    @Provides
    Storage provideStorage() {
        return storageSupplier.get();
    }

    @Provides
    GenderRegistry provideGenderRegistry() {
        return genderRegistrySupplier.get();
    }
}
