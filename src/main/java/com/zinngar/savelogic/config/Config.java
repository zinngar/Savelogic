package com.zinngar.savelogic.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.zinngar.savelogic.CloudStorage;
import com.zinngar.savelogic.SaveLogic;
import com.zinngar.savelogic.util.CryptoUtils;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

public class Config {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public boolean automaticBackup = false;
    /** How many backups of each world (and of the mods, and of SaveLogic) to keep in savelogic-backups; 0 keeps all. */
    public int keepBackups = 3;
    /** Upload synced worlds automatically when leaving them. */
    public boolean autoUpload = true;
    /** Sync the Litematica schematics folder automatically (at startup and when leaving a world). */
    public boolean schematicsAutoSync = true;
    /** Look on GitHub once a day for a newer SaveLogic, and say so. It is only ever installed after a click. */
    public boolean selfUpdateCheck = true;
    /** When that last happened, and the newer version it found (empty if none). */
    public long lastSelfUpdateCheck = 0;
    public String selfUpdateVersion = "";
    /** How many versions of each world to keep in the cloud. */
    public int keepVersions = 5;
    /** Random id for this computer, used for world locks; never changes. */
    public String deviceId = "";
    /** Name shown for this computer in version lists and lock warnings. */
    public String deviceName = "";
    /** Where cloud saves are kept: {@link #GITHUB}, {@link #FOLDER} (for example a NAS share) or {@link #SFTP}. */
    public String storage = GITHUB;
    public GitHubConfig github = new GitHubConfig();
    /** The folder to keep saves in, for folder storage. */
    public String folderPath = "";
    public SftpConfig sftp = new SftpConfig();

    public static final String GITHUB = "github";
    public static final String FOLDER = "folder";
    public static final String SFTP = "sftp";

    public CloudStorage.Device device() {
        return new CloudStorage.Device(deviceId, deviceName.isBlank() ? defaultDeviceName() : deviceName);
    }

    static String defaultDeviceName() {
        String name = System.getenv("COMPUTERNAME"); // Windows
        if (name == null || name.isBlank()) {
            try {
                name = InetAddress.getLocalHost().getHostName();
            } catch (Exception e) {
                name = "";
            }
        }
        name = name.replaceFirst("\\.local$", "").replaceFirst("\\.lan$", "");
        return name.isBlank() ? "My computer" : name;
    }

    /** Fills in values that older config files don't have. Returns true if anything changed. */
    private boolean fillDefaults() {
        boolean changed = false;
        if (deviceId == null || deviceId.isBlank()) {
            deviceId = UUID.randomUUID().toString();
            changed = true;
        }
        if (deviceName == null || deviceName.isBlank()) {
            deviceName = defaultDeviceName();
            changed = true;
        }
        if (keepBackups < 0) {
            keepBackups = 3;
            changed = true;
        }
        if (keepVersions < 1) {
            keepVersions = 5;
            changed = true;
        }
        return changed;
    }

    public boolean isAutomaticBackup() {
        return automaticBackup;
    }

    public static class GitHubConfig {
        public String repositoryUrl = "";
        public String personalAccessToken = "";
    }

    public static class SftpConfig {
        /** Like sftp://user@nas.local/volume1/minecraft. */
        public String url = "";
        /** Encrypted on disk, like the GitHub token. */
        public String password = "";
    }

    public static Path configFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("savelogic.json");
    }

    /** Loads the config from disk. The returned object always holds the token in plain text. */
    public static Config load() {
        Path file = configFile();
        if (Files.exists(file)) {
            try (Reader reader = Files.newBufferedReader(file)) {
                Config config = GSON.fromJson(reader, Config.class);
                if (config == null) {
                    config = new Config();
                }
                if (config.github == null) {
                    config.github = new GitHubConfig();
                }
                if (config.sftp == null) {
                    config.sftp = new SftpConfig();
                }
                if (config.storage == null || !java.util.List.of(GITHUB, FOLDER, SFTP).contains(config.storage)) {
                    config.storage = GITHUB;
                }
                if (config.folderPath == null) {
                    config.folderPath = "";
                }
                config.github.personalAccessToken = CryptoUtils.decrypt(config.github.personalAccessToken);
                config.sftp.password = CryptoUtils.decrypt(config.sftp.password);
                if (config.fillDefaults()) {
                    config.save();
                }
                return config;
            } catch (IOException | RuntimeException e) {
                SaveLogic.LOGGER.error("Failed to load config, using defaults", e);
            }
        }
        Config defaultConfig = new Config();
        defaultConfig.fillDefaults();
        defaultConfig.save();
        return defaultConfig;
    }

    /** Writes the config to disk with the token encrypted. This object is left unchanged. */
    public void save() {
        Config onDisk = new Config();
        onDisk.automaticBackup = this.automaticBackup;
        onDisk.keepBackups = this.keepBackups;
        onDisk.autoUpload = this.autoUpload;
        onDisk.keepVersions = this.keepVersions;
        onDisk.schematicsAutoSync = this.schematicsAutoSync;
        onDisk.selfUpdateCheck = this.selfUpdateCheck;
        onDisk.lastSelfUpdateCheck = this.lastSelfUpdateCheck;
        onDisk.selfUpdateVersion = this.selfUpdateVersion;
        onDisk.deviceId = this.deviceId;
        onDisk.deviceName = this.deviceName;
        onDisk.github.repositoryUrl = this.github.repositoryUrl;
        onDisk.github.personalAccessToken = CryptoUtils.encrypt(this.github.personalAccessToken);
        onDisk.storage = this.storage;
        onDisk.folderPath = this.folderPath;
        onDisk.sftp.url = this.sftp.url;
        onDisk.sftp.password = CryptoUtils.encrypt(this.sftp.password);

        Path file = configFile();
        try {
            Files.createDirectories(file.getParent());
            try (Writer writer = Files.newBufferedWriter(file)) {
                GSON.toJson(onDisk, writer);
            }
        } catch (IOException e) {
            SaveLogic.LOGGER.error("Failed to save config", e);
        }
    }
}
