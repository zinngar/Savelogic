package com.zinngar.savelogic.storage;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.zinngar.savelogic.SaveLogic;
import com.zinngar.savelogic.util.Progress;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Stores groups as GitHub releases in a private repository (tag = group tag, release notes = description) and
 * assets as release assets, whose label keeps the readable name. Release assets can be up to 2 GB each and,
 * unlike files committed to the repo, deleting one actually frees the space.
 */
public final class GitHubStore implements Store {

    private static final Duration TRANSFER_TIMEOUT = Duration.ofHours(2);
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private static final Gson GSON = new Gson();

    private final String owner;
    private final String repo;
    private final String token;
    private final String apiBase;
    private final String uploadsBase;

    public GitHubStore(String repositoryUrl, String token) {
        // The system property only exists for SaveLogic's own tests, which run against a local fake GitHub.
        this(repositoryUrl, token, System.getProperty("savelogic.testApiBase", "https://api.github.com"),
                System.getProperty("savelogic.testApiBase", "https://uploads.github.com"));
    }

    GitHubStore(String repositoryUrl, String token, String apiBase, String uploadsBase) {
        String[] parts = parseRepoUrl(repositoryUrl);
        this.owner = parts[0];
        this.repo = parts[1];
        this.token = token == null ? "" : token.trim();
        this.apiBase = apiBase;
        this.uploadsBase = uploadsBase;
    }

    @Override
    public boolean isConfigured() {
        return !owner.isEmpty() && !repo.isEmpty() && !token.isEmpty();
    }

    @Override
    public String where() {
        return "on GitHub";
    }

    @Override
    public List<Group> listGroups(String tagPrefix) throws IOException, InterruptedException {
        List<Group> groups = new ArrayList<>();
        for (int page = 1; ; page++) {
            HttpResponse<String> response = send(api("/releases?per_page=100&page=" + page).GET());
            if (response.statusCode() != 200) {
                throw new IOException(describeError("list saves", response));
            }
            JsonArray array = GSON.fromJson(response.body(), JsonArray.class);
            for (JsonElement element : array) {
                JsonObject json = element.getAsJsonObject();
                if (json.get("tag_name").getAsString().startsWith(tagPrefix)) {
                    groups.add(toGroup(json));
                }
            }
            if (array.size() < 100) {
                return groups;
            }
        }
    }

    @Override
    public Group findGroup(String tag) throws IOException, InterruptedException {
        HttpResponse<String> response = send(api("/releases/tags/" + encode(tag)).GET());
        if (response.statusCode() == 404) {
            if (send(api("").GET()).statusCode() == 200) {
                return null; // Repository is fine; this release just doesn't exist yet.
            }
            throw new IOException(describeError("open repository", response));
        }
        if (response.statusCode() != 200) {
            throw new IOException(describeError("find release", response));
        }
        return toGroup(GSON.fromJson(response.body(), JsonObject.class));
    }

    private Group toGroup(JsonObject json) throws IOException, InterruptedException {
        String id = json.get("id").getAsString();
        return new Group(id, json.get("tag_name").getAsString(), stringOrEmpty(json, "name"), stringOrEmpty(json, "body"),
                listAssets(id));
    }

    @Override
    public String createGroup(String tag, String name, String body) throws IOException, InterruptedException {
        JsonObject json = new JsonObject();
        json.addProperty("tag_name", tag);
        json.addProperty("name", name);
        json.addProperty("body", body);
        json.addProperty("make_latest", "false");

        HttpResponse<String> response = send(api("/releases").POST(jsonBody(json)));
        if (response.statusCode() == 422 && createInitialCommit()) {
            // A release needs a commit to tag, and brand-new repositories have none.
            response = send(api("/releases").POST(jsonBody(json)));
        }
        if (response.statusCode() != 201) {
            throw new IOException(describeError("create a release for " + name, response));
        }
        return GSON.fromJson(response.body(), JsonObject.class).get("id").getAsString();
    }

    @Override
    public void describeGroup(String groupId, String name, String body) throws IOException, InterruptedException {
        JsonObject json = new JsonObject();
        json.addProperty("name", name);
        json.addProperty("body", body);
        HttpResponse<String> response = send(api("/releases/" + groupId).method("PATCH", jsonBody(json)));
        if (response.statusCode() != 200) {
            SaveLogic.LOGGER.warn("Could not update release notes: {}", describeError("update release", response));
        }
    }

