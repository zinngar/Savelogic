package com.zinngar.savelogic.storage;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.zinngar.savelogic.SaveLogic;
import com.zinngar.savelogic.util.Progress;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Storage as plain files in folders, shared by {@link FolderStore} and {@link SftpStore}. Each group is a folder
 * named after its tag, holding its assets as files plus {@value #INFO}, which keeps the group's name, description
 * and the assets' labels:
 * <pre>
 *   &lt;root&gt;/savelogic-My_World-1a2b3c4d/
 *       My_World-1a2b3c4d.20261221120000000.1-of-1.zip
 *       savelogic-group.json
 * </pre>
 * Files are written under a temporary name and renamed when complete, so an interrupted upload is never mistaken
 * for a finished one. An asset's id is {@code <tag>/<file name>}.
 */
public abstract class FileTreeStore implements Store {

    static final String INFO = "savelogic-group.json";
    static final String TEMP_SUFFIX = ".uploading";
    private static final String TEST_FILE = ".savelogic-test";
    private static final Gson GSON = new Gson();

    /** A file or folder inside the storage. */
    protected record Entry(String name, boolean directory, long size, Instant modified) {}

    // --- What each kind of storage provides. Paths are relative to the storage's root, separated by "/". ---

    /** Throws an IOException saying what is wrong, for the player, if the root folder can't be used. */
    protected abstract void checkRoot() throws IOException;

    /** The folder's contents; empty if it doesn't exist. */
    protected abstract List<Entry> list(String dir) throws IOException;

    protected abstract boolean exists(String path) throws IOException;

    /** Makes a folder directly inside the root; one that already exists is fine. */
    protected abstract void makeDir(String dir) throws IOException;

    protected abstract InputStream read(String path) throws IOException;

    /** Copies source to path, replacing any file there. Must not leave a partial file under path. */
    protected abstract void write(String path, Path source, Progress progress) throws IOException;

    /** Writes bytes to path, replacing any file there. Must not leave a partial file under path. */
    protected abstract void writeBytes(String path, byte[] data) throws IOException;

    /** Deletes a file or an empty folder; one that is already gone is fine. */
    protected abstract void delete(String path) throws IOException;

    // --- Store ---

    @Override
    public List<Group> listGroups(String tagPrefix) throws IOException {
        checkRoot();
        List<Group> groups = new ArrayList<>();
        for (Entry entry : list("")) {
            if (entry.directory() && entry.name().startsWith(tagPrefix)) {
                groups.add(group(entry.name()));
            }
        }
        return groups;
    }

    @Override
    public Group findGroup(String tag) throws IOException {
        checkRoot();
        return exists(tag) ? group(tag) : null;
    }

    private Group group(String tag) throws IOException {
        Info info = readInfo(tag);
        return new Group(tag, tag, info.name, info.body, assets(tag, info));
    }

    @Override
    public String createGroup(String tag, String name, String body) throws IOException {
        checkRoot();
        makeDir(tag);
        Info info = readInfo(tag);
        info.name = name;
        info.body = body;
        writeInfo(tag, info);
        return tag;
    }

    @Override
    public void describeGroup(String groupId, String name, String body) {
        try {
            Info info = readInfo(groupId);
            info.name = name;
            info.body = body;
            // Forget labels of files that are gone.
            Set<String> names = list(groupId).stream().map(Entry::name).collect(Collectors.toSet());
            info.labels.keySet().retainAll(names);
            writeInfo(groupId, info);
        } catch (IOException e) {
            SaveLogic.LOGGER.warn("Could not update the description of {} {}: {}", groupId, where(), e.getMessage());
        }
    }

    @Override
    public void deleteGroup(Group group) throws IOException {
        for (Entry entry : list(group.id())) {
            delete(group.id() + "/" + entry.name());
        }
        delete(group.id());
    }

    @Override
    public List<Asset> listAssets(String groupId) throws IOException {
        return assets(groupId, readInfo(groupId));
    }

    private List<Asset> assets(String tag, Info info) throws IOException {
        List<Asset> assets = new ArrayList<>();
        for (Entry entry : list(tag)) {
            String name = entry.name();
            if (!entry.directory() && !name.equals(INFO) && !name.endsWith(TEMP_SUFFIX) && !name.startsWith(".")) {
                assets.add(new Asset(tag + "/" + name, name, entry.size(), info.labels.getOrDefault(name, ""), entry.modified()));
            }
        }
        return assets;
    }

    @Override
    public void uploadAsset(String groupId, String name, String label, Path file, Progress progress) throws IOException {
        checkRoot();
        write(groupId + "/" + name, file, progress);
        if (label != null && !label.isEmpty()) {
            Info info = readInfo(groupId);
            if (!label.equals(info.labels.get(name))) {
                info.labels.put(name, label);
                writeInfo(groupId, info);
            }
        }
    }

    @Override
    public void deleteAsset(String assetId) {
        try {
            delete(assetId);
        } catch (IOException e) {
            SaveLogic.LOGGER.warn("Could not delete old cloud file {} {}: {}", assetId, where(), e.getMessage());
        }
    }

    @Override
    public InputStream openAsset(String assetId) throws IOException {
        return read(assetId);
    }

    @Override
    public String testConnection() {
        if (!isConfigured()) {
            return notConfiguredMessage();
        }
        try {
            checkRoot();
            byte[] probe = ("SaveLogic test " + System.nanoTime()).getBytes(StandardCharsets.UTF_8);
            writeBytes(TEST_FILE, probe);
            byte[] back;
            try (InputStream in = read(TEST_FILE)) {
                back = in.readAllBytes();
            }
            delete(TEST_FILE);
            if (!java.util.Arrays.equals(probe, back)) {
                return "A test file saved " + where() + " came back different.";
            }
            return null;
        } catch (IOException e) {
            return e.getMessage() != null ? e.getMessage() : e.toString();
        }
    }

    /** What to tell the player when nothing is filled in yet. */
    protected abstract String notConfiguredMessage();

    // --- The group's info file ---

    private static final class Info {
        String name = "";
        String body = "";
        Map<String, String> labels = new LinkedHashMap<>();
    }

    private Info readInfo(String tag) throws IOException {
        Info info = null;
        if (exists(tag + "/" + INFO)) {
            try (InputStream in = read(tag + "/" + INFO)) {
                info = GSON.fromJson(new String(in.readAllBytes(), StandardCharsets.UTF_8), Info.class);
            } catch (RuntimeException e) {
                SaveLogic.LOGGER.warn("Ignoring unreadable {} in {}", INFO, tag);
            }
        }
        if (info == null) {
            info = new Info();
        }
        if (info.name == null || info.name.isEmpty()) {
            info.name = tag;
        }
        if (info.body == null) {
            info.body = "";
        }
        if (info.labels == null) {
            info.labels = new LinkedHashMap<>();
        }
        return info;
    }

    private void writeInfo(String tag, Info info) throws IOException {
        JsonObject json = GSON.toJsonTree(info).getAsJsonObject();
        writeBytes(tag + "/" + INFO, GSON.toJson(json).getBytes(StandardCharsets.UTF_8));
    }
}
