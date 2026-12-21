package com.zinngar.savelogic.storage;

import com.zinngar.savelogic.util.Progress;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/**
 * Where SaveLogic keeps its files: GitHub releases, a folder (for example on a NAS), or an SFTP server. Everything
 * is stored as named files ("assets") in groups: one group per world, plus one for schematics and one per setup.
 * A group also has a name and a text description, which holds small details such as who has a world open.
 * <p>
 * {@link com.zinngar.savelogic.CloudStorage} builds versions, history and locks on top of this, the same way for
 * every kind of storage.
 */
public interface Store {

    /** label is a readable name kept with the file (the world's folder name); created orders uploads. */
    record Asset(String id, String name, long size, String label, Instant created) {}

    /** A group of assets. id is what the store needs to find it again; tag is its stable name. */
    record Group(String id, String tag, String name, String body, List<Asset> assets) {}

    /** Whether enough is filled in to try; doesn't check that it works (see {@link #testConnection()}). */
    boolean isConfigured();

    /** Every group whose tag starts with prefix, with its assets. */
    List<Group> listGroups(String tagPrefix) throws IOException, InterruptedException;

    /** The group with this tag, or null if there is none yet. Throws if the storage itself can't be reached. */
    Group findGroup(String tag) throws IOException, InterruptedException;

    /** Creates a group and returns its id. */
    String createGroup(String tag, String name, String body) throws IOException, InterruptedException;

    /** Replaces a group's name and description. A failure is logged, not thrown: it only affects what is shown. */
    void describeGroup(String groupId, String name, String body) throws IOException, InterruptedException;

    /** Deletes a group and everything in it. */
    void deleteGroup(Group group) throws IOException, InterruptedException;

    List<Asset> listAssets(String groupId) throws IOException, InterruptedException;

    /** Adds a file to a group. It only appears in listings once it is complete. */
    void uploadAsset(String groupId, String name, String label, Path file, Progress progress)
            throws IOException, InterruptedException;

    /** Deletes a file; one that is already gone is fine. A failure is logged, not thrown. */
    void deleteAsset(String assetId) throws IOException, InterruptedException;

    InputStream openAsset(String assetId) throws IOException, InterruptedException;

    /** Null if everything SaveLogic needs works, otherwise what is wrong, for the player. Blocks. */
    String testConnection();

    /** Where saves go, for messages ("saved on GitHub"): "on GitHub", "in your folder", "on the SFTP server". */
    String where();
}
