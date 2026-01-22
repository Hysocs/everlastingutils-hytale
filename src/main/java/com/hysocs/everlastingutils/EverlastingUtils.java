package com.hysocs.everlastingutils;

import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.plugin.JavaPluginInit;

public class EverlastingUtils extends JavaPlugin {

    public static final String MOD_ID = "everlastingutils";
    public static final String VERSION = "1.0.1"; // Use a distinct version
    private static final HytaleLogger LOGGER = HytaleLogger.forEnclosingClass();

    public EverlastingUtils(JavaPluginInit init) {
        super(init);
    }

    @Override
    protected void setup() {
        logStartupBanner();
    }

    private void logStartupBanner() {
        LOGGER.atInfo().log("");
        LOGGER.atInfo().log(String.format("╔ EverlastingUtils v%s for Hytale ════════════════════════════════════", VERSION));
        LOGGER.atInfo().log("║ Library loaded successfully.");
        LOGGER.atInfo().log("║ Providing shared utilities for other Hysocs plugins.");
        LOGGER.atInfo().log("║ GitHub: https://github.com/Hysocs/everlastingutils-hytale");
        LOGGER.atInfo().log("╚═════════════════════════════════════════════════════════════════════");
        LOGGER.atInfo().log("");
    }
}