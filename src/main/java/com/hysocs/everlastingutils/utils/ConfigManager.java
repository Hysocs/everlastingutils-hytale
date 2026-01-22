package com.hysocs.everlastingutils.utils;

import com.google.gson.*;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Single-file, robust Config Manager for Hytale/Java.
 * Features: JSONC (Comments), Hot-Reloading, Auto-Save, Versioning, Backups, and multi-file support.
 * This is a direct 1-to-1 port of the Kotlin version.
 */
public class ConfigManager<T extends ConfigManager.ConfigData> {

    //<editor-fold desc="Interfaces & Data Structures">
    public interface ConfigData {
        String getVersion();
        String getConfigId();
    }

    public static class WatcherSettings {
        public boolean enabled = true;
        public long debounceMs = 1000;
        public boolean autoSaveEnabled = true;
        public long autoSaveIntervalMs = 30_000;
    }

    public static class ConfigMetadata {
        public List<String> headerComments = new ArrayList<>();
        public List<String> footerComments = new ArrayList<>();
        public Map<String, String> sectionComments = new HashMap<>();
        public boolean includeTimestamp = true;
        public boolean includeVersion = true;
        public WatcherSettings watcherSettings = new WatcherSettings();

        public static ConfigMetadata createDefault(String configId) {
            ConfigMetadata meta = new ConfigMetadata();
            meta.headerComments.add("Configuration file for " + configId);
            meta.headerComments.add("This file is automatically managed - custom comments will be preserved");
            return meta;
        }
    }
    //</editor-fold>

    //<editor-fold desc="Internal Container">
    private static class ConfigContainer<U extends ConfigData> {
        final String fileName;
        final Path filePath;
        final Class<U> configClass;
        U currentData;
        final ConfigMetadata metadata;
        final Map<String, String> currentComments = new ConcurrentHashMap<>();
        final AtomicLong lastModifiedTime = new AtomicLong(0);
        final AtomicLong lastFileSize = new AtomicLong(0);
        int lastSavedHash;

        ConfigContainer(String fileName, Path filePath, Class<U> configClass, U data, ConfigMetadata metadata) {
            this.fileName = fileName;
            this.filePath = filePath;
            this.configClass = configClass;
            this.currentData = data;
            this.metadata = metadata;
            this.lastSavedHash = data.hashCode();
        }
    }
    //</editor-fold>

    //<editor-fold desc="JSONC Parser">
    private static class JsoncParser {
        private static final Pattern TRAILING_COMMA = Pattern.compile(",(\\s*[}\\]])");

        public static class ParseResult {
            final String json;
            final Map<String, String> comments;
            ParseResult(String json, Map<String, String> comments) { this.json = json; this.comments = comments; }
        }

        public ParseResult parseWithComments(String content) {
            Map<String, String> comments = new HashMap<>();
            String jsonContent = removeComments(content, comments);
            Matcher matcher = TRAILING_COMMA.matcher(jsonContent);
            String processedContent = matcher.replaceAll("$1").trim();
            return new ParseResult(processedContent, comments);
        }

        private String removeComments(String content, Map<String, String> comments) {
            StringBuilder result = new StringBuilder();
            boolean inString = false;
            String propertyBeforeComment = "";

            for (int i = 0; i < content.length(); ) {
                char c = content.charAt(i);
                if (inString) {
                    result.append(c);
                    if (c == '"' && !isEscaped(content, i)) {
                        inString = false;
                    }
                    i++;
                } else {
                    if (c == '"' && !isEscaped(content, i)) {
                        inString = true;
                        result.append(c);
                        i++;
                    } else if (c == '/' && i + 1 < content.length() && content.charAt(i + 1) == '/') {
                        int commentEnd = content.indexOf('\n', i);
                        if (commentEnd == -1) commentEnd = content.length();
                        String commentText = content.substring(i + 2, commentEnd).trim();
                        if (!propertyBeforeComment.isEmpty()) {
                            comments.put(propertyBeforeComment, commentText);
                            propertyBeforeComment = ""; // Consume it
                        }
                        i = commentEnd;
                        if (i < content.length()) { result.append('\n'); i++; }
                    } else if (c == '/' && i + 1 < content.length() && content.charAt(i + 1) == '*') {
                        int commentEnd = content.indexOf("*/", i + 2);
                        i = (commentEnd != -1) ? commentEnd + 2 : content.length();
                    } else {
                        result.append(c);
                        if (c == '"') {
                            String lineSoFar = result.toString();
                            int lastColon = lineSoFar.lastIndexOf(':');
                            int lastComma = lineSoFar.lastIndexOf(',');
                            int lastBrace = lineSoFar.lastIndexOf('{');
                            int startPoint = Math.max(Math.max(lastComma, lastBrace), 0);

                            if(lastColon > startPoint) { // It's a value, not a key
                                propertyBeforeComment = "";
                            } else { // It's a key
                                int end = result.length() - 1;
                                int start = result.lastIndexOf("\"", end-1) + 1;
                                if(start > 0 && end > start) {
                                    propertyBeforeComment = result.substring(start, end);
                                }
                            }
                        }
                        i++;
                    }
                }
            }
            return result.toString();
        }

        private boolean isEscaped(String content, int index) {
            int count = 0;
            int j = index - 1;
            while (j >= 0 && content.charAt(j) == '\\') { count++; j--; }
            return count % 2 != 0;
        }
    }
    //</editor-fold>

    private final Logger logger;
    private final Path configDir;
    private final Path backupDir;
    private final Gson gson;
    private final JsoncParser parser = new JsoncParser();
    private final String currentVersion;
    private final T defaultConfig;
    private final String mainConfigFileName = "config.jsonc";

    private final Map<String, ConfigContainer<?>> configs = new ConcurrentHashMap<>();
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();

    private WatchService watchService;
    private Thread watcherThread;

    public ConfigManager(Class<T> mainConfigClass, T defaultMainConfig, ConfigMetadata meta) {
        this.defaultConfig = defaultMainConfig;
        this.currentVersion = defaultMainConfig.getVersion();
        this.logger = Logger.getLogger("ConfigManager-" + defaultMainConfig.getConfigId());
        this.configDir = Paths.get("config").resolve(defaultMainConfig.getConfigId());
        this.backupDir = configDir.resolve("backups");
        this.gson = new GsonBuilder()
                .setPrettyPrinting()
                .disableHtmlEscaping()
                .setLenient()
                .serializeNulls()
                .excludeFieldsWithModifiers(Modifier.TRANSIENT, Modifier.STATIC)
                .create();

        try {
            Files.createDirectories(configDir);
            Files.createDirectories(backupDir);

            registerConfig(mainConfigFileName, mainConfigClass, defaultMainConfig, meta);

            if (meta.watcherSettings.enabled) {
                startWatcher();
            }
            if (meta.watcherSettings.autoSaveEnabled) {
                startAutoSave(meta.watcherSettings);
            }

        } catch (IOException e) {
            logger.log(Level.SEVERE, "Failed to initialize ConfigManager", e);
            throw new RuntimeException(e);
        }
    }

    // --- Public API ---

    /**
     * Gets the current main configuration data.
     */
    @SuppressWarnings("unchecked")
    public T getConfig() {
        ConfigContainer<?> container = configs.get(mainConfigFileName);
        return container != null ? (T) container.currentData : defaultConfig;
    }

    /**
     * Gets a secondary configuration file's data.
     */
    @SuppressWarnings("unchecked")
    public <S extends ConfigData> S getSecondaryConfig(String fileName) {
        ConfigContainer<?> container = configs.get(fileName);
        return container != null ? (S) container.currentData : null;
    }

    /**
     * Registers a secondary configuration file to be managed.
     */
    public <S extends ConfigData> void registerSecondaryConfig(String fileName, Class<S> clazz, S defaultObj, ConfigMetadata meta) {
        registerConfig(fileName, clazz, defaultObj, meta);
    }

    /**
     * Manually triggers a reload of all configuration files from disk.
     */
    public void reloadAll() {
        logger.info("Manual reload triggered for all configs.");
        configs.values().forEach(this::reloadConfigInternal);
    }

    /**
     * Saves the main configuration file to disk if it has changed.
     */
    public void save() {
        ConfigContainer<?> container = configs.get(mainConfigFileName);
        if (container != null) {
            saveConfigInternal(container, container.currentData);
        }
    }

    /**
     * Saves a secondary configuration file to disk if it has changed.
     */
    public void saveSecondaryConfig(String fileName) {
        ConfigContainer<?> container = configs.get(fileName);
        if (container != null) {
            saveConfigInternal(container, container.currentData);
        }
    }

    /**
     * Shuts down all background threads (Watcher, Auto-Saver).
     */
    public void shutdown() {
        logger.info("Shutting down ConfigManager services...");
        if (watcherThread != null) {
            watcherThread.interrupt();
        }
        SchedulerManager.cancelTasks(defaultConfig.getConfigId() + "-autosave", false);
        ioExecutor.shutdown();
    }


    // --- Internal Logic ---

    private <S extends ConfigData> void registerConfig(String fileName, Class<S> clazz, S defaultObj, ConfigMetadata meta) {
        ioExecutor.submit(() -> {
            try {
                Path file = configDir.resolve(fileName);
                if (file.getParent() != null) Files.createDirectories(file.getParent());

                ConfigContainer<S> container = new ConfigContainer<>(fileName, file, clazz, defaultObj, meta);
                configs.put(fileName, container);

                if (!Files.exists(file)) {
                    logger.info("Config file " + fileName + " not found, creating with defaults.");
                    saveConfigInternal(container, defaultObj);
                } else {
                    reloadConfigInternal(container);
                }
                // Register parent directory for watching
                if (meta.watcherSettings.enabled) {
                    registerPathToWatch(file.getParent());
                }
            } catch (IOException e) {
                logger.log(Level.SEVERE, "Failed to register config: " + fileName, e);
            }
        });
    }

    private void reloadConfigInternal(ConfigContainer<?> container) {
        ioExecutor.submit(() -> {
            try {
                if (!Files.exists(container.filePath)) {
                    logger.warning("File " + container.fileName + " is missing. Regenerating.");
                    saveConfigInternal(container, container.currentData);
                    return;
                }

                BasicFileAttributes attrs = Files.readAttributes(container.filePath, BasicFileAttributes.class);
                long currentMod = attrs.lastModifiedTime().toMillis();
                long currentSize = attrs.size();

                if (currentMod == container.lastModifiedTime.get() && currentSize == container.lastFileSize.get()) {
                    return; // No changes
                }

                String content = Files.readString(container.filePath, StandardCharsets.UTF_8);
                if (content.isBlank()) {
                    logger.warning("File " + container.fileName + " is empty. Will be regenerated on next save.");
                    return;
                }

                JsoncParser.ParseResult result = parser.parseWithComments(content);
                ConfigData parsed = gson.fromJson(result.json, container.configClass);

                if (parsed == null) {
                    logger.severe("Parsed config for " + container.fileName + " was null. This indicates a critical JSON error.");
                    return;
                }

                container.currentComments.clear();
                container.currentComments.putAll(result.comments);

                if (!parsed.getVersion().equals(currentVersion)) {
                    logger.info("Version mismatch in " + container.fileName + ". Migrating from " + parsed.getVersion() + " to " + currentVersion);
                    createBackup(container, "pre_migration");

                    @SuppressWarnings("unchecked") // Safe due to container's generic type
                    ConfigContainer<ConfigData> typedContainer = (ConfigContainer<ConfigData>) container;

                    ConfigData merged = mergeConfigs(parsed, typedContainer.currentData, typedContainer.configClass);
                    updateContainerData(typedContainer, merged);
                    saveConfigInternal(typedContainer, merged);
                } else {
                    updateContainerData(container, parsed);
                }

                // Update stats after successful load/migration
                container.lastModifiedTime.set(currentMod);
                container.lastFileSize.set(currentSize);
                logger.info("Successfully reloaded " + container.fileName);

            } catch (JsonSyntaxException e) {
                logger.log(Level.SEVERE, "SYNTAX ERROR in " + container.fileName + ": " + e.getMessage());
                logger.severe("The configuration was NOT updated. Please fix the file syntax.");
            }
            catch (Exception e) {
                logger.log(Level.SEVERE, "Error reloading " + container.fileName, e);
            }
        });
    }