    @Override
    public void deleteGroup(Group group) throws IOException, InterruptedException {
        send(api("/releases/" + group.id()).DELETE());
        send(api("/git/refs/tags/" + group.tag()).DELETE());
    }

    private boolean createInitialCommit() throws IOException, InterruptedException {
        JsonObject body = new JsonObject();
        body.addProperty("message", "Set up SaveLogic cloud saves");
        body.addProperty("content", Base64.getEncoder().encodeToString(
                "# Minecraft saves\n\nWorlds uploaded by SaveLogic are stored under Releases.\n"
                        .getBytes(StandardCharsets.UTF_8)));
        return send(api("/contents/README.md").PUT(jsonBody(body))).statusCode() == 201;
    }

    @Override
    public List<Asset> listAssets(String groupId) throws IOException, InterruptedException {
        List<Asset> assets = new ArrayList<>();
        for (int page = 1; ; page++) {
            HttpResponse<String> response = send(api("/releases/" + groupId + "/assets?per_page=100&page=" + page).GET());
            if (response.statusCode() != 200) {
                throw new IOException(describeError("list saves", response));
            }
            JsonArray array = GSON.fromJson(response.body(), JsonArray.class);
            for (JsonElement element : array) {
                JsonObject json = element.getAsJsonObject();
                assets.add(new Asset(json.get("id").getAsString(), json.get("name").getAsString(), json.get("size").getAsLong(),
                        stringOrEmpty(json, "label"), Instant.parse(json.get("created_at").getAsString())));
            }
            if (array.size() < 100) {
                return assets;
            }
        }
    }

    @Override
    public void uploadAsset(String groupId, String name, String label, Path file, Progress progress)
            throws IOException, InterruptedException {
        URI uri = URI.create(uploadsBase + "/repos/" + encode(owner) + "/" + encode(repo)
                + "/releases/" + groupId + "/assets?name=" + encode(name) + "&label=" + encode(label));
        HttpRequest.Builder request = authorized(HttpRequest.newBuilder(uri))
                .timeout(TRANSFER_TIMEOUT)
                .header("Content-Type", "application/zip")
                .POST(counting(HttpRequest.BodyPublishers.ofFile(file), progress));
        HttpResponse<String> response = send(request);
        if (response.statusCode() != 201) {
            throw new IOException(describeError("upload", response));
        }
    }

    @Override
    public void deleteAsset(String assetId) throws IOException, InterruptedException {
        HttpResponse<String> response = send(api("/releases/assets/" + assetId).DELETE());
        if (response.statusCode() != 204 && response.statusCode() != 404) {
            SaveLogic.LOGGER.warn("Could not delete old cloud save part {}: {}", assetId, describeError("delete", response));
        }
    }

