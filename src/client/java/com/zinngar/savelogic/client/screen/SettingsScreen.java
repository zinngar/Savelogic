package com.zinngar.savelogic.client.screen;

import com.zinngar.savelogic.client.CloudStorageManager;
import com.zinngar.savelogic.SaveLogic;
import com.zinngar.savelogic.backup.AutoBackupManager;
import com.zinngar.savelogic.backup.BackupPruner;
import com.zinngar.savelogic.config.Config;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;

import java.util.concurrent.CompletableFuture;

public class SettingsScreen extends Screen {

    private static final Integer[] KEEP_CHOICES = {1, 3, 5, 10};
    /** 0 keeps every backup. */
    private static final Integer[] KEEP_BACKUP_CHOICES = {1, 3, 5, 10, 0};

    private static final String[] STORAGE_CHOICES = {Config.GITHUB, Config.FOLDER, Config.SFTP};

    private final Screen parent;
    /** Which storage is chosen, and what is typed for each kind (kept while switching between them). */
    private String storage;
    private String repoUrl;
    private String token;
    private String folder;
    private String sftpUrl;
    private String sftpPassword;
    private String device;
    private EditBox locationField;
    private EditBox secretField;
    private EditBox deviceField;
    private boolean automaticBackup;
    private boolean schematicsAutoSync;
    private boolean selfUpdateCheck;
    private boolean autoUpload;
    private int keepVersions;
    private int keepBackups;
    /** Size of savelogic-backups, worked out in the background; null until then. */
    private String backupsSize;
    private Component connectionStatus = Component.empty();

    public SettingsScreen(Screen parent) {
        super(Component.translatable("savelogic.settings.title"));
        this.parent = parent;
        this.automaticBackup = SaveLogic.CONFIG.automaticBackup;
        this.schematicsAutoSync = SaveLogic.CONFIG.schematicsAutoSync;
        this.selfUpdateCheck = SaveLogic.CONFIG.selfUpdateCheck;
        this.autoUpload = SaveLogic.CONFIG.autoUpload;
        this.keepVersions = SaveLogic.CONFIG.keepVersions;
        this.keepBackups = SaveLogic.CONFIG.keepBackups;
        Config config = SaveLogic.CONFIG;
        this.storage = config.storage;
        this.repoUrl = config.github.repositoryUrl == null ? "" : config.github.repositoryUrl;
        this.token = config.github.personalAccessToken == null ? "" : config.github.personalAccessToken;
        this.folder = config.folderPath;
        this.sftpUrl = config.sftp.url;
        this.sftpPassword = config.sftp.password == null ? "" : config.sftp.password;
        this.device = config.device().name();
        CompletableFuture.supplyAsync(() -> BackupPruner.describe(BackupPruner.sizeOf(AutoBackupManager.backupDir())))
                .thenAccept(size -> net.minecraft.client.Minecraft.getInstance().execute(() -> {
                    backupsSize = size;
                    if (this.minecraft != null && this.minecraft.gui.screen() == this) {
                        this.rebuildWidgets();
                    }
                }));
    }

