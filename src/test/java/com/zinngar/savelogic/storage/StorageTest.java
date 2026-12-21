package com.zinngar.savelogic.storage;

import com.zinngar.savelogic.CloudStorage;
import com.zinngar.savelogic.CloudStorage.CloudSave;
import com.zinngar.savelogic.CloudStorage.CloudWorld;
import com.zinngar.savelogic.CloudStorage.Device;
import com.zinngar.savelogic.CloudStorage.SchematicCloud;
import com.zinngar.savelogic.util.Progress;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Folder and SFTP storage, through the same {@link CloudStorage} calls the game makes: worlds with versions and
 * changes, locks, retention, schematics and setups. The SFTP tests run a real SFTP server (Apache MINA SSHD).
 */
class StorageTest {

    private static final Device MAC = new Device("mac-id", "MacBook");
    private static final Device PC = new Device("pc-id", "Gaming PC");

    @TempDir
    Path temp;

    private SshServer server;

    @AfterEach
    void stopServer() throws Exception {
        if (server != null) {
            server.stop(true);
        }
    }

    @Test
    void folderStorageKeepsWorldsSchematicsAndSetups() throws Exception {
        Path nas = Files.createDirectories(temp.resolve("nas"));
        everything(new CloudStorage(new FolderStore(nas.toString())), nas);
    }

    @Test
    void sftpStorageKeepsWorldsSchematicsAndSetups() throws Exception {
        Path served = Files.createDirectories(temp.resolve("served"));
        int port = startServer(served, temp.resolve("hostkey-a.ser"), 0);
        SftpStore store = new SftpStore("sftp://beau@127.0.0.1:" + port + "/minecraft", "secret", temp.resolve("known_hosts"));
        everything(new CloudStorage(store), served.resolve("minecraft"));
    }

    @Test
    void sftpPathInsideHomeFolderAndDefaultPort() {
        SftpStore store = new SftpStore("beau@nas.local/~/saves", "", temp.resolve("known_hosts"));
        assertTrue(store.isConfigured(), "user@host without sftp:// is accepted");
        assertFalse(new SftpStore("sftp://nas.local/saves", "", temp.resolve("k")).isConfigured(), "a user name is needed");
        assertFalse(new SftpStore("", "", temp.resolve("k")).isConfigured());
    }

    @Test
    void missingFolderIsReportedAndNotCreated() {
        Path unplugged = temp.resolve("Volumes").resolve("NAS");
        FolderStore store = new FolderStore(unplugged.toString());
        String problem = store.testConnection();
        assertNotNull(problem);
        assertTrue(problem.contains("isn't there"), problem);
        assertFalse(Files.exists(unplugged), "an unplugged share's folder must not be created on the local disk");
        assertNotNull(new FolderStore("").testConnection(), "an empty folder setting is reported");
    }

    @Test
    void sftpWrongPasswordIsExplained() throws Exception {
        int port = startServer(Files.createDirectories(temp.resolve("served")), temp.resolve("hostkey.ser"), 0);
        String problem = new SftpStore("sftp://beau@127.0.0.1:" + port + "/", "wrong", temp.resolve("known_hosts"))
                .testConnection();
        assertNotNull(problem);
        assertTrue(problem.contains("didn't accept"), problem);
    }

    @Test
    void sftpServerWhoseIdentityChangedIsRefused() throws Exception {
        Path served = Files.createDirectories(temp.resolve("served"));
        Path knownHosts = temp.resolve("known_hosts");
        int port = startServer(served, temp.resolve("hostkey-a.ser"), 0);
        String url = "sftp://beau@127.0.0.1:" + port + "/saves";
        assertNull(new SftpStore(url, "secret", knownHosts).testConnection(), "the first connection remembers the server");
        assertTrue(Files.readString(knownHosts).contains("127.0.0.1"));

        server.stop(true);
        startServer(served, temp.resolve("hostkey-b.ser"), port); // Same address, different machine.
        String problem = new SftpStore(url, "secret", knownHosts).testConnection();
        assertNotNull(problem, "a server with a different identity must be refused");
        assertTrue(problem.contains("identity changed"), problem);
    }

    @Test
    void nothingConfiguredIsReported() {
        assertFalse(new FolderStore(" ").isConfigured());
        assertNotNull(new SftpStore("nonsense url with spaces", "", temp.resolve("k")).testConnection());
    }

