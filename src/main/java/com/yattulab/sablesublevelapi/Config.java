package com.yattulab.sablesublevelapi;

import net.neoforged.neoforge.common.ModConfigSpec;

/** config/sablesublevelapi-common.toml */
final class Config {
    static final ModConfigSpec SPEC;
    static final ModConfigSpec.BooleanValue ENABLED;
    static final ModConfigSpec.ConfigValue<String> SERVER_HOST;
    static final ModConfigSpec.IntValue SERVER_PORT;
    static final ModConfigSpec.IntValue LIVE_INTERVAL_MS;
    static final ModConfigSpec.IntValue MAX_LIVE_CLIENTS;
    static final ModConfigSpec.IntValue MAX_LIVE_CLIENTS_PER_IP;
    static final ModConfigSpec.BooleanValue TRUST_PROXY_HEADERS;
    static final ModConfigSpec.BooleanValue COMPRESS;

    static {
        var spec = new ModConfigSpec.Builder();
        ENABLED = spec.comment("Run the web server")
                .define("enabled", true);
        SERVER_HOST = spec.comment("Address to listen on (0.0.0.0 = every interface)")
                .define("serverHost", "0.0.0.0");
        SERVER_PORT = spec.comment("Port to listen on")
                .defineInRange("serverPort", 8081, 1, 65535);
        LIVE_INTERVAL_MS = spec.comment(
                        "How often /sublevelsLive checks for changes, in milliseconds.",
                        "An update is only sent when something actually changed.")
                .defineInRange("liveIntervalMs", 200, 50, 10_000);
        MAX_LIVE_CLIENTS = spec.comment("Most /sublevelsLive connections open at the same time")
                .defineInRange("maxLiveClients", 256, 1, 100_000);
        MAX_LIVE_CLIENTS_PER_IP = spec.comment("Most /sublevelsLive connections from one address")
                .defineInRange("maxLiveClientsPerIp", 8, 1, 100_000);
        TRUST_PROXY_HEADERS = spec.comment(
                        "Take the client address from CF-Connecting-IP / X-Forwarded-For.",
                        "Turn on only behind a reverse proxy or tunnel (Cloudflare, nginx, ...),",
                        "otherwise every client could claim any address.")
                .define("trustProxyHeaders", false);
        COMPRESS = spec.comment("gzip responses for clients that accept it")
                .define("compress", true);
        SPEC = spec.build();
    }

    private Config() {
    }
}