    @Override
    protected void init() {
        int left = this.width / 2 - 150;

        // Storage: [GitHub / Folder / SFTP] [where] [Test]
        this.addRenderableWidget(CycleButton.builder(SettingsScreen::storageName, storage)
                .withValues(STORAGE_CHOICES)
                .displayOnlyValue()
                .create(left, 30, 70, 20, Component.literal("Storage"), (button, value) -> {
                    storage = value;
                    connectionStatus = Component.empty();
                    this.rebuildWidgets();
                }))
                .setTooltip(Tooltip.create(Component.literal("Where your cloud saves are kept: a private GitHub repository, "
                        + "a folder (a NAS share, another drive, or a synced folder like iCloud Drive or Dropbox), or an "
                        + "SFTP server such as a NAS with SSH turned on.")));
        locationField = new EditBox(this.font, left + 74, 30, 146, 20, locationLabel());
        locationField.setMaxLength(512);
        locationField.setHint(Component.literal(switch (storage) {
            case Config.FOLDER -> System.getProperty("os.name", "").startsWith("Windows") ? "Z:\\Minecraft" : "/Volumes/NAS/Minecraft";
            case Config.SFTP -> "sftp://you@nas.local/minecraft";
            default -> "https://github.com/you/minecraft-saves";
        }));
        locationField.setValue(location());
        locationField.setResponder(this::setLocation);
        this.addRenderableWidget(locationField);
        this.addRenderableWidget(Button.builder(Component.translatable("savelogic.settings.test"), button -> testConnection())
                .bounds(left + 224, 30, 76, 20).build());

        secretField = new EditBox(this.font, left, 64, 300, 20, secretLabel());
        secretField.setMaxLength(512);
        secretField.setHint(Component.literal(storage.equals(Config.SFTP) ? "" : "github_pat_..."));
        secretField.addFormatter((text, offset) -> FormattedCharSequence.forward("*".repeat(text.length()), Style.EMPTY));
        secretField.setValue(storage.equals(Config.SFTP) ? sftpPassword : token);
        secretField.setResponder(value -> {
            if (storage.equals(Config.SFTP)) {
                sftpPassword = value;
            } else {
                token = value;
            }
        });
        secretField.visible = !storage.equals(Config.FOLDER); // A folder needs no password.
        this.addRenderableWidget(secretField);

        deviceField = new EditBox(this.font, left, 98, 300, 20, Component.translatable("savelogic.settings.device"));
        deviceField.setMaxLength(40);
        deviceField.setValue(device);
        deviceField.setResponder(value -> device = value);
        this.addRenderableWidget(deviceField);

        this.addRenderableWidget(CycleButton.onOffBuilder(autoUpload)
                .create(left, 122, 147, 20, Component.translatable("savelogic.settings.auto_upload"),
                        (button, value) -> autoUpload = value));
        this.addRenderableWidget(CycleButton.builder((Integer value) -> Component.literal(String.valueOf(value)), keepVersions)
                .withValues(KEEP_CHOICES)
                .create(left + 153, 122, 147, 20, Component.translatable("savelogic.settings.keep_versions"),
                        (button, value) -> keepVersions = value));
        this.addRenderableWidget(CycleButton.onOffBuilder(automaticBackup)
                .create(left, 144, 147, 20, Component.translatable("savelogic.settings.auto_backup"),
                        (button, value) -> automaticBackup = value));
        this.addRenderableWidget(CycleButton.onOffBuilder(schematicsAutoSync)
                .create(left + 153, 144, 147, 20, Component.translatable("savelogic.settings.schematics_sync"),
                        (button, value) -> schematicsAutoSync = value));
        this.addRenderableWidget(CycleButton.onOffBuilder(selfUpdateCheck)
                .create(left, 166, 147, 20, Component.translatable("savelogic.settings.update_check"),
                        (button, value) -> selfUpdateCheck = value));
        this.addRenderableWidget(CycleButton.builder((Integer value) -> Component.literal(value == 0 ? "All" : String.valueOf(value)), keepBackups)
                .withValues(KEEP_BACKUP_CHOICES)
                .create(left + 153, 166, 147, 20, Component.translatable("savelogic.settings.keep_backups"),
                        (button, value) -> keepBackups = value))
                .setTooltip(Tooltip.create(Component.literal("How many backups of each world, and of your mods, to keep in "
                        + "savelogic-backups. Older ones are deleted." + (backupsSize == null ? "" : " They use " + backupsSize + " now."))));

        Button forget = this.addRenderableWidget(Button.builder(Component.literal(storage.equals(Config.SFTP)
                                ? "Forget Password" : "Forget Token").withStyle(ChatFormatting.RED), button -> confirmForget())
                .bounds(left, this.height - 50, 147, 20).build());
        forget.visible = !storage.equals(Config.FOLDER);

        this.addRenderableWidget(Button.builder(Component.translatable("gui.done"), button -> {
            SaveLogic.CONFIG.storage = storage;
            SaveLogic.CONFIG.github.repositoryUrl = repoUrl.trim();
            SaveLogic.CONFIG.github.personalAccessToken = token.trim();
            SaveLogic.CONFIG.folderPath = folder.trim();
            SaveLogic.CONFIG.sftp.url = sftpUrl.trim();
            SaveLogic.CONFIG.sftp.password = sftpPassword; // Passwords may start or end with spaces.
            if (!device.isBlank()) {
                SaveLogic.CONFIG.deviceName = device.trim();
            }
            SaveLogic.CONFIG.autoUpload = autoUpload;
            SaveLogic.CONFIG.keepVersions = keepVersions;
            SaveLogic.CONFIG.automaticBackup = automaticBackup;
            boolean fewerBackups = keepBackups != 0 && (SaveLogic.CONFIG.keepBackups == 0 || keepBackups < SaveLogic.CONFIG.keepBackups);
            SaveLogic.CONFIG.keepBackups = keepBackups;
            SaveLogic.CONFIG.schematicsAutoSync = schematicsAutoSync;
            SaveLogic.CONFIG.selfUpdateCheck = selfUpdateCheck;
            SaveLogic.CONFIG.save();
            if (fewerBackups) {
                AutoBackupManager.pruneInBackground();
            }
            this.onClose();
        }).bounds(left + 153, this.height - 50, 147, 20).build());

        this.addRenderableWidget(Button.builder(Component.translatable("gui.cancel"), button -> this.onClose())
                .bounds(this.width / 2 - 100, this.height - 26, 200, 20).build());
    }

