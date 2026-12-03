package org.mvplugins.multiverse.core;

import java.util.ArrayList;
import java.util.List;
import org.mvplugins.multiverse.core.world.options.RemoveWorldOptions;

/** Minimal test-only model of the public reflection boundary. */
public final class MultiverseCoreApi {
    private static final MultiverseCoreApi INSTANCE = new MultiverseCoreApi();
    public final Manager manager = new Manager();
    public static MultiverseCoreApi get() { return INSTANCE; }
    public Manager getWorldManager() { return manager; }
    public static final class World {
        private final String name;
        private final String key;
        public World(String name, String key) { this.name = name; this.key = key; }
        public String getName() { return name; }
        public String getKey() { return key; }
    }
    public static final class Manager {
        public final List<World> worlds = new ArrayList<>();
        public int saves;
        public boolean touchedBukkitWorld;
        public List<World> getWorlds() { return List.copyOf(worlds); }
        public Attempt removeWorld(RemoveWorldOptions options) {
            touchedBukkitWorld |= options.save || options.unload;
            return new Attempt(worlds.remove(options.world));
        }
        public void saveWorldsConfig() { saves++; }
    }
    public static final class Attempt {
        private final boolean success;
        Attempt(boolean success) { this.success = success; }
        public boolean isSuccess() { return success; }
        public String getFailureReason() { return "test removal failed"; }
    }
}
