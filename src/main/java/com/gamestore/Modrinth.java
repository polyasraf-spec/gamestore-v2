package com.gamestore;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;

/** Talks to the Modrinth API. Has no Minecraft code in it. */
public final class Modrinth {
    public enum Type {
        MOD("mod", "mods", "fabric", ".jar"),
        RESOURCE_PACK("resourcepack", "resourcepacks", "minecraft", ".zip"),
        SHADER("shader", "shaderpacks", "iris", ".zip");

        final String api, folder, loader, extension;

        Type(String api, String folder, String loader, String extension) {
            this.api = api;
            this.folder = folder;
            this.loader = loader;
            this.extension = extension;
        }
    }

    public record Project(String id, String title, long downloads) {}

    private final String base;
    private final String downloadPrefix;
    private final String gameVersion;
    private final Path gameDir;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public Modrinth(String gameVersion, Path gameDir) {
        this("https://api.modrinth.com/v2", "https://cdn.modrinth.com/", gameVersion, gameDir);
    }

    Modrinth(String base, String downloadPrefix, String gameVersion, Path gameDir) {
        this.base = base;
        this.downloadPrefix = downloadPrefix;
        this.gameVersion = gameVersion;
        this.gameDir = gameDir;
    }

    public List<Project> search(Type type, String query, int offset, int limit)
            throws IOException, InterruptedException {
        List<List<String>> facets = new ArrayList<>();
        facets.add(List.of("project_type:" + type.api));
        facets.add(List.of("versions:" + gameVersion));
        if (type != Type.RESOURCE_PACK) facets.add(List.of("categories:" + type.loader));
        String url = base + "/search?query=" + encode(query) + "&facets=" + encode(new Gson().toJson(facets))
                + "&offset=" + offset + "&limit=" + limit;
        List<Project> result = new ArrayList<>();
        for (JsonElement e : getJson(url).getAsJsonObject().getAsJsonArray("hits")) {
            JsonObject o = e.getAsJsonObject();
            result.add(new Project(o.get("project_id").getAsString(), o.get("title").getAsString(),
                    o.get("downloads").getAsLong()));
        }
        return result;
    }

    /** Downloads a project (and, for mods, what it requires). Returns the number of new files. */
    public int install(Type type, String projectId) throws IOException, InterruptedException {
        Set<String> done = type == Type.MOD ? installedModProjects() : new HashSet<>();
        if (done.contains(projectId)) return 0;
        return install(type, projectId, null, done);
    }

    private int install(Type type, String projectId, String versionId, Set<String> done)
            throws IOException, InterruptedException {
        if (projectId != null && !done.add(projectId)) return 0;
        JsonObject version;
        if (versionId != null && projectId == null) {
            version = getJson(base + "/version/" + encode(versionId)).getAsJsonObject();
            if (!done.add(version.get("project_id").getAsString())) return 0;
        } else {
            JsonArray versions = getJson(base + "/project/" + encode(projectId) + "/version?game_versions="
                    + encode("[\"" + gameVersion + "\"]") + "&loaders=" + encode("[\"" + type.loader + "\"]"))
                    .getAsJsonArray();
            if (versions.isEmpty()) throw new IOException("No file for Minecraft " + gameVersion);
            version = versions.get(0).getAsJsonObject(); // newest first
        }

        int count = 0;
        if (type == Type.MOD) {
            for (JsonElement e : version.getAsJsonArray("dependencies")) {
                JsonObject d = e.getAsJsonObject();
                if (!"required".equals(string(d, "dependency_type"))) continue;
                String dependency = string(d, "project_id");
                String dependencyVersion = dependency == null ? string(d, "version_id") : null;
                if (dependency != null || dependencyVersion != null) {
                    count += install(type, dependency, dependencyVersion, done);
                }
            }
        }
        return count + download(type, primaryFile(version));
    }

    private static JsonObject primaryFile(JsonObject version) throws IOException {
        JsonArray files = version.getAsJsonArray("files");
        if (files.isEmpty()) throw new IOException("This version has no file");
        for (JsonElement e : files) {
            if (e.getAsJsonObject().get("primary").getAsBoolean()) return e.getAsJsonObject();
        }
        return files.get(0).getAsJsonObject();
    }

    private int download(Type type, JsonObject file) throws IOException, InterruptedException {
        String name = file.get("filename").getAsString();
        String url = file.get("url").getAsString();
        if (name.contains("/") || name.contains("\\") || name.startsWith(".")
                || !name.toLowerCase(Locale.ROOT).endsWith(type.extension)) {
            throw new IOException("Unsafe file name: " + name);
        }
        if (!url.startsWith(downloadPrefix)) throw new IOException("Unexpected download address");

        Path folder = Files.createDirectories(gameDir.resolve(type.folder));
        Path target = folder.resolve(name);
        if (Files.exists(target)) return 0;

        Path temp = Files.createTempFile(folder, "gamestore-", ".part");
        try {
            HttpResponse<Path> response = http.send(request(url).build(),
                    HttpResponse.BodyHandlers.ofFile(temp));
            if (response.statusCode() != 200) throw new IOException("Download failed: " + response.statusCode());
            String expected = file.getAsJsonObject("hashes").get("sha512").getAsString();
            if (!sha512(temp).equalsIgnoreCase(expected)) throw new IOException("File is damaged (hash mismatch)");
            Files.move(temp, target);
        } finally {
            Files.deleteIfExists(temp);
        }
        return 1;
    }

    /** Which Modrinth projects are already in the mods folder, so they are not added twice. */
    private Set<String> installedModProjects() throws IOException, InterruptedException {
        Set<String> ids = new HashSet<>();
        Path mods = gameDir.resolve("mods");
        if (!Files.isDirectory(mods)) return ids;
        List<String> hashes = new ArrayList<>();
        try (DirectoryStream<Path> jars = Files.newDirectoryStream(mods, "*.jar")) {
            for (Path jar : jars) hashes.add(sha512(jar));
        }
        if (hashes.isEmpty()) return ids;
        String body = new Gson().toJson(Map.of("hashes", hashes, "algorithm", "sha512"));
        JsonObject found = send(request(base + "/version_files")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build()).getAsJsonObject();
        for (var entry : found.entrySet()) {
            ids.add(entry.getValue().getAsJsonObject().get("project_id").getAsString());
        }
        return ids;
    }

    private HttpRequest.Builder request(String url) {
        return HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(3))
                .header("User-Agent", "gamestore-mod/1.0.0");
    }

    private JsonElement getJson(String url) throws IOException, InterruptedException {
        return send(request(url).build());
    }

    private JsonElement send(HttpRequest request) throws IOException, InterruptedException {
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("Modrinth error " + response.statusCode());
        return JsonParser.parseString(response.body());
    }

    private static String string(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : null;
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    static String sha512(Path path) throws IOException {
        try (InputStream in = Files.newInputStream(path)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-512");
            byte[] buffer = new byte[65536];
            for (int n; (n = in.read(buffer)) > 0; ) digest.update(buffer, 0, n);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