    private static Component storageName(String kind) {
        return Component.literal(switch (kind) {
            case Config.FOLDER -> "Folder";
            case Config.SFTP -> "SFTP";
            default -> "GitHub";
        });
    }

    private Component locationLabel() {
        return Component.translatable(switch (storage) {
            case Config.FOLDER -> "savelogic.settings.folder";
            case Config.SFTP -> "savelogic.settings.sftp_url";
            default -> "savelogic.settings.repository";
        });
    }

    private Component secretLabel() {
        return Component.translatable(storage.equals(Config.SFTP) ? "savelogic.settings.sftp_password" : "savelogic.settings.token");
    }

    private String location() {
        return switch (storage) {
            case Config.FOLDER -> folder;
            case Config.SFTP -> sftpUrl;
            default -> repoUrl;
        };
    }

    private void setLocation(String value) {
        switch (storage) {
            case Config.FOLDER -> folder = value;
            case Config.SFTP -> sftpUrl = value;
            default -> repoUrl = value;
        }
    }

    private void testConnection() {
        connectionStatus = Component.literal("Testing...").withStyle(ChatFormatting.GRAY);
        String kind = storage;
        // Test what is typed in the fields, not what was saved before.
        CloudStorageManager.create(kind, location(), kind.equals(Config.SFTP) ? sftpPassword : token).testConnection()
                .thenAccept(problem -> this.minecraft.execute(() -> connectionStatus = problem == null
                        ? Component.literal(switch (kind) {
                            case Config.FOLDER -> "Connected! SaveLogic can write to this folder.";
                            case Config.SFTP -> "Connected! SaveLogic can write to this folder on the server.";
                            default -> "Connected! The token can write to this private repository.";
                        }).withStyle(ChatFormatting.GREEN)
                        : Component.literal(problem).withStyle(ChatFormatting.RED)));
    }

    private void confirmForget() {
        boolean sftp = storage.equals(Config.SFTP);
        this.minecraft.gui.setScreen(new ConfirmScreen(confirmed -> {
            if (confirmed) {
                if (sftp) {
                    SaveLogic.CONFIG.sftp.password = "";
                    sftpPassword = "";
                } else {
                    SaveLogic.CONFIG.github.personalAccessToken = "";
                    token = "";
                }
                SaveLogic.CONFIG.save();
                connectionStatus = Component.literal((sftp ? "Password" : "Token") + " removed from this computer.")
                        .withStyle(ChatFormatting.YELLOW);
            }
            this.minecraft.gui.setScreen(this);
        }, Component.literal(sftp ? "Forget Password" : "Forget Token"),
                Component.literal(sftp ? "Your cloud saves stay on the server; you will need to enter the password again to use them."
                        : "Your cloud saves stay on GitHub; you will need to paste the token again to use them.")));
    }

    @Override
    public void onClose() {
        this.minecraft.gui.setScreen(parent);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        int left = this.width / 2 - 150;
        graphics.centeredText(this.font, this.title, this.width / 2, 8, 0xFFFFFFFF);
        graphics.text(this.font, locationLabel(), left, 20, 0xFFA0A0A0);
        if (!storage.equals(Config.FOLDER)) {
            graphics.text(this.font, secretLabel(), left, 54, 0xFFA0A0A0);
        }
        graphics.text(this.font, Component.translatable("savelogic.settings.device"), left, 88, 0xFFA0A0A0);
        graphics.textWithWordWrap(this.font, connectionStatus, left, 192, 300, 0xFFFFFFFF);
    }
}