    @Override
    public InputStream openAsset(String assetId) throws IOException, InterruptedException {
        HttpRequest request = api("/releases/assets/" + assetId)
                // setHeader, not header: the default Accept would otherwise also be sent, and GitHub then
                // returns the asset's JSON description instead of the file.
                .setHeader("Accept", "application/octet-stream")
                .timeout(TRANSFER_TIMEOUT)
                .GET().build();
        HttpResponse<InputStream> response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
        // GitHub answers with a redirect to a pre-signed storage URL, which must be fetched without our token.
        if (response.statusCode() / 100 == 3) {
            response.body().close();
            String location = response.headers().firstValue("Location")
                    .orElseThrow(() -> new IOException("GitHub download redirect had no location"));
            response = HTTP.send(HttpRequest.newBuilder(URI.create(location)).timeout(TRANSFER_TIMEOUT).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
        }
        if (response.statusCode() != 200) {
            String body;
            try (InputStream in = response.body()) {
                body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            throw new IOException("GitHub download failed (HTTP " + response.statusCode() + "): " + body);
        }
        return response.body();
    }

    @Override
    public String testConnection() {
        if (!isConfigured()) {
            return "Enter a repository URL and token first.";
        }
        try {
            HttpResponse<String> response = send(api("").GET());
            if (response.statusCode() == 404) {
                return explainNotFound();
            }
            if (response.statusCode() != 200) {
                return describeError("connect", response);
            }
            JsonObject repoJson = GSON.fromJson(response.body(), JsonObject.class);
            JsonObject permissions = repoJson.getAsJsonObject("permissions");
            if (permissions != null && !permissions.get("push").getAsBoolean()) {
                return "Token can read the repository but cannot write to it.";
            }
            if (!repoJson.get("private").getAsBoolean()) {
                return "Connected, but the repository is PUBLIC. Anyone could download your worlds.";
            }
            return null;
        } catch (IOException | InterruptedException e) {
            return "Could not reach GitHub: " + e.getMessage();
        }
    }

    /**
     * GitHub answers 404 (not 403) when a token isn't allowed to see a private repository, so check whether the
     * token itself works to tell a wrong URL / missing repository access apart from a bad token.
     */
    private String explainNotFound() throws IOException, InterruptedException {
        String repoName = owner + "/" + repo;
        HttpResponse<String> user = send(authorized(HttpRequest.newBuilder(URI.create(apiBase + "/user"))).GET());
        if (user.statusCode() != 200) {
            return describeError("sign in", user);
        }
        String login = GSON.fromJson(user.body(), JsonObject.class).get("login").getAsString();
        return "The token works (signed in as " + login + ") but can't see " + repoName + ". Check the URL, and on GitHub "
                + "edit the token: Repository access > Only select repositories > add " + repoName
                + ", and Permissions > Contents > Read and write.";
    }

    // --- HTTP helpers ---

    private HttpRequest.Builder api(String path) {
        URI uri = URI.create(apiBase + "/repos/" + encode(owner) + "/" + encode(repo) + path);
        return authorized(HttpRequest.newBuilder(uri)).timeout(Duration.ofMinutes(1));
    }

    private HttpRequest.Builder authorized(HttpRequest.Builder builder) {
        return builder
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "SaveLogic-Minecraft-Mod");
    }

    /** Wraps a body publisher so progress sees each chunk as the HTTP client takes it to send. */
    private static HttpRequest.BodyPublisher counting(HttpRequest.BodyPublisher inner, Progress progress) {
        return new HttpRequest.BodyPublisher() {
            @Override
            public long contentLength() {
                return inner.contentLength();
            }

            @Override
            public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
                AtomicLong sent = new AtomicLong();
                inner.subscribe(new Flow.Subscriber<ByteBuffer>() {
                    @Override public void onSubscribe(Flow.Subscription subscription) { subscriber.onSubscribe(subscription); }
                    @Override public void onNext(ByteBuffer item) {
                        progress.bytes(sent.addAndGet(item.remaining()));
                        subscriber.onNext(item);
                    }
                    @Override public void onError(Throwable throwable) { subscriber.onError(throwable); }
                    @Override public void onComplete() { subscriber.onComplete(); }
                });
            }
        };
    }

    private static HttpRequest.BodyPublisher jsonBody(JsonObject json) {
        return HttpRequest.BodyPublishers.ofString(GSON.toJson(json));
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) throws IOException, InterruptedException {
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String stringOrEmpty(JsonObject json, String field) {
        JsonElement value = json.get(field);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    private static String describeError(String action, HttpResponse<String> response) {
        String message;
        try {
            JsonObject json = GSON.fromJson(response.body(), JsonObject.class);
            message = json != null && json.has("message") ? json.get("message").getAsString() : response.body();
        } catch (RuntimeException e) {
            message = response.body();
        }
        String hint = switch (response.statusCode()) {
            case 401 -> " (check your token)";
            case 403, 404 -> " (check the repository URL and that the token has Contents read/write access to it)";
            default -> "";
        };
        return "GitHub " + action + " failed (HTTP " + response.statusCode() + "): " + message + hint;
    }

    /**
     * Accepts "https://github.com/owner/repo" (with or without ".git", a trailing slash or a "/tree/..." suffix),
     * the SSH form "git@github.com:owner/repo.git", or just "owner/repo".
     */
    static String[] parseRepoUrl(String url) {
        if (url == null) {
            return new String[]{"", ""};
        }
        String path = url.trim()
                .replaceFirst("^https?://", "")
                .replaceFirst("^(ssh://)?git@github\\.com[:/]", "")
                .replaceFirst("^(www\\.)?github\\.com/", "")
                .replaceFirst("\\.git$", "")
                .replaceAll("/+$", "");
        String[] parts = path.split("/");
        if (parts.length < 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            return new String[]{"", ""};
        }
        return new String[]{parts[0], parts[1]};
    }
}