    /** The whole flow a player goes through, against one storage. root is where its files end up, to look at. */
    private void everything(CloudStorage cloud, Path root) throws Exception {
        assertNull(cloud.testConnection().join(), "the storage works");
        assertTrue(cloud.listWorlds().join().isEmpty());

        // A first, full upload from the Mac.
        byte[] full = random(300_000, 1);
        String first = cloud.uploadWorld("My World", file("full.zip", full), null, 1000L, MAC, 5, Progress.NONE).join();
        List<CloudWorld> worlds = cloud.listWorlds().join();
        assertEquals(1, worlds.size());
        CloudWorld world = worlds.get(0);
        assertEquals("My World", world.worldName(), "the readable world name is kept");
        assertEquals(1, world.versions().size());
        assertEquals("MacBook", world.newest().device());
        assertEquals(1000L, world.newest().lastPlayed());

        // Only the changes, from the PC.
        byte[] changes = random(20_000, 2);
        String second = cloud.uploadWorld("My World", file("changes.zip", changes), first, 2000L, PC, 5, Progress.NONE).join();
        world = cloud.findWorld("My World").join().orElseThrow();
        assertEquals(2, world.versions().size());
        CloudSave newest = world.newest();
        assertEquals(second, newest.stamp());
        assertEquals(first, newest.parent());
        assertEquals("Gaming PC", newest.device());

        CloudStorage.Chain fromFirst = CloudStorage.chain(world, newest, first);
        assertTrue(fromFirst.fromHave(), "a computer with the first version downloads only the changes");
        assertEquals(List.of(second), fromFirst.versions().stream().map(CloudSave::stamp).toList());
        assertEquals(2, CloudStorage.chain(world, newest, null).versions().size(), "a new computer needs both");

        Path downloaded = temp.resolve("down.zip");
        cloud.downloadSave(newest, downloaded, Progress.NONE).join();
        assertArrayEquals(changes, Files.readAllBytes(downloaded));
        cloud.downloadSave(world.versions().get(1), downloaded, Progress.NONE).join();
        assertArrayEquals(full, Files.readAllBytes(downloaded));

        // Locks.
        cloud.setLock("My World", MAC, true).join();
        assertEquals("MacBook", cloud.findWorld("My World").join().orElseThrow().lock().device());
        cloud.setLock("My World", PC, false).join();
        assertNotNull(cloud.findWorld("My World").join().orElseThrow().lock(), "another computer's lock stays");
        cloud.setLock("My World", MAC, false).join();
        assertNull(cloud.findWorld("My World").join().orElseThrow().lock());
        assertEquals("MacBook", cloud.findWorld("My World").join().orElseThrow().versions().get(1).device(),
                "who uploaded each version survives lock changes");

        // Retention: keeping 1 version, a new full copy replaces both older ones.
        byte[] fresh = random(100_000, 3);
        String third = cloud.uploadWorld("My World", file("fresh.zip", fresh), null, 3000L, MAC, 1, Progress.NONE).join();
        world = cloud.findWorld("My World").join().orElseThrow();
        assertEquals(List.of(third), world.versions().stream().map(CloudSave::stamp).toList());
        try (Stream<Path> files = Files.walk(root)) {
            assertEquals(1, files.filter(p -> p.getFileName().toString().endsWith(".zip")).count(),
                    "the old versions' files are deleted");
        }
        try (Stream<Path> files = Files.walk(root)) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(FileTreeStore.TEMP_SUFFIX)),
                    "no unfinished uploads are left behind");
        }

        // A second world with a name that isn't file-name safe.
        cloud.uploadWorld("Pooper's \"Base\" / 2", file("other.zip", random(5_000, 4)), null, 0, PC, 5, Progress.NONE).join();
        assertEquals(List.of("My World", "Pooper's \"Base\" / 2"),
                cloud.listWorlds().join().stream().map(CloudWorld::worldName).toList());

        // Schematics.
        SchematicCloud schematics = cloud.listSchematics();
        assertNull(schematics.groupId());
        String group = cloud.ensureSchematicsGroup(schematics);
        byte[] house = "a litematic".getBytes(StandardCharsets.UTF_8);
        cloud.uploadSchematic(group, "builds/house.litematic", sha1(house), file("house.litematic", house));
        cloud.describeSchematics(group, List.of("builds/house.litematic"), java.util.Map.of("builds/house.litematic", "MacBook"));
        schematics = cloud.listSchematics();
        assertEquals(1, schematics.files().size());
        assertEquals("builds/house.litematic", schematics.files().get(0).path());
        assertEquals("MacBook", schematics.devices().get("builds/house.litematic"));
        Path houseCopy = temp.resolve("copy/house.litematic");
        cloud.downloadSchematic(schematics.files().get(0), houseCopy);
        assertArrayEquals(house, Files.readAllBytes(houseCopy));
        cloud.deleteSchematic(schematics.files().get(0));
        assertTrue(cloud.listSchematics().files().isEmpty());

        // Setups (mods and configs).
        assertTrue(cloud.findSetup("26.3").join().isEmpty());
        byte[] setup = random(50_000, 5);
        cloud.uploadSetup("26.3", file("setup.zip", setup), "70 mods", Progress.NONE).join();
        Optional<CloudSave> found = cloud.findSetup("26.3").join();
        assertTrue(found.isPresent());
        cloud.downloadSave(found.get(), downloaded, Progress.NONE).join();
        assertArrayEquals(setup, Files.readAllBytes(downloaded));
        assertTrue(cloud.listWorlds().join().stream().noneMatch(w -> w.worldName().contains("Mods")),
                "a setup isn't listed as a world");
    }

    private int startServer(Path dir, Path hostKey, int port) throws Exception {
        server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setPort(port);
        server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(hostKey));
        server.setPasswordAuthenticator((user, password, session) -> "beau".equals(user) && "secret".equals(password));
        server.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
        server.setFileSystemFactory(new VirtualFileSystemFactory(dir));
        server.start();
        return server.getPort();
    }

    private Path file(String name, byte[] data) throws Exception {
        Path path = temp.resolve("upload").resolve(name);
        Files.createDirectories(path.getParent());
        return Files.write(path, data);
    }

    private static byte[] random(int size, long seed) {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        return data;
    }

    private static String sha1(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(data));
    }
}