    @SuppressWarnings("unchecked")
    private <S extends ConfigData> void updateContainerData(ConfigContainer<?> container, ConfigData newData) {
        ConfigContainer<S> typedContainer = (ConfigContainer<S>) container;
        typedContainer.currentData = (S) newData;
        typedContainer.lastSavedHash = newData.hashCode();
    }


    private void saveConfigInternal(ConfigContainer<?> container, Object data) {
        ioExecutor.submit(() -> {
            try {
                String content = buildConfigContent(data, container.metadata, container.currentComments);
                Files.writeString(container.filePath, content, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);

                container.lastSavedHash = data.hashCode();
                BasicFileAttributes attrs = Files.readAttributes(container.filePath, BasicFileAttributes.class);
                container.lastModifiedTime.set(attrs.lastModifiedTime().toMillis());
                container.lastFileSize.set(attrs.size());
            } catch (Exception e) {
                logger.log(Level.SEVERE, "Failed to save " + container.fileName, e);
            }
        });
    }

    private String buildConfigContent(Object config, ConfigMetadata meta, Map<String, String> comments) {
        StringBuilder sb = new StringBuilder();
        sb.append("/*\n");
        meta.headerComments.forEach(s -> sb.append(" * ").append(s).append("\n"));
        if (meta.includeVersion) sb.append(" * Version: ").append(currentVersion).append("\n");
        if (meta.includeTimestamp) sb.append(" * Last updated: ").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))).append("\n");
        sb.append(" */\n");

        String jsonString = gson.toJson(config);
        String[] lines = jsonString.split("\n");

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("\"")) {
                String key = trimmed.substring(1, trimmed.indexOf("\"", 1));
                String indent = line.substring(0, line.indexOf('\"'));

                if (meta.sectionComments.containsKey(key)) {
                    sb.append(indent).append("// ").append(meta.sectionComments.get(key)).append("\n");
                }
                if (comments.containsKey(key)) {
                    sb.append(indent).append("// ").append(comments.get(key)).append("\n");
                }
            }
            sb.append(line).append("\n");
        }

        sb.append("\n/*\n");
        meta.footerComments.forEach(s -> sb.append(" * ").append(s).append("\n"));
        sb.append(" */");
        return sb.toString();
    }

    private <S extends ConfigData> S mergeConfigs(S oldConfig, S newConfig, Class<S> clazz) {
        JsonObject oldJson = gson.toJsonTree(oldConfig).getAsJsonObject();
        JsonObject newJson = gson.toJsonTree(newConfig).getAsJsonObject();
        deepMerge(oldJson, newJson);
        newJson.addProperty("version", currentVersion); // Ensure version is updated
        return gson.fromJson(newJson, clazz);
    }

    private void deepMerge(JsonObject source, JsonObject target) {
        for (Map.Entry<String, JsonElement> entry : source.entrySet()) {
            String key = entry.getKey();
            if (key.equals("version")) continue;

            if (target.has(key)) {
                JsonElement sourceElement = entry.getValue();
                JsonElement targetElement = target.get(key);
                if (sourceElement.isJsonObject() && targetElement.isJsonObject()) {
                    deepMerge(sourceElement.getAsJsonObject(), targetElement.getAsJsonObject());
                } else {
                    // Overwrite with old value only if it's not an object (simple field migration)
                    target.add(key, sourceElement);
                }
            }
            // If the key does not exist in the new config, it's considered deprecated and is ignored.
        }
    }

    private void createBackup(ConfigContainer<?> container, String reason) {
        try {
            String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
            String safeName = container.fileName.replace(".jsonc", "");
            Path backupFile = backupDir.resolve(safeName + "_" + reason + "_" + timestamp + ".jsonc");

            if(Files.exists(container.filePath)) {
                Files.copy(container.filePath, backupFile, StandardCopyOption.REPLACE_EXISTING);
                logger.info("Created backup for " + container.fileName + " at " + backupFile.getFileName());
            }

            // Cleanup old backups
            try (var stream = Files.list(backupDir)) {
                stream.filter(p -> p.getFileName().toString().startsWith(safeName))
                        .sorted(Comparator.comparing(p -> {
                            try { return Files.readAttributes(p, BasicFileAttributes.class).creationTime(); }
                            catch (IOException e) { return null; }
                        }, Comparator.nullsLast(Comparator.reverseOrder())))
                        .skip(50) // Keep the 50 most recent backups
                        .forEach(p -> {
                            try { Files.delete(p); }
                            catch (IOException e) { logger.warning("Failed to delete old backup: " + p); }
                        });
            }

        } catch (IOException e) {
            logger.log(Level.WARNING, "Backup failed for " + container.fileName, e);
        }
    }

    private void startWatcher() {
        if (watcherThread != null && watcherThread.isAlive()) return;

        watcherThread = new Thread(() -> {
            try {
                this.watchService = FileSystems.getDefault().newWatchService();
                // Initial registration of the root config dir
                registerPathToWatch(configDir);

                while (!Thread.currentThread().isInterrupted()) {
                    WatchKey key = watchService.take();
                    Path dir = (Path) key.watchable();

                    for (WatchEvent<?> event : key.pollEvents()) {
                        if (event.kind() == StandardWatchEventKinds.OVERFLOW) continue;

                        Path changedFile = (Path) event.context();
                        Path fullPath = dir.resolve(changedFile);

                        configs.values().stream()
                                .filter(c -> {
                                    try { return Files.isSameFile(c.filePath, fullPath); }
                                    catch (IOException e) { return false; }
                                })
                                .findFirst()
                                .ifPresent(container -> {
                                    // Debounce the reload
                                    String taskId = "config-reload-" + container.fileName;
                                    SchedulerManager.cancelTasks(taskId, true);
                                    SchedulerManager.schedule(taskId, container.metadata.watcherSettings.debounceMs, TimeUnit.MILLISECONDS, true,
                                            () -> {
                                                logger.info("File change detected for " + container.fileName + ". Reloading...");
                                                reloadConfigInternal(container);
                                            });
                                });
                    }
                    key.reset();
                }
            } catch (InterruptedException e) {
                logger.info("Config watcher thread interrupted and shutting down.");
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                logger.log(Level.SEVERE, "Config watcher thread encountered an error.", e);
            }
        });
        watcherThread.setName("Hytale-ConfigWatcher");
        watcherThread.setDaemon(true);
        watcherThread.start();
    }

    private void registerPathToWatch(Path path) {
        if (watchService != null && Files.isDirectory(path)) {
            try {
                path.register(watchService, StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_MODIFY, StandardWatchEventKinds.ENTRY_DELETE);
            } catch (IOException e) {
                logger.log(Level.WARNING, "Failed to register path for watching: " + path, e);
            }
        }
    }

    private void startAutoSave(WatcherSettings settings) {
        String taskId = defaultConfig.getConfigId() + "-autosave";
        SchedulerManager.scheduleAtFixedRate(taskId, settings.autoSaveIntervalMs, settings.autoSaveIntervalMs, TimeUnit.MILLISECONDS, true,
                () -> {
                    for (ConfigContainer<?> container : configs.values()) {
                        if (container.currentData.hashCode() != container.lastSavedHash) {
                            logger.info("Auto-saving config: " + container.fileName);
                            saveConfigInternal(container, container.currentData);
                        }
                    }
                });
    }
}