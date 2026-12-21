package com.zinngar.savelogic.client;

import com.zinngar.savelogic.CloudStorage;
import com.zinngar.savelogic.SaveLogic;
import com.zinngar.savelogic.config.Config;
import com.zinngar.savelogic.storage.FolderStore;
import com.zinngar.savelogic.storage.GitHubStore;
import com.zinngar.savelogic.storage.SftpStore;
import com.zinngar.savelogic.storage.Store;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Path;

public class CloudStorageManager {

    /** Returns the storage chosen in Settings, or null if it isn't filled in yet. */
    public static CloudStorage getProvider() {
        Config config = SaveLogic.CONFIG;
        String location = switch (config.storage) {
            case Config.FOLDER -> config.folderPath;
            case Config.SFTP -> config.sftp.url;
            default -> config.github.repositoryUrl;
        };
        String secret = switch (config.storage) {
            case Config.FOLDER -> "";
            case Config.SFTP -> config.sftp.password;
            default -> config.github.personalAccessToken;
        };
        CloudStorage provider = create(config.storage, location, secret);
        return provider.isConfigured() ? provider : null;
    }

    /**
     * Storage of the given kind ({@link Config#GITHUB}, {@link Config#FOLDER} or {@link Config#SFTP}). location is
     * the repository URL, folder or SFTP address; secret the token or password (unused for a folder).
     */
    public static CloudStorage create(String kind, String location, String secret) {
        Store store = switch (kind) {
            case Config.FOLDER -> new FolderStore(location);
            case Config.SFTP -> new SftpStore(location, secret, knownHostsFile());
            default -> new GitHubStore(location, secret);
        };
        return new CloudStorage(store);
    }

    /** Where SFTP servers' identities are remembered. */
    private static Path knownHostsFile() {
        return FabricLoader.getInstance().getGameDir().resolve(".savelogic").resolve("sftp_known_hosts");
    }
}
