package com.yattulab.sablesublevelapi;

import com.mojang.logging.LogUtils;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;

/**
 * Serves the position and the block model of every Sable sub-level (ships, aircraft
 * and cars built with Create: Aeronautics, and anything else Sable simulates) over
 * HTTP, so a BlueMap web script can draw them live.
 */
@Mod(SableSubLevelApiMod.MODID)
public final class SableSubLevelApiMod {
    public static final String MODID = "sablesublevelapi";
    static final Logger LOGGER = LogUtils.getLogger();

    // 20 TPS / 4 = 5 snapshots per second.
    private static final int SNAPSHOT_EVERY_TICKS = 4;
    // Check every 5 seconds whether the last-known positions need writing to disk.
    private static final int SAVE_EVERY_TICKS = 100;

    private final String version;
    private ApiServer apiServer;
    private int tick;

    public SableSubLevelApiMod(ModContainer container) {
        version = container.getModInfo().getVersion().toString();
        container.registerConfig(ModConfig.Type.COMMON, Config.SPEC);
        SubLevelPrbmRenderer.install();

        NeoForge.EVENT_BUS.addListener(this::serverStarting);
        NeoForge.EVENT_BUS.addListener(this::serverTick);
        NeoForge.EVENT_BUS.addListener(this::serverStopping);
    }

    private void serverStarting(ServerStartingEvent event) {
        SubLevelTracker.load(event.getServer());
        if (!Config.ENABLED.get()) {
            LOGGER.info("Web server is disabled in the config");
            return;
        }

        var settings = new ApiServer.Settings(
                Config.SERVER_HOST.get(),
                Config.SERVER_PORT.get(),
                Config.LIVE_INTERVAL_MS.get(),
                Config.MAX_LIVE_CLIENTS.get(),
                Config.MAX_LIVE_CLIENTS_PER_IP.get(),
                Config.TRUST_PROXY_HEADERS.get(),
                Config.COMPRESS.get(),
                version
        );
        try {
            apiServer = new ApiServer(settings);
            LOGGER.info("Listening on {}:{}", settings.host(), settings.port());
        } catch (Exception e) {
            // A port that is already taken must not take the Minecraft server down.
            LOGGER.error("Could not start the web server on {}:{}", settings.host(), settings.port(), e);
        }
    }

    private void serverTick(ServerTickEvent.Post event) {
        tick++;
        if (tick % SNAPSHOT_EVERY_TICKS == 0) {
            SubLevelTracker.update(event.getServer());
        }
        if (tick % SAVE_EVERY_TICKS == 0) {
            SubLevelTracker.save(false);
        }
    }

    private void serverStopping(ServerStoppingEvent event) {
        SubLevelTracker.save(true);
        SubLevelTracker.flush();
        if (apiServer != null) {
            apiServer.stop();
            apiServer = null;
        }
    }
}
