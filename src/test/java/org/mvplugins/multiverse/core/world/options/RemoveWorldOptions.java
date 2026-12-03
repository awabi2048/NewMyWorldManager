package org.mvplugins.multiverse.core.world.options;

/** Test-only reflection fixture; never shipped in the plugin JAR. */
public final class RemoveWorldOptions {
    public final Object world;
    public boolean save;
    public boolean unload;
    private RemoveWorldOptions(Object world) { this.world = world; }
    public static RemoveWorldOptions world(Object world) { return new RemoveWorldOptions(world); }
    public RemoveWorldOptions saveBukkitWorld(boolean value) { save = value; return this; }
    public RemoveWorldOptions unloadBukkitWorld(boolean value) { unload = value; return this; }
}
