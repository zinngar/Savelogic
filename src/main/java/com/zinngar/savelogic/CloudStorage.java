package com.zinngar.savelogic;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.zinngar.savelogic.storage.GitHubStore;
import com.zinngar.savelogic.storage.Store;
import com.zinngar.savelogic.storage.Store.Asset;
import com.zinngar.savelogic.storage.Store.Group;
import com.zinngar.savelogic.util.Progress;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SaveLogic's cloud: worlds with their version history, schematics and setups, kept in a {@link Store} (GitHub
 * releases, a folder such as a NAS share, or an SFTP server).
 * <p>
 * Each world is its own group (tag {@code savelogic-<world key>}) holding the world zips. Worlds are split into
 * parts of {@link #PART_SIZE} so any size fits. Each upload is named
 * {@code <world key>.<timestamp>.<part>-of-<count>.zip}; the new upload is completed before the previous one
 * is deleted, so a failed upload never removes the existing cloud copy.
 * <p>
 * Worlds keep their last few versions. Which computer uploaded each version, and which computer currently has
 * the world open (the "lock"), are kept in the group's description as hidden metadata ({@link WorldMeta}). Versions
 * are ordered by upload time.
 * <p>
 * A "setup" (the mods and config folders) is stored the same way in a group tagged
 * {@code savelogicsetup-<Minecraft version>}, which deliberately does not start with the world prefix.
 */
public class CloudStorage {

    private static final String TAG_PREFIX = "savelogic-";
    /** Early 2.0.0 builds kept every world in one shared release with this tag; it is still read and cleaned up. */
    private static final String SHARED_RELEASE_TAG = "savelogic-saves";
    private static final String SETUP_TAG_PREFIX = "savelogicsetup-";
    /** All synced schematics live in one group; deliberately not starting with the world prefix. */
    private static final String SCHEMATICS_TAG = "savelogicschematics";
    /** Schematic assets are named f<path key>.<content SHA-1>.bin; the label holds the real path. */
    private static final Pattern SCHEMATIC_ASSET = Pattern.compile("^f([0-9a-f]{8})\\.([0-9a-f]{40})\\.bin$");
    private static final Pattern SCHEMATICS_META = Pattern.compile("<!-- savelogic-schematics:([A-Za-z0-9+/=]+) -->");
    public static final long PART_SIZE = 1024L * 1024 * 1024; // 1 GB, well under GitHub's 2 GB asset limit

    // Stamps were whole seconds (14 digits) before versions were kept; now milliseconds (17), so two uploads in the
    // same second (two computers, or a quick re-upload) can't collide.
    // A "changes" upload (only the files that changed since its parent version) adds ".p<parent stamp>" before ".zip",
    // so the chain can always be rebuilt from the asset names alone.
    private static final Pattern ASSET_NAME =
            Pattern.compile("^(.+)\\.(\\d{14}|\\d{17})\\.(\\d+)-of-(\\d+)(?:\\.p(\\d{14}|\\d{17}))?\\.zip$");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");
    private static final Gson GSON = new Gson();

    /**
     * One uploaded version of a world (or setup), made of one or more parts. device is "" and lastPlayed 0 when
     * unknown. parent is null for a full copy, or the stamp of the version a "changes" upload builds on.
     */
    public record CloudSave(String worldName, String key, String stamp, List<Asset> parts, Instant uploaded, String device,
                            String parent, long lastPlayed) {
        public long size() {
            return parts.stream().mapToLong(Asset::size).sum();
        }

        public boolean isFull() {
            return parent == null;
        }

        /** When the world was last played before this upload, or the upload time if that isn't known. */
        public Instant played() {
            return lastPlayed > 0 ? Instant.ofEpochMilli(lastPlayed) : uploaded;
        }

        CloudSave withMeta(WorldMeta.Version meta) {
            return meta == null ? this
                    : new CloudSave(worldName, key, stamp, parts, uploaded, meta.device(), parent, meta.lastPlayed());
        }
    }

    /** The files to apply, oldest first, to get a version: from its full base, or from a version already present. */
    public record Chain(List<CloudSave> versions, boolean fromHave) {}

    /** A world in the cloud: its versions (newest first) and who has it open, if anyone. */
    public record CloudWorld(String worldName, String key, List<CloudSave> versions, Lock lock) {
        public CloudSave newest() {
            return versions.get(0);
        }
    }

    /** A world being open on a computer. since is epoch milliseconds. */
    public record Lock(String deviceId, String device, long since) {}

    /** This computer: a stable random id plus the name shown to the user. */
    public record Device(String id, String name) {}

    private final Store store;

    public CloudStorage(Store store) {
        this.store = store;
    }

    /** GitHub storage in a private repository. */
    public static CloudStorage github(String repositoryUrl, String token) {
        return new CloudStorage(new GitHubStore(repositoryUrl, token));
    }

    public boolean isConfigured() {
        return store.isConfigured();
    }

    /** Where saves go, for messages ("saved on GitHub"): "on GitHub", "in your folder" or "on the SFTP server". */
    public String where() {
        return store.where();
    }

    /**
     * Uploads a world package as its newest version and returns that version's stamp. parent is null for a full
     * copy, or the stamp of the (current newest) version a changes package builds on. Keeps the newest keepVersions
     * versions plus every version they build on, deletes the rest and unfinished uploads, and releases this
     * device's lock on the world.
     */
    public CompletableFuture<String> uploadWorld(String worldName, Path zipFile, String parent, long lastPlayed,
                                                 Device device, int keepVersions, Progress progress) {
        return CompletableFuture.supplyAsync(() -> {
            List<Path> tempParts = new ArrayList<>();
            try {
                String key = worldKey(worldName);
                String tag = TAG_PREFIX + key;
                List<Path> parts = splitIfNeeded(zipFile, tempParts);
                List<Group> groups = store.listGroups(TAG_PREFIX);
                Group existing = groups.stream().filter(g -> g.tag().equals(tag)).findFirst().orElse(null);
                String group = existing != null ? existing.id() : store.createGroup(tag, worldName, "Minecraft world uploaded by SaveLogic.");

                String stamp = uploadParts(group, key, worldName, parts, parent, List.of(), progress);

                // Retention: keep the newest versions and everything they build on; the rest, and unfinished uploads, go.
                List<Asset> ours = new ArrayList<>(groups.stream().flatMap(g -> g.assets().stream())
                        .filter(asset -> worldKeyOf(asset.name()).equals(key)).toList());
                List<CloudSave> versions = groupVersions(ours).getOrDefault(key, List.of());
                Set<String> keep = new HashSet<>();
                keep.add(stamp);
                versions.stream().limit(Math.max(0, keepVersions - 1)).forEach(v -> {
                    if (existing != null && existing.assets().containsAll(v.parts())) {
                        keep.add(v.stamp()); // Versions still in the old shared release are migrated by dropping them.
                    }
                });
                keep.addAll(ancestors(versions, parent));
                for (CloudSave v : versions) {
                    if (keep.contains(v.stamp())) {
                        keep.addAll(ancestors(versions, v.parent()));
                    }
                }
                List<Asset> toDelete = ours.stream().filter(asset -> !keep.contains(stampOf(asset.name()))).toList();
                for (Asset asset : toDelete) {
                    store.deleteAsset(asset.id());
                }

                WorldMeta meta = existing != null ? WorldMeta.parse(existing.body()) : new WorldMeta();
                meta.versions.keySet().retainAll(keep);
                meta.versions.put(stamp, new WorldMeta.Version(device.name(), lastPlayed));
                if (meta.lock != null && meta.lock.deviceId().equals(device.id())) {
                    meta.lock = null;
                }
                describeWorld(group, worldName, key, meta);
                removeEmptySharedGroup(groups, toDelete);
                SaveLogic.LOGGER.info("Uploaded {} {} in {} part(s) as version {}", worldName, store.where(),
                        parts.size(), stamp);
                return stamp;
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e.getMessage(), e);
            } finally {
                deleteAll(tempParts);
            }
        });
    }

    /** Lists every world in the cloud with its complete versions, newest first. */
    public CompletableFuture<List<CloudWorld>> listWorlds() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                List<Group> groups = store.listGroups(TAG_PREFIX);
                Map<String, List<CloudSave>> byKey = groupVersions(groups.stream().flatMap(g -> g.assets().stream()).toList());
                List<CloudWorld> worlds = new ArrayList<>();
                byKey.forEach((key, versions) -> {
                    Group group = groups.stream().filter(g -> g.tag().equals(TAG_PREFIX + key)).findFirst().orElse(null);
                    WorldMeta meta = group != null ? WorldMeta.parse(group.body()) : new WorldMeta();
                    List<CloudSave> named = versions.stream().map(v -> v.withMeta(meta.versions.get(v.stamp()))).toList();
                    worlds.add(new CloudWorld(named.get(0).worldName(), key, named, meta.lock));
                });
                worlds.sort(Comparator.comparing(CloudWorld::worldName, String.CASE_INSENSITIVE_ORDER));
                return worlds;
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e.getMessage(), e);
            }
        });
    }

    /**
     * One world's versions and lock, reading only that world's group (and the old shared release if needed), which
     * is much quicker than {@link #listWorlds()} when the cloud holds many worlds. Empty if it isn't in the cloud.
     */
    public CompletableFuture<Optional<CloudWorld>> findWorld(String worldName) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                String key = worldKey(worldName);
                Group group = store.findGroup(TAG_PREFIX + key);
                List<Asset> assets = new ArrayList<>(group != null ? group.assets() : List.of());
                Group shared = store.findGroup(SHARED_RELEASE_TAG);
                if (shared != null) {
                    assets.addAll(shared.assets());
                }
                List<CloudSave> versions = groupVersions(assets).get(key);
                if (versions == null) {
                    return Optional.empty();
                }
                WorldMeta meta = group != null ? WorldMeta.parse(group.body()) : new WorldMeta();
                List<CloudSave> named = versions.stream().map(v -> v.withMeta(meta.versions.get(v.stamp()))).toList();
                return Optional.of(new CloudWorld(named.get(0).worldName(), key, named, meta.lock));
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e.getMessage(), e);
            }
        });
    }

    /** stamp and every version it builds on (empty for null). */
    private static Set<String> ancestors(List<CloudSave> versions, String stamp) {
        Set<String> result = new HashSet<>();
        Map<String, CloudSave> byStamp = new HashMap<>();
        versions.forEach(v -> byStamp.put(v.stamp(), v));
        for (String s = stamp; s != null && result.add(s); ) {
            CloudSave v = byStamp.get(s);
            s = v == null ? null : v.parent();
        }
        return result;
    }

    /**
     * The versions to apply, oldest first, to end up with target: either starting right after have (a version the
     * caller already has, if it is in target's chain) or from target's full base.
     */
    public static Chain chain(CloudWorld world, CloudSave target, String have) {
        Map<String, CloudSave> byStamp = new HashMap<>();
        world.versions().forEach(v -> byStamp.put(v.stamp(), v));
        List<CloudSave> chain = new ArrayList<>();
        boolean fromHave = false;
        for (CloudSave v = target; v != null; ) {
            if (v.stamp().equals(have)) {
                fromHave = true;
                break;
            }
            chain.add(0, v);
            if (v.isFull()) {
                break;
            }
            CloudSave parent = byStamp.get(v.parent());
            if (parent == null) {
                throw new IllegalStateException("The version " + v.stamp() + " builds on " + v.parent()
                        + ", which is no longer in the cloud");
            }
            v = parent;
        }
        return new Chain(chain, fromHave);
    }

    /** Marks a cloud world as open on this device (locked) or not. Does nothing if the world isn't in the cloud. */
    public CompletableFuture<Void> setLock(String worldName, Device device, boolean locked) {
        return CompletableFuture.runAsync(() -> {
            try {
                String key = worldKey(worldName);
                Group group = store.findGroup(TAG_PREFIX + key);
                if (group == null) {
                    return;
                }
                WorldMeta meta = WorldMeta.parse(group.body());
                if (locked) {
                    meta.lock = new Lock(device.id(), device.name(), System.currentTimeMillis());
                } else if (meta.lock != null && meta.lock.deviceId().equals(device.id())) {
                    meta.lock = null;
                } else {
                    return; // Not ours to release.
                }
                describeWorld(group.id(), group.name(), key, meta, group.assets());
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e.getMessage(), e);
            }
        });
    }

    private void describeWorld(String groupId, String worldName, String key, WorldMeta meta) throws IOException, InterruptedException {
        describeWorld(groupId, worldName, key, meta, store.listAssets(groupId));
    }

    private void describeWorld(String groupId, String worldName, String key, WorldMeta meta, List<Asset> assets)
            throws IOException, InterruptedException {
        List<CloudSave> versions = groupVersions(assets).getOrDefault(key, List.of());
        store.describeGroup(groupId, worldName, WorldMeta.render(worldName, versions, meta));
    }

    /** Deletes the old shared release once every world in it has moved to its own group. */
    private void removeEmptySharedGroup(List<Group> groups, List<Asset> deleted) throws IOException, InterruptedException {
        for (Group group : groups) {
            if (group.tag().equals(SHARED_RELEASE_TAG) && deleted.containsAll(group.assets())) {
                store.deleteGroup(group);
            }
        }
    }

    // --- Schematics ---

    /** One schematic in the cloud: its path inside the schematics folder and the SHA-1 of its contents. */
    public record SchematicFile(String assetId, String path, String sha1, long size) {}

    /**
     * The cloud's schematics. groupId is null until the first upload. devices maps a path to the name of the
     * computer that last uploaded it (for naming kept-both copies).
     */
    public record SchematicCloud(String groupId, List<SchematicFile> files, Map<String, String> devices) {}

    public SchematicCloud listSchematics() throws IOException, InterruptedException {
        Group group = store.findGroup(SCHEMATICS_TAG);
        if (group == null) {
            return new SchematicCloud(null, List.of(), Map.of());
        }
        List<SchematicFile> files = new ArrayList<>();
        for (Asset asset : group.assets()) {
            Matcher matcher = SCHEMATIC_ASSET.matcher(asset.name());
            if (matcher.matches() && !asset.label().isEmpty()) {
                files.add(new SchematicFile(asset.id(), asset.label(), matcher.group(2), asset.size()));
            }
        }
        Map<String, String> devices = new LinkedHashMap<>();
        Matcher meta = SCHEMATICS_META.matcher(group.body());
        if (meta.find()) {
            try {
                JsonObject json = GSON.fromJson(new String(Base64.getDecoder().decode(meta.group(1)), StandardCharsets.UTF_8), JsonObject.class);
                json.entrySet().forEach(e -> devices.put(e.getKey(), e.getValue().getAsString()));
            } catch (RuntimeException e) {
                SaveLogic.LOGGER.warn("Ignoring unreadable schematics data in the cloud");
            }
        }
        return new SchematicCloud(group.id(), files, devices);
    }

    public String ensureSchematicsGroup(SchematicCloud cloud) throws IOException, InterruptedException {
        return cloud.groupId() != null ? cloud.groupId()
                : store.createGroup(SCHEMATICS_TAG, "Schematics", "Litematica schematics synced by SaveLogic.");
    }

    /** Uploads one schematic under its path. Older uploads of the same path are removed by the caller. */
    public void uploadSchematic(String groupId, String path, String sha1, Path file) throws IOException, InterruptedException {
        store.uploadAsset(groupId, "f" + pathKey(path) + "." + sha1 + ".bin", path, file, Progress.NONE);
    }

    public void deleteSchematic(SchematicFile file) throws IOException, InterruptedException {
        store.deleteAsset(file.assetId());
    }

    /** Downloads a schematic and checks its contents against the fingerprint in its name. */
    public void downloadSchematic(SchematicFile file, Path target) throws IOException, InterruptedException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        Files.createDirectories(target.getParent());
        try (InputStream in = store.openAsset(file.assetId()); OutputStream out = Files.newOutputStream(target)) {
            byte[] buffer = new byte[1 << 16];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                digest.update(buffer, 0, read);
            }
        }
        if (!HexFormat.of().formatHex(digest.digest()).equals(file.sha1())) {
            Files.deleteIfExists(target);
            throw new IOException("Download of schematic " + file.path() + " was corrupted");
        }
    }

    /** Rewrites the schematics description: a readable list plus which computer last saved each schematic. */
    public void describeSchematics(String groupId, List<String> paths, Map<String, String> devices)
            throws IOException, InterruptedException {
        StringBuilder text = new StringBuilder("Litematica schematics synced by SaveLogic (" + paths.size() + ").\n\n");
        for (String path : paths) {
            text.append("- `").append(path).append("` (").append(devices.getOrDefault(path, "unknown")).append(")\n");
        }
        text.append("\nDon't edit or delete the attached files; SaveLogic keeps them in sync.\n\n");
        JsonObject json = new JsonObject();
        devices.forEach(json::addProperty);
        text.append("<!-- savelogic-schematics:")
                .append(Base64.getEncoder().encodeToString(GSON.toJson(json).getBytes(StandardCharsets.UTF_8))).append(" -->");
        store.describeGroup(groupId, "Schematics", text.toString());
    }

    private static String pathKey(String path) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(path.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 4);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // --- Setups (mods and configs) ---

    /** The newest complete setup uploaded for this Minecraft version, if any. */
    public CompletableFuture<Optional<CloudSave>> findSetup(String minecraftVersion) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                Group group = store.findGroup(setupTag(minecraftVersion));
                if (group == null) {
                    return Optional.empty();
                }
                return groupSaves(group.assets()).stream().findFirst();
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e.getMessage(), e);
            }
        });
    }

    /** Uploads a setup zip for this Minecraft version, replacing the previous one once the upload succeeds. */
    public CompletableFuture<Void> uploadSetup(String minecraftVersion, Path zipFile, String notes, Progress progress) {
        return CompletableFuture.runAsync(() -> {
            List<Path> tempParts = new ArrayList<>();
            try {
                String tag = setupTag(minecraftVersion);
                String name = setupName(minecraftVersion);
                List<Path> parts = splitIfNeeded(zipFile, tempParts);
                Group existing = store.findGroup(tag);
                String group = existing != null ? existing.id() : store.createGroup(tag, name, "Mods and configs uploaded by SaveLogic.");
                List<Asset> previous = existing != null ? existing.assets() : List.of();

                uploadParts(group, setupKey(minecraftVersion), name, parts, null, previous, progress);
                store.describeGroup(group, name, "Mods and configs for **Minecraft " + minecraftVersion + "**, uploaded by SaveLogic.\n\n"
                        + lastSavedLine(Files.size(zipFile), parts.size()) + "\n\n" + notes
                        + "\n\nDon't edit or delete the attached files; install this setup from Cloud Saves in Minecraft.");
                SaveLogic.LOGGER.info("Uploaded setup for Minecraft {} in {} part(s)", minecraftVersion, parts.size());
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e.getMessage(), e);
            } finally {
                deleteAll(tempParts);
            }
        });
    }

    public static String setupName(String minecraftVersion) {
        return "Mods & configs (Minecraft " + minecraftVersion + ")";
    }

    private static String setupTag(String minecraftVersion) {
        return SETUP_TAG_PREFIX + safeName(minecraftVersion);
    }

    private static String setupKey(String minecraftVersion) {
        return "setup_" + safeName(minecraftVersion);
    }

    private static String safeName(String value) {
        return value.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    // --- Shared upload steps ---

    /**
     * Uploads the parts as a new copy, then deletes the given previous assets, so a failed upload keeps the old
     * copy. Returns the new copy's stamp.
     */
    private String uploadParts(String group, String key, String label, List<Path> parts, String parent, List<Asset> previous,
                               Progress progress) throws IOException, InterruptedException {
        String stamp = LocalDateTime.now().format(STAMP);
        for (int i = 0; i < parts.size(); i++) {
            Path part = parts.get(i);
            progress.phase(parts.size() > 1 ? "Uploading part " + (i + 1) + " of " + parts.size() : "Uploading", Files.size(part));
            String name = key + "." + stamp + "." + (i + 1) + "-of-" + parts.size() + (parent != null ? ".p" + parent : "") + ".zip";
            store.uploadAsset(group, name, label, part, progress);
        }
        progress.phase("Finishing up", 0);
        for (Asset asset : previous) {
            store.deleteAsset(asset.id());
        }
        return stamp;
    }

    private static String lastSavedLine(long size, int partCount) {
        return "Last saved: " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) + "  \n"
                + "Size: " + String.format("%.1f MB", size / (1024.0 * 1024)) + (partCount > 1 ? " in " + partCount + " parts" : "");
    }

    private static void deleteAll(List<Path> files) {
        for (Path file : files) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
            }
        }
    }

    /** Downloads every part of a save and joins them into a single zip at target. */
    public CompletableFuture<Void> downloadSave(CloudSave save, Path target, Progress progress) {
        return CompletableFuture.runAsync(() -> {
            try (OutputStream out = Files.newOutputStream(target)) {
                int count = save.parts().size();
                byte[] buffer = new byte[1 << 16];
                for (int i = 0; i < count; i++) {
                    Asset part = save.parts().get(i);
                    progress.phase(count > 1 ? "Downloading part " + (i + 1) + " of " + count : "Downloading", part.size());
                    long done = 0;
                    try (InputStream in = store.openAsset(part.id())) {
                        int read;
                        while ((read = in.read(buffer)) > 0) {
                            out.write(buffer, 0, read);
                            done += read;
                            progress.bytes(done);
                        }
                    }
                    if (done != part.size()) {
                        throw new IOException("Download was incomplete: got " + done + " of " + part.size() + " bytes");
                    }
                }
            } catch (IOException | InterruptedException e) {
                throw new RuntimeException(e.getMessage(), e);
            }
        });
    }

    /** Null if the storage works for SaveLogic, otherwise a message explaining what is wrong. */
    public CompletableFuture<String> testConnection() {
        return CompletableFuture.supplyAsync(store::testConnection);
    }

    // --- Naming ---

    /** Builds a stable, file-name-safe key for a world folder name (GitHub rewrites spaces and symbols in asset names). */
    public static String worldKey(String worldName) {
        String safe = worldName.replaceAll("[^A-Za-z0-9_-]", "_");
        if (safe.length() > 60) {
            safe = safe.substring(0, 60);
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(worldName.getBytes(StandardCharsets.UTF_8));
            return safe + "-" + HexFormat.of().formatHex(hash, 0, 4);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String worldKeyOf(String assetName) {
        Matcher matcher = ASSET_NAME.matcher(assetName);
        return matcher.matches() ? matcher.group(1) : "";
    }

    private static String stampOf(String assetName) {
        Matcher matcher = ASSET_NAME.matcher(assetName);
        return matcher.matches() ? matcher.group(2) : "";
    }

    /** The newest complete upload for each key (used for setups). */
    static List<CloudSave> groupSaves(List<Asset> assets) {
        List<CloudSave> saves = new ArrayList<>();
        groupVersions(assets).values().forEach(versions -> saves.add(versions.get(0)));
        saves.sort(Comparator.comparing(CloudSave::worldName, String.CASE_INSENSITIVE_ORDER));
        return saves;
    }

    /** Every complete upload for each key, newest first by upload time. Unfinished uploads are left out. */
    static Map<String, List<CloudSave>> groupVersions(List<Asset> assets) {
        // key -> stamp -> parts (indexed by part number); stamp -> parent stamp for changes uploads
        Map<String, Map<String, Asset[]>> uploads = new LinkedHashMap<>();
        Map<String, String> parents = new HashMap<>();
        for (Asset asset : assets) {
            Matcher matcher = ASSET_NAME.matcher(asset.name());
            if (!matcher.matches()) {
                continue;
            }
            int part = Integer.parseInt(matcher.group(3));
            int count = Integer.parseInt(matcher.group(4));
            if (part < 1 || part > count) {
                continue;
            }
            Asset[] parts = uploads.computeIfAbsent(matcher.group(1), k -> new LinkedHashMap<>())
                    .computeIfAbsent(matcher.group(2), stamp -> new Asset[count]);
            if (parts.length != count) {
                continue; // Mismatched part counts under one timestamp; ignore the stray asset.
            }
            parts[part - 1] = asset;
            if (matcher.group(5) != null) {
                parents.put(matcher.group(2), matcher.group(5));
            }
        }

        Map<String, List<CloudSave>> result = new LinkedHashMap<>();
        uploads.forEach((key, byStamp) -> {
            List<CloudSave> versions = new ArrayList<>();
            byStamp.forEach((stamp, parts) -> {
                if (Arrays.stream(parts).allMatch(Objects::nonNull)) {
                    String label = parts[0].label().isEmpty() ? key : parts[0].label();
                    Instant uploaded = Arrays.stream(parts).map(Asset::created).max(Comparator.naturalOrder()).orElseThrow();
                    versions.add(new CloudSave(label, key, stamp, List.of(parts), uploaded, "", parents.get(stamp), 0));
                }
            });
            if (!versions.isEmpty()) {
                versions.sort(Comparator.comparing(CloudSave::uploaded).thenComparing(CloudSave::stamp).reversed());
                result.put(key, versions);
            }
        });
        return result;
    }

    private static List<Path> splitIfNeeded(Path zipFile, List<Path> tempParts) throws IOException {
        long size = Files.size(zipFile);
        if (size <= PART_SIZE) {
            return List.of(zipFile);
        }
        List<Path> parts = new ArrayList<>();
        try (InputStream in = Files.newInputStream(zipFile)) {
            for (long offset = 0; offset < size; offset += PART_SIZE) {
                Path part = Files.createTempFile("savelogic-part", ".zip");
                tempParts.add(part);
                try (OutputStream out = Files.newOutputStream(part)) {
                    copy(in, out, Math.min(PART_SIZE, size - offset));
                }
                parts.add(part);
            }
        }
        return parts;
    }

    private static void copy(InputStream in, OutputStream out, long length) throws IOException {
        byte[] buffer = new byte[1 << 16];
        long remaining = length;
        while (remaining > 0) {
            int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (read < 0) {
                throw new IOException("Unexpected end of file while splitting world");
            }
            out.write(buffer, 0, read);
            remaining -= read;
        }
    }
}
