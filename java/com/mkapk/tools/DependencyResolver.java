package com.mkapk.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.collection.CollectResult;
import org.eclipse.aether.collection.DependencyCollectionException;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.graph.Exclusion;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.util.artifact.JavaScopes;
import org.eclipse.aether.util.version.GenericVersionScheme;
import org.eclipse.aether.version.Version;
import org.eclipse.aether.version.VersionScheme;

import java.io.*;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

public class DependencyResolver implements ToolHandler {

    private static final int GRAPH_MAGIC = 0x4D4B4447; // "MKDG" in Little-Endian
    private static final short GRAPH_VERSION = 1;
    private static final int MAX_REDIRECT_DEPTH = 6;
    private static final int DOWNLOAD_THREADS = 6;

    private final Set<URL> dynamicClassPathUrls;

    public DependencyResolver(Set<URL> dynamicClassPathUrls) {
        this.dynamicClassPathUrls = dynamicClassPathUrls;
    }

    private static File getLocalCacheDir() {
        String home = System.getenv("HOME");
        if (home == null || home.isEmpty()) {
            home = System.getProperty("user.home");
        }
        File cacheDir = new File(home, ".mkapk/lib");

        if (!cacheDir.exists()) {
            cacheDir.mkdirs();
        }
        return cacheDir;
    }

    // 1. GRAPH NODE & METADATA DATA STRUCTURES

    public static class GraphNode {
        public final String groupId;
        public final String artifactId;
        public final String version;
        public final String extension;
        public final String relativePath;
        public File file;

        public GraphNode(String groupId, String artifactId, String version, String extension, String relativePath, File file) {
            this.groupId = groupId;
            this.artifactId = artifactId;
            this.version = version;
            this.extension = extension;
            this.relativePath = relativePath;
            this.file = file;
        }

        public String getGaKey() {
            // Use the actual resolved artifact directory (<group>/<artifactId>/<version>/<file>)
            // so KMP platform resolutions (-android / -jvm) mediate against base coordinates.
            if (relativePath != null && !relativePath.isEmpty()) {
                String normalized = relativePath.replace('\\', '/');
                String[] parts = normalized.split("/");
                if (parts.length >= 3) {
                    String resolvedId = stripKmpSuffix(parts[parts.length - 3]);
                    return groupId + ":" + resolvedId;
                }
            }
            return groupId + ":" + stripKmpSuffix(artifactId);
        }

        public String getGavKey() {
            return groupId + ":" + artifactId + ":" + version;
        }

        public String serialize() {
            return groupId + ":" + artifactId + ":" + version + ":" + extension + ":" + relativePath;
        }

        public static GraphNode deserialize(String raw, File cacheDir) {
            String[] parts = raw.split(":", 5);
            if (parts.length < 5) return null;
            File f = new File(cacheDir, parts[4]);
            return new GraphNode(parts[0], parts[1], parts[2], parts[3], parts[4], f);
        }

        public Artifact toArtifact() {
            return new DefaultArtifact(groupId, artifactId, "", extension, version);
        }
    }

    private static class ExcludeRule {
        final String group;
        final String module;

        ExcludeRule(String group, String module) {
            this.group = (group == null || group.isEmpty()) ? "*" : group;
            this.module = (module == null || module.isEmpty()) ? "*" : module;
        }

        boolean matches(String groupId, String artifactId) {
            boolean groupMatch = "*".equals(group) || group.equals(groupId);
            boolean moduleMatch = "*".equals(module) || module.equals(artifactId);
            return groupMatch && moduleMatch;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ExcludeRule)) return false;
            ExcludeRule that = (ExcludeRule) o;
            return group.equals(that.group) && module.equals(that.module);
        }

        @Override
        public int hashCode() {
            return Objects.hash(group, module);
        }
    }

    private static class CapabilityRef {
        final String group;
        final String name;
        final String version;

        CapabilityRef(String group, String name, String version) {
            this.group = group;
            this.name = name;
            this.version = version;
        }

        String key() {
            return group + ":" + name;
        }
    }

    private static class ModuleFileEntry {
        final String name;
        final String url;

        ModuleFileEntry(String name, String url) {
            this.name = name;
            this.url = url;
        }
    }

    private static class ModuleDependency {
        final String group;
        final String module;
        final String version;
        final boolean strict;
        final Set<ExcludeRule> excludes;

        ModuleDependency(String group, String module, String version, boolean strict, Set<ExcludeRule> excludes) {
            this.group = group;
            this.module = module;
            this.version = version;
            this.strict = strict;
            this.excludes = excludes;
        }
    }

    private static class ModuleAvailableAt {
        final String url;
        final String group;
        final String module;
        final String version;

        ModuleAvailableAt(String url, String group, String module, String version) {
            this.url = url;
            this.group = group;
            this.module = module;
            this.version = version;
        }
    }

    private static class ModuleVariant {
        final String name;
        final Map<String, String> attributes;
        final ModuleAvailableAt availableAt;
        final List<ModuleFileEntry> files;
        final List<ModuleDependency> dependencies;
        final List<ModuleDependency> constraints;
        final List<CapabilityRef> capabilities;
        final Set<ExcludeRule> excludes;

        ModuleVariant(String name,
                      Map<String, String> attributes,
                      ModuleAvailableAt availableAt,
                      List<ModuleFileEntry> files,
                      List<ModuleDependency> dependencies,
                      List<ModuleDependency> constraints,
                      List<CapabilityRef> capabilities,
                      Set<ExcludeRule> excludes) {
            this.name = name;
            this.attributes = attributes;
            this.availableAt = availableAt;
            this.files = files;
            this.dependencies = dependencies;
            this.constraints = constraints;
            this.capabilities = capabilities;
            this.excludes = excludes;
        }
    }

    private static class ModuleMetadata {
        final String baseUrl;
        final List<ModuleVariant> variants;

        ModuleMetadata(String baseUrl, List<ModuleVariant> variants) {
            this.baseUrl = baseUrl;
            this.variants = variants;
        }
    }

    private static class PlannedNode {
        final String groupId;
        final String artifactId;
        final String version;
        final String preferredExtension;
        final String moduleBaseUrl;
        final List<ModuleFileEntry> moduleFiles;
        final List<CapabilityRef> capabilities;
        final Set<String> childrenKeys = new LinkedHashSet<>();

        PlannedNode(String groupId,
                    String artifactId,
                    String version,
                    String preferredExtension,
                    String moduleBaseUrl,
                    List<ModuleFileEntry> moduleFiles,
                    List<CapabilityRef> capabilities) {
            this.groupId = groupId;
            this.artifactId = artifactId;
            this.version = version;
            this.preferredExtension = preferredExtension;
            this.moduleBaseUrl = moduleBaseUrl;
            this.moduleFiles = moduleFiles;
            this.capabilities = capabilities;
        }

        String getGavKey() {
            return groupId + ":" + artifactId + ":" + version;
        }

        String getGaKey() {
            return groupId + ":" + stripKmpSuffix(artifactId);
        }

        Artifact toArtifact() {
            return new DefaultArtifact(groupId, artifactId, "", preferredExtension, version);
        }
    }

    private static String stripKmpSuffix(String artifactId) {
        if (artifactId == null) return "";
        if (artifactId.endsWith("-android") && artifactId.length() > 8) {
            return artifactId.substring(0, artifactId.length() - 8);
        }
        if (artifactId.endsWith("-jvm") && artifactId.length() > 4) {
            return artifactId.substring(0, artifactId.length() - 4);
        }
        return artifactId;
    }

    private static int platformPreferenceScore(String artifactIdOrPath) {
        if (artifactIdOrPath == null) return 0;
        if (artifactIdOrPath.contains("-android/") || artifactIdOrPath.endsWith("-android")) return 2;
        if (artifactIdOrPath.contains("-jvm/") || artifactIdOrPath.endsWith("-jvm")) return 1;
        return 0;
    }

    // 2. LITTLE-ENDIAN BINARY I/O HELPERS

    private static void writeIntLE(OutputStream os, int value) throws IOException {
        os.write(value & 0xFF);
        os.write((value >>> 8) & 0xFF);
        os.write((value >>> 16) & 0xFF);
        os.write((value >>> 24) & 0xFF);
    }

    private static void writeShortLE(OutputStream os, short value) throws IOException {
        os.write(value & 0xFF);
        os.write((value >>> 8) & 0xFF);
    }

    private static int readIntLE(InputStream is) throws IOException {
        int b0 = is.read();
        int b1 = is.read();
        int b2 = is.read();
        int b3 = is.read();
        if ((b0 | b1 | b2 | b3) < 0) throw new EOFException();
        return (b0) | (b1 << 8) | (b2 << 16) | (b3 << 24);
    }

    private static short readShortLE(InputStream is) throws IOException {
        int b0 = is.read();
        int b1 = is.read();
        if ((b0 | b1) < 0) throw new EOFException();
        return (short) ((b0) | (b1 << 8));
    }

    // 3. BINARY GRAPH READ / WRITE

    private static List<GraphNode> readDependencyGraph(File graphFile, File cacheDir) {
        if (!graphFile.exists() || graphFile.length() < 10) {
            return null;
        }

        try (InputStream is = new BufferedInputStream(new FileInputStream(graphFile))) {
            int magic = readIntLE(is);
            if (magic != GRAPH_MAGIC) return null;

            short version = readShortLE(is);
            if (version != GRAPH_VERSION) return null;

            int nodeCount = readIntLE(is);
            if (nodeCount <= 0 || nodeCount > 50000) return null;

            List<GraphNode> nodes = new ArrayList<>(nodeCount);
            for (int i = 0; i < nodeCount; i++) {
                int len = readIntLE(is);
                if (len <= 0 || len > 65536) return null;

                byte[] buf = new byte[len];
                int totalRead = 0;
                while (totalRead < len) {
                    int r = is.read(buf, totalRead, len - totalRead);
                    if (r < 0) throw new EOFException();
                    totalRead += r;
                }

                String line = new String(buf, StandardCharsets.UTF_8);
                GraphNode node = GraphNode.deserialize(line, cacheDir);
                if (node == null || node.file == null || !node.file.exists() || node.file.length() == 0) {
                    return null;
                }

                File transitiveGraphFile = new File(node.file.getParentFile(), "graph.bin");
                if (!transitiveGraphFile.exists() || transitiveGraphFile.length() < 10) {
                    return null;
                }

                nodes.add(node);
            }
            return nodes;
        } catch (Exception e) {
            return null;
        }
    }

    private static void writeDependencyGraph(File graphFile, List<GraphNode> nodes) {
        File dir = graphFile.getParentFile();
        if (dir != null && !dir.exists()) {
            dir.mkdirs();
        }

        File tempFile = new File(dir, "graph.bin.tmp." + System.currentTimeMillis() + "." + System.nanoTime());
        try {
            try (OutputStream os = new BufferedOutputStream(new FileOutputStream(tempFile))) {
                writeIntLE(os, GRAPH_MAGIC);
                writeShortLE(os, GRAPH_VERSION);
                writeIntLE(os, nodes.size());

                for (GraphNode node : nodes) {
                    byte[] utf8 = node.serialize().getBytes(StandardCharsets.UTF_8);
                    writeIntLE(os, utf8.length);
                    os.write(utf8);
                }
                os.flush();
            }

            try {
                Files.move(tempFile.toPath(), graphFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempFile.toPath(), graphFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            if (tempFile.exists()) {
                tempFile.delete();
            }
        }
    }

    // 4. GRADLE MODULE METADATA (.module) FETCHING & PARSING

    private static HttpClient createHttpClient() {
        return HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    private static void atomicWriteBytes(File target, byte[] data) throws IOException {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        File temp = new File(parent, target.getName() + ".tmp." + System.nanoTime());
        try {
            Files.write(temp.toPath(), data);
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            if (temp.exists()) temp.delete();
            throw e;
        }
    }

    private static String extractString(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return null;
        JsonElement el = obj.get(key);
        return el.isJsonPrimitive() ? el.getAsString() : null;
    }

    private static ModuleMetadata parseModuleJson(String jsonText, String baseUrl) {
        try {
            JsonObject root = JsonParser.parseString(jsonText).getAsJsonObject();
            if (!root.has("variants") || !root.get("variants").isJsonArray()) {
                return null;
            }
            JsonArray variantsArr = root.getAsJsonArray("variants");
            List<ModuleVariant> variants = new ArrayList<>();

            for (JsonElement vEl : variantsArr) {
                if (!vEl.isJsonObject()) continue;
                JsonObject vObj = vEl.getAsJsonObject();
                String vName = extractString(vObj, "name");
                if (vName == null) vName = "";

                Map<String, String> attrs = new LinkedHashMap<>();
                if (vObj.has("attributes") && vObj.get("attributes").isJsonObject()) {
                    JsonObject attrsObj = vObj.getAsJsonObject("attributes");
                    for (Map.Entry<String, JsonElement> e : attrsObj.entrySet()) {
                        if (e.getValue() != null && e.getValue().isJsonPrimitive()) {
                            attrs.put(e.getKey(), e.getValue().getAsString());
                        }
                    }
                }

                ModuleAvailableAt availableAt = null;
                if (vObj.has("available-at") && vObj.get("available-at").isJsonObject()) {
                    JsonObject aaObj = vObj.getAsJsonObject("available-at");
                    String aaUrl = extractString(aaObj, "url");
                    String aaGroup = extractString(aaObj, "group");
                    String aaModule = extractString(aaObj, "module");
                    String aaVersion = extractString(aaObj, "version");
                    if (aaGroup != null && aaModule != null && aaVersion != null) {
                        availableAt = new ModuleAvailableAt(aaUrl, aaGroup, aaModule, aaVersion);
                    }
                }

                List<ModuleFileEntry> files = new ArrayList<>();
                if (vObj.has("files") && vObj.get("files").isJsonArray()) {
                    for (JsonElement fEl : vObj.getAsJsonArray("files")) {
                        if (!fEl.isJsonObject()) continue;
                        JsonObject fObj = fEl.getAsJsonObject();
                        String fName = extractString(fObj, "name");
                        String fUrl = extractString(fObj, "url");
                        if (fName != null && (fName.endsWith(".aar") || fName.endsWith(".jar"))) {
                            files.add(new ModuleFileEntry(fName, fUrl != null ? fUrl : fName));
                        }
                    }
                }

                Set<ExcludeRule> variantExcludes = parseExcludes(vObj);
                List<ModuleDependency> deps = parseModuleDependencies(vObj, "dependencies", variantExcludes);
                List<ModuleDependency> constraints = parseModuleDependencies(vObj, "dependencyConstraints", Collections.emptySet());

                List<CapabilityRef> capabilities = new ArrayList<>();
                if (vObj.has("capabilities") && vObj.get("capabilities").isJsonArray()) {
                    for (JsonElement cEl : vObj.getAsJsonArray("capabilities")) {
                        if (!cEl.isJsonObject()) continue;
                        JsonObject cObj = cEl.getAsJsonObject();
                        String cGroup = extractString(cObj, "group");
                        String cName = extractString(cObj, "name");
                        String cVer = extractString(cObj, "version");
                        if (cGroup != null && cName != null) {
                            capabilities.add(new CapabilityRef(cGroup, cName, cVer != null ? cVer : ""));
                        }
                    }
                }

                variants.add(new ModuleVariant(vName, attrs, availableAt, files, deps, constraints, capabilities, variantExcludes));
            }
            return new ModuleMetadata(baseUrl, variants);
        } catch (Exception e) {
            return null;
        }
    }

    private static Set<ExcludeRule> parseExcludes(JsonObject obj) {
        if (obj == null || !obj.has("excludes") || !obj.get("excludes").isJsonArray()) {
            return Collections.emptySet();
        }
        Set<ExcludeRule> excludes = new LinkedHashSet<>();
        for (JsonElement eEl : obj.getAsJsonArray("excludes")) {
            if (!eEl.isJsonObject()) continue;
            JsonObject eObj = eEl.getAsJsonObject();
            excludes.add(new ExcludeRule(extractString(eObj, "group"), extractString(eObj, "module")));
        }
        return excludes;
    }

    private static List<ModuleDependency> parseModuleDependencies(JsonObject vObj, String arrayKey, Set<ExcludeRule> parentExcludes) {
        if (vObj == null || !vObj.has(arrayKey) || !vObj.get(arrayKey).isJsonArray()) {
            return Collections.emptyList();
        }
        List<ModuleDependency> list = new ArrayList<>();
        for (JsonElement dEl : vObj.getAsJsonArray(arrayKey)) {
            if (!dEl.isJsonObject()) continue;
            JsonObject dObj = dEl.getAsJsonObject();
            String dGroup = extractString(dObj, "group");
            String dModule = extractString(dObj, "module");
            if (dGroup == null || dModule == null) continue;

            String version = null;
            boolean strict = false;
            if (dObj.has("version") && dObj.get("version").isJsonObject()) {
                JsonObject verObj = dObj.getAsJsonObject("version");
                String strictly = extractString(verObj, "strictly");
                String requires = extractString(verObj, "requires");
                String prefers = extractString(verObj, "prefers");
                if (strictly != null && !strictly.isEmpty()) {
                    version = strictly;
                    strict = true;
                } else if (requires != null && !requires.isEmpty()) {
                    version = requires;
                } else if (prefers != null && !prefers.isEmpty()) {
                    version = prefers;
                }
            }

            // Skip platform/BOM/enforced-platform dependency entries unless they provide constraints
            if (dObj.has("attributes") && dObj.get("attributes").isJsonObject()) {
                String cat = extractString(dObj.getAsJsonObject("attributes"), "org.gradle.category");
                if ("platform".equals(cat) || "enforced-platform".equals(cat)) {
                    continue;
                }
            }

            Set<ExcludeRule> depExcludes = new LinkedHashSet<>(parentExcludes);
            depExcludes.addAll(parseExcludes(dObj));
            list.add(new ModuleDependency(dGroup, dModule, version, strict, depExcludes));
        }
        return list;
    }

    private static ModuleMetadata fetchModuleMetadata(HttpClient httpClient,
                                                      File cacheDir,
                                                      List<RemoteRepository> repos,
                                                      Map<String, Optional<ModuleMetadata>> moduleCache,
                                                      String groupId,
                                                      String artifactId,
                                                      String version,
                                                      String explicitUrl) {
        String gavKey = groupId + ":" + artifactId + ":" + version;
        Optional<ModuleMetadata> cached = moduleCache.get(gavKey);
        if (cached != null) {
            return cached.orElse(null);
        }

        String groupPath = groupId.replace('.', '/');
        String relModulePath = groupPath + "/" + artifactId + "/" + version + "/" + artifactId + "-" + version + ".module";
        File localModuleFile = new File(cacheDir, relModulePath);

        // 1. Check local cache first
        if (localModuleFile.isFile() && localModuleFile.length() > 0) {
            try {
                String content = Files.readString(localModuleFile.toPath(), StandardCharsets.UTF_8);
                String baseUrl = (explicitUrl != null)
                        ? parentUrl(explicitUrl)
                        : repos.get(0).getUrl() + groupPath + "/" + artifactId + "/" + version + "/";
                ModuleMetadata parsed = parseModuleJson(content, baseUrl);
                if (parsed != null) {
                    moduleCache.put(gavKey, Optional.of(parsed));
                    return parsed;
                }
            } catch (Exception ignored) {}
        }

        // 2. Build candidate URLs (explicit available-at URL first, then configured repos)
        List<String> candidateUrls = new ArrayList<>();
        if (explicitUrl != null && !explicitUrl.isEmpty()) {
            candidateUrls.add(explicitUrl);
        }
        for (RemoteRepository repo : repos) {
            String repoUrl = repo.getUrl();
            if (!repoUrl.endsWith("/")) repoUrl += "/";
            candidateUrls.add(repoUrl + relModulePath);
        }

        for (String url : candidateUrls) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(15))
                        .GET()
                        .build();
                HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() == 200 && resp.body() != null && resp.body().length > 0) {
                    String jsonText = new String(resp.body(), StandardCharsets.UTF_8);
                    ModuleMetadata parsed = parseModuleJson(jsonText, parentUrl(url));
                    if (parsed != null) {
                        try {
                            atomicWriteBytes(localModuleFile, resp.body());
                        } catch (IOException ignored) {}
                        moduleCache.put(gavKey, Optional.of(parsed));
                        return parsed;
                    }
                }
            } catch (Exception ignored) {}
        }

        moduleCache.put(gavKey, Optional.empty());
        return null;
    }

    private static String parentUrl(String url) {
        if (url == null) return "";
        int slash = url.lastIndexOf('/');
        return slash >= 0 ? url.substring(0, slash + 1) : url;
    }

    private static String resolveRelativeUrl(String baseUrl, String relativeOrAbsolute) {
        if (relativeOrAbsolute == null || relativeOrAbsolute.isEmpty()) return baseUrl;
        if (relativeOrAbsolute.startsWith("http://") || relativeOrAbsolute.startsWith("https://")) {
            return relativeOrAbsolute;
        }
        try {
            return URI.create(baseUrl).resolve(relativeOrAbsolute).toString();
        } catch (Exception e) {
            return baseUrl + relativeOrAbsolute;
        }
    }

    private static ModuleVariant selectRuntimeVariant(ModuleMetadata metadata) {
        if (metadata == null || metadata.variants.isEmpty()) return null;

        ModuleVariant best = null;
        int bestScore = Integer.MIN_VALUE;

        for (ModuleVariant v : metadata.variants) {
            Map<String, String> attrs = v.attributes;
            String category = attrs.get("org.gradle.category");
            if (category != null && !"library".equalsIgnoreCase(category)) {
                continue;
            }

            String usage = attrs.get("org.gradle.usage");
            if (usage != null) {
                String uLower = usage.toLowerCase(Locale.ROOT);
                if (uLower.contains("kotlin-api") || uLower.contains("kotlin-metadata")
                        || uLower.contains("sources") || uLower.contains("javadoc")) {
                    continue;
                }
            }

            String docsType = attrs.get("org.gradle.docstype");
            if (docsType != null) {
                continue;
            }

            String platformType = attrs.get("org.jetbrains.kotlin.platform.type");
            if (platformType != null) {
                String pLower = platformType.toLowerCase(Locale.ROOT);
                if ("common".equals(pLower) || "native".equals(pLower) || "js".equals(pLower) || "wasm".equals(pLower)) {
                    continue;
                }
            }

            String libElements = attrs.get("org.gradle.libraryelements");
            if (libElements != null) {
                String lLower = libElements.toLowerCase(Locale.ROOT);
                if ("sources".equals(lLower) || "javadoc".equals(lLower)) {
                    continue;
                }
            }

            if (v.availableAt == null && v.files.isEmpty() && v.dependencies.isEmpty()) {
                continue;
            }

            int score = 0;

            if ("java-runtime".equalsIgnoreCase(usage)) score += 1000;
            else if ("java-api".equalsIgnoreCase(usage)) score += 200;

            if ("androidJvm".equalsIgnoreCase(platformType)) score += 500;
            else if ("jvm".equalsIgnoreCase(platformType)) score += 300;

            String jvmEnv = attrs.get("org.gradle.jvm.environment");
            if ("android".equalsIgnoreCase(jvmEnv)) score += 400;
            else if ("standard-jvm".equalsIgnoreCase(jvmEnv)) score += 200;

            String buildType = attrs.get("com.android.build.api.attributes.BuildTypeAttr");
            if ("release".equalsIgnoreCase(buildType)) score += 100;
            else if (buildType == null) score += 50;
            else if ("debug".equalsIgnoreCase(buildType)) score += 10;

            if ("aar".equalsIgnoreCase(libElements)) score += 80;
            else if ("jar".equalsIgnoreCase(libElements)) score += 40;

            String nameLower = v.name.toLowerCase(Locale.ROOT);
            if (nameLower.contains("android") && nameLower.contains("runtime")) score += 60;
            else if (nameLower.contains("releaseruntime")) score += 50;
            else if (nameLower.contains("runtimeelements")) score += 40;
            else if (nameLower.contains("runtime")) score += 20;

            if (!v.files.isEmpty()) {
                score += 15;
            }

            if (score > bestScore) {
                bestScore = score;
                best = v;
            }
        }

        return best;
    }

    // 5. COORDINATE PARSER & VERSION HELPERS

    private static Artifact parseCoordinate(String raw) {
        String coord = raw.trim();
        String[] parts = coord.split(":");
        if (parts.length == 3) {
            String defaultExt = (parts[0].startsWith("androidx.") || parts[0].startsWith("com.google.android.")) ? "aar" : "jar";
            return new DefaultArtifact(parts[0], parts[1], "", defaultExt, parts[2]);
        } else if (parts.length == 4) {
            return new DefaultArtifact(parts[0], parts[1], "", parts[2], parts[3]);
        }
        return new DefaultArtifact(coord);
    }

    private static File getDependencyDir(File cacheDir, String groupId, String artifactId, String version) {
        String groupPath = groupId.replace('.', '/');
        return new File(cacheDir, groupPath + "/" + artifactId + "/" + version);
    }

    private static String getGavKey(Artifact art) {
        return art.getGroupId() + ":" + art.getArtifactId() + ":" + art.getVersion();
    }

    private static boolean isExcludedScope(String scope) {
        return JavaScopes.TEST.equalsIgnoreCase(scope)
                || "system".equalsIgnoreCase(scope);
    }

    private static boolean isExcluded(String groupId, String artifactId, Set<ExcludeRule> excludes) {
        if (excludes == null || excludes.isEmpty()) return false;
        for (ExcludeRule rule : excludes) {
            if (rule.matches(groupId, artifactId)) return true;
        }
        return false;
    }

    private static boolean isKmpMetadataStubJar(File jar) {
        if (jar == null || !jar.isFile() || !jar.getName().endsWith(".jar")) {
            return false;
        }
        boolean hasKmpMetadata = false;
        boolean hasClasses = false;
        try (ZipFile zf = new ZipFile(jar)) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if ("META-INF/kotlin-project-structure-metadata.json".equals(name)) {
                    hasKmpMetadata = true;
                } else if (name.endsWith(".class")) {
                    hasClasses = true;
                    break;
                }
            }
        } catch (IOException ignored) {
            return false;
        }
        return hasKmpMetadata && !hasClasses;
    }

    private static int compareVersionsSafe(VersionScheme scheme, String v1, String v2) {
        if (v1 == null && v2 == null) return 0;
        if (v1 == null) return -1;
        if (v2 == null) return 1;
        if (v1.equals(v2)) return 0;
        try {
            return scheme.parseVersion(v1).compareTo(scheme.parseVersion(v2));
        } catch (Exception e) {
            return v1.compareToIgnoreCase(v2);
        }
    }

    // 6. PHASE 1: BUILD DEPENDENCY GRAPH (.module primary + Aether POM fallback)

    private static class QueueItem {
        final String groupId;
        final String artifactId;
        final String version;
        final String preferredExtension;
        final String parentGavKey;
        final String explicitModuleUrl;
        final Set<ExcludeRule> excludes;
        final int redirectDepth;

        QueueItem(String groupId,
                  String artifactId,
                  String version,
                  String preferredExtension,
                  String parentGavKey,
                  String explicitModuleUrl,
                  Set<ExcludeRule> excludes,
                  int redirectDepth) {
            this.groupId = groupId;
            this.artifactId = artifactId;
            this.version = version;
            this.preferredExtension = preferredExtension;
            this.parentGavKey = parentGavKey;
            this.explicitModuleUrl = explicitModuleUrl;
            this.excludes = excludes;
            this.redirectDepth = redirectDepth;
        }
    }

    private static void linkEdge(Map<String, PlannedNode> plannedNodes, String parentGavKey, String childGavKey) {
        if (parentGavKey == null || childGavKey == null || parentGavKey.equals(childGavKey)) return;
        PlannedNode parent = plannedNodes.get(parentGavKey);
        if (parent != null) {
            parent.childrenKeys.add(childGavKey);
        }
    }

    /**
     * Parses Maven POM <distributionManagement><relocation> to follow coordinate renames
     * generically without hardcoding groupId/artifactId mappings.
     */
    private static String[] parsePomRelocation(File cacheDir, String groupId, String artifactId, String version) {
        File depDir = getDependencyDir(cacheDir, groupId, artifactId, version);
        File pomFile = new File(depDir, artifactId + "-" + version + ".pom");
        if (!pomFile.isFile() || pomFile.length() == 0) {
            return null;
        }
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            DocumentBuilder db = dbf.newDocumentBuilder();
            Document doc = db.parse(pomFile);
            Element root = doc.getDocumentElement();
            if (root == null) return null;

            NodeList children = root.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                Node n = children.item(i);
                if (n.getNodeType() == Node.ELEMENT_NODE && "distributionManagement".equals(n.getNodeName())) {
                    NodeList dmChildren = n.getChildNodes();
                    for (int j = 0; j < dmChildren.getLength(); j++) {
                        Node dm = dmChildren.item(j);
                        if (dm.getNodeType() == Node.ELEMENT_NODE && "relocation".equals(dm.getNodeName())) {
                            String rGroup = groupId;
                            String rArtifact = artifactId;
                            String rVersion = version;
                            NodeList relChildren = dm.getChildNodes();
                            for (int k = 0; k < relChildren.getLength(); k++) {
                                Node r = relChildren.item(k);
                                if (r.getNodeType() != Node.ELEMENT_NODE) continue;
                                String text = r.getTextContent();
                                if (text == null) continue;
                                text = text.trim();
                                if (text.isEmpty()) continue;
                                if ("groupId".equals(r.getNodeName())) rGroup = text;
                                else if ("artifactId".equals(r.getNodeName())) rArtifact = text;
                                else if ("version".equals(r.getNodeName())) rVersion = text;
                            }
                            if (!rGroup.equals(groupId) || !rArtifact.equals(artifactId) || !rVersion.equals(version)) {
                                return new String[]{rGroup, rArtifact, rVersion};
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static void expandPomFallback(RepositorySystem system,
                                          RepositorySystemSession session,
                                          List<RemoteRepository> repos,
                                          File cacheDir,
                                          Map<String, String> redirectAliases,
                                          QueueItem item,
                                          Map<String, PlannedNode> plannedNodes,
                                          Deque<QueueItem> queue) {
        Artifact art = new DefaultArtifact(item.groupId, item.artifactId, "", item.preferredExtension, item.version);
        CollectRequest collectRequest = new CollectRequest();
        collectRequest.setRepositories(repos);
        collectRequest.setRoot(new Dependency(art, JavaScopes.COMPILE));

        CollectResult collectResult;
        try {
            collectResult = system.collectDependencies(session, collectRequest);
        } catch (DependencyCollectionException dce) {
            collectResult = dce.getResult();
        } catch (Exception e) {
            collectResult = null;
        }

        if (collectResult == null || collectResult.getRoot() == null) {
            String gavKey = item.groupId + ":" + item.artifactId + ":" + item.version;
            plannedNodes.putIfAbsent(gavKey, new PlannedNode(
                    item.groupId, item.artifactId, item.version, item.preferredExtension,
                    null, Collections.emptyList(), Collections.emptyList()
            ));
            linkEdge(plannedNodes, item.parentGavKey, gavKey);
            return;
        }

        // Check Maven <distributionManagement><relocation> generically
        if (item.redirectDepth < MAX_REDIRECT_DEPTH) {
            String[] relocated = parsePomRelocation(cacheDir, item.groupId, item.artifactId, item.version);
            if (relocated != null) {
                String origGav = item.groupId + ":" + item.artifactId + ":" + item.version;
                String targetGav = relocated[0] + ":" + relocated[1] + ":" + relocated[2];
                redirectAliases.put(origGav, targetGav);
                String relocExt = (relocated[0].startsWith("androidx.") || relocated[0].startsWith("com.google.android.")) ? "aar" : item.preferredExtension;
                queue.addFirst(new QueueItem(
                        relocated[0], relocated[1], relocated[2], relocExt,
                        item.parentGavKey, null, item.excludes, item.redirectDepth + 1
                ));
                return;
            }
        }

        DependencyNode root = collectResult.getRoot();
        String rootGav = item.groupId + ":" + item.artifactId + ":" + item.version;
        plannedNodes.putIfAbsent(rootGav, new PlannedNode(
                item.groupId, item.artifactId, item.version, item.preferredExtension,
                null, Collections.emptyList(), Collections.emptyList()
        ));
        linkEdge(plannedNodes, item.parentGavKey, rootGav);

        // Enqueue direct children so they can use .module metadata if they publish one!
        for (DependencyNode child : root.getChildren()) {
            Dependency dep = child.getDependency();
            if (dep == null || dep.getArtifact() == null) continue;
            if (isExcludedScope(dep.getScope())) continue;
            Artifact childArt = dep.getArtifact();
            if (isExcluded(childArt.getGroupId(), childArt.getArtifactId(), item.excludes)) continue;

            Set<ExcludeRule> childExcludes = new LinkedHashSet<>(item.excludes);
            if (dep.getExclusions() != null) {
                for (Exclusion ex : dep.getExclusions()) {
                    childExcludes.add(new ExcludeRule(ex.getGroupId(), ex.getArtifactId()));
                }
            }
            String childExt = (childArt.getExtension() != null && !childArt.getExtension().isEmpty())
                    ? childArt.getExtension()
                    : ((childArt.getGroupId().startsWith("androidx.") || childArt.getGroupId().startsWith("com.google.android.")) ? "aar" : "jar");
            queue.add(new QueueItem(
                    childArt.getGroupId(),
                    childArt.getArtifactId(),
                    childArt.getVersion(),
                    childExt,
                    rootGav,
                    null,
                    childExcludes,
                    0
            ));
        }
    }

    // 7. PHASE 2: BATCH ARTIFACT DOWNLOADING

    private static File downloadFromModuleFiles(HttpClient httpClient,
                                                File cacheDir,
                                                PlannedNode node) {
        if (node.moduleFiles == null || node.moduleFiles.isEmpty()) return null;

        // Prefer .aar over .jar when multiple files are listed
        List<ModuleFileEntry> ordered = new ArrayList<>(node.moduleFiles);
        ordered.sort((a, b) -> {
            boolean aAar = a.name.endsWith(".aar");
            boolean bAar = b.name.endsWith(".aar");
            return Boolean.compare(bAar, aAar);
        });

        File depDir = getDependencyDir(cacheDir, node.groupId, node.artifactId, node.version);
        for (ModuleFileEntry entry : ordered) {
            File localFile = new File(depDir, entry.name);
            if (localFile.isFile() && localFile.length() > 0 && !isKmpMetadataStubJar(localFile)) {
                return localFile;
            }
            String url = resolveRelativeUrl(node.moduleBaseUrl, entry.url);
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(30))
                        .GET()
                        .build();
                HttpResponse<byte[]> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() == 200 && resp.body() != null && resp.body().length > 0) {
                    atomicWriteBytes(localFile, resp.body());
                    if (!isKmpMetadataStubJar(localFile)) {
                        return localFile;
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static File resolveArtifactFallback(RepositorySystem system,
                                                RepositorySystemSession session,
                                                List<RemoteRepository> repos,
                                                Artifact art) {
        File resolvedFile = null;
        boolean preferAar = "aar".equalsIgnoreCase(art.getExtension())
                || art.getGroupId().startsWith("androidx.")
                || art.getGroupId().startsWith("com.google.android.");

        List<Artifact> candidates = new ArrayList<>();
        if (preferAar) {
            candidates.add(new DefaultArtifact(art.getGroupId(), art.getArtifactId(), art.getClassifier(), "aar", art.getVersion()));
        }
        candidates.add(art);
        if (!"jar".equalsIgnoreCase(art.getExtension())) {
            candidates.add(new DefaultArtifact(art.getGroupId(), art.getArtifactId(), art.getClassifier(), "jar", art.getVersion()));
        }
        if (!preferAar) {
            candidates.add(new DefaultArtifact(art.getGroupId(), art.getArtifactId(), art.getClassifier(), "aar", art.getVersion()));
        }

        for (Artifact cand : candidates) {
            try {
                ArtifactResult res = system.resolveArtifact(session, new ArtifactRequest(cand, repos, null));
                if (res.isResolved() && res.getArtifact().getFile() != null && res.getArtifact().getFile().exists()) {
                    resolvedFile = res.getArtifact().getFile();
                    break;
                }
            } catch (Exception ignored) {}
        }

        // KMP fallback: try -android AAR first, then -jvm JAR if we got a metadata stub or nothing
        if (resolvedFile == null || isKmpMetadataStubJar(resolvedFile)) {
            if (!art.getArtifactId().endsWith("-android")) {
                Artifact androidVariant = new DefaultArtifact(art.getGroupId(), art.getArtifactId() + "-android", art.getClassifier(), "aar", art.getVersion());
                try {
                    ArtifactResult res = system.resolveArtifact(session, new ArtifactRequest(androidVariant, repos, null));
                    if (res.isResolved() && res.getArtifact().getFile() != null && res.getArtifact().getFile().exists()) {
                        resolvedFile = res.getArtifact().getFile();
                    }
                } catch (Exception ignored) {}
            }
            if ((resolvedFile == null || isKmpMetadataStubJar(resolvedFile)) && !art.getArtifactId().endsWith("-jvm")) {
                Artifact jvmVariant = new DefaultArtifact(art.getGroupId(), art.getArtifactId() + "-jvm", art.getClassifier(), "jar", art.getVersion());
                try {
                    ArtifactResult res = system.resolveArtifact(session, new ArtifactRequest(jvmVariant, repos, null));
                    if (res.isResolved() && res.getArtifact().getFile() != null) {
                        File jvmFile = res.getArtifact().getFile();
                        if (jvmFile.exists() && !isKmpMetadataStubJar(jvmFile)) {
                            resolvedFile = jvmFile;
                        }
                    }
                } catch (Exception ignored) {}
            }
        }

        return resolvedFile;
    }

    private static Map<String, File> batchFetchArtifacts(HttpClient httpClient,
                                                         RepositorySystem system,
                                                         RepositorySystemSession session,
                                                         List<RemoteRepository> repos,
                                                         File cacheDir,
                                                         Collection<PlannedNode> winningNodes) {
        Map<String, File> fetched = new ConcurrentHashMap<>();
        List<PlannedNode> moduleDownloadTargets = new ArrayList<>();
        List<PlannedNode> aetherTargets = new ArrayList<>();

        for (PlannedNode node : winningNodes) {
            if (node.moduleFiles != null && !node.moduleFiles.isEmpty()) {
                moduleDownloadTargets.add(node);
            } else {
                aetherTargets.add(node);
            }
        }

        // 1. Download all .module-backed AAR/JAR files concurrently in a batch
        if (!moduleDownloadTargets.isEmpty()) {
            int threads = Math.min(DOWNLOAD_THREADS, moduleDownloadTargets.size());
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            List<Future<?>> futures = new ArrayList<>(moduleDownloadTargets.size());
            for (PlannedNode node : moduleDownloadTargets) {
                futures.add(pool.submit(() -> {
                    File f = downloadFromModuleFiles(httpClient, cacheDir, node);
                    if (f != null && f.exists()) {
                        fetched.put(node.getGavKey(), f);
                    } else {
                        synchronized (aetherTargets) {
                            aetherTargets.add(node);
                        }
                    }
                }));
            }
            for (Future<?> fut : futures) {
                try {
                    fut.get();
                } catch (Exception ignored) {}
            }
            pool.shutdown();
        }

        // 2. Batch-resolve all remaining POM/Aether-backed artifacts together via resolveArtifacts()
        if (!aetherTargets.isEmpty()) {
            List<ArtifactRequest> batchRequests = new ArrayList<>(aetherTargets.size());
            Map<String, PlannedNode> requestNodeMap = new LinkedHashMap<>();
            for (PlannedNode node : aetherTargets) {
                Artifact art = node.toArtifact();
                batchRequests.add(new ArtifactRequest(art, repos, null));
                requestNodeMap.put(node.getGavKey(), node);
            }

            Set<String> resolvedKeys = new HashSet<>();
            try {
                List<ArtifactResult> results = system.resolveArtifacts(session, batchRequests);
                for (ArtifactResult res : results) {
                    if (res.isResolved() && res.getArtifact() != null && res.getArtifact().getFile() != null) {
                        Artifact a = res.getArtifact();
                        String key = a.getGroupId() + ":" + a.getArtifactId() + ":" + a.getVersion();
                        File f = a.getFile();
                        if (f.exists() && !isKmpMetadataStubJar(f)) {
                            fetched.put(key, f);
                            resolvedKeys.add(key);
                        }
                    }
                }
            } catch (Exception ignored) {
                // Individual fallbacks below handle partial batch failures (e.g. .aar vs .jar mismatch)
            }

            for (Map.Entry<String, PlannedNode> entry : requestNodeMap.entrySet()) {
                if (resolvedKeys.contains(entry.getKey())) continue;
                File f = resolveArtifactFallback(system, session, repos, entry.getValue().toArtifact());
                if (f != null && f.exists()) {
                    fetched.put(entry.getKey(), f);
                }
            }
        }

        return fetched;
    }

    private static void collectPlannedClosure(String currentKey,
                                              Map<String, PlannedNode> plannedNodes,
                                              Map<String, GraphNode> resolvedNodeMap,
                                              Set<String> visited,
                                              List<GraphNode> outClosure) {
        if (!visited.add(currentKey)) return;
        GraphNode gn = resolvedNodeMap.get(currentKey);
        if (gn != null) {
            outClosure.add(gn);
        }
        PlannedNode pn = plannedNodes.get(currentKey);
        if (pn != null) {
            for (String childKey : pn.childrenKeys) {
                collectPlannedClosure(childKey, plannedNodes, resolvedNodeMap, visited, outClosure);
            }
        }
    }

    private static GraphNode toGraphNode(File cacheDir, PlannedNode node, File resolvedFile) {
        String relPath = cacheDir.toPath().relativize(resolvedFile.toPath()).toString().replace('\\', '/');
        String ext = resolvedFile.getName().endsWith(".aar") ? "aar" : "jar";
        String resolvedArtifactId = node.artifactId;
        String[] relParts = relPath.split("/");
        if (relParts.length >= 3) {
            resolvedArtifactId = relParts[relParts.length - 3];
        }
        return new GraphNode(node.groupId, resolvedArtifactId, node.version, ext, relPath, resolvedFile);
    }

    private static boolean shouldReplaceNode(VersionScheme scheme,
                                             String currentVer,
                                             String currentIdOrPath,
                                             String candidateVer,
                                             String candidateIdOrPath,
                                             boolean currentStrict,
                                             boolean candidateStrict) {
        if (candidateStrict && !currentStrict) return true;
        if (currentStrict && !candidateStrict) return false;
        int cmp = compareVersionsSafe(scheme, candidateVer, currentVer);
        if (cmp > 0) return true;
        if (cmp == 0) {
            return platformPreferenceScore(candidateIdOrPath) > platformPreferenceScore(currentIdOrPath);
        }
        return false;
    }

    private static Set<String> readClassNamesFromJarStream(InputStream in) throws IOException {
        Set<String> classes = new HashSet<>();
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(in))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if (name.endsWith(".class") && !"module-info.class".equals(name)) {
                    classes.add(name);
                }
                zis.closeEntry();
            }
        }
        return classes;
    }

    private static Set<String> readClassNames(File artifactFile) {
        if (artifactFile == null || !artifactFile.isFile()) return null;
        String name = artifactFile.getName();
        try {
            if (name.endsWith(".jar")) {
                Set<String> classes = new HashSet<>();
                try (ZipFile zf = new ZipFile(artifactFile)) {
                    Enumeration<? extends ZipEntry> entries = zf.entries();
                    while (entries.hasMoreElements()) {
                        String entryName = entries.nextElement().getName();
                        if (entryName.endsWith(".class") && !"module-info.class".equals(entryName)) {
                            classes.add(entryName);
                        }
                    }
                }
                return classes;
            } else if (name.endsWith(".aar")) {
                // Fast path: reuse already-extracted classes.jar if present
                File extractedJar = new File(artifactFile.getParentFile(), "extracted_aar/classes.jar");
                if (extractedJar.isFile() && extractedJar.length() > 0) {
                    return readClassNames(extractedJar);
                }
                try (ZipFile zf = new ZipFile(artifactFile)) {
                    ZipEntry classesEntry = zf.getEntry("classes.jar");
                    if (classesEntry == null) {
                        return Collections.emptySet();
                    }
                    try (InputStream is = zf.getInputStream(classesEntry)) {
                        return readClassNamesFromJarStream(is);
                    }
                }
            }
        } catch (IOException ignored) {}
        return null;
    }

    private static boolean isIgnoredDuplicateClassEntry(String entryName) {
        if (!entryName.endsWith(".class")) return true;
        if ("module-info.class".equals(entryName) || entryName.startsWith("META-INF/")) return true;
        int slash = entryName.lastIndexOf('/');
        String simple = slash >= 0 ? entryName.substring(slash + 1) : entryName;
        // Android generates R.class / R$*.class / BuildConfig.class per package
        if ("R.class".equals(simple) || simple.startsWith("R$")) return true;
        return false;
    }

    /**
     * Generic, non-hardcoded duplicate-class resolver across all winning artifacts.
     * Indexes .class entries once in O(total_classes) time and resolves any pair of
     * distinct GA coordinates that share bytecode (renames, folded -ktx modules,
     * split-to-merged artifacts, shaded duplicates):
     *   1. If one artifact's classes are a strict subset of the other, keep the superset.
     *   2. Otherwise, keep the higher version (GenericVersionScheme).
     *   3. On tie, prefer more .class entries, then platformPreferenceScore (-android > -jvm > base).
     */
    private static Set<String> findOverlappingDuplicateKeys(VersionScheme scheme,
                                                            File cacheDir,
                                                            Map<String, GraphNode> mediatedNodes) {
        Map<String, Set<String>> classMapByGa = new LinkedHashMap<>();
        Map<String, List<String>> classToGas = new HashMap<>();

        for (Map.Entry<String, GraphNode> entry : mediatedNodes.entrySet()) {
            String gaKey = entry.getKey();
            GraphNode node = entry.getValue();
            File f = (node.file != null && node.file.exists()) ? node.file : new File(cacheDir, node.relativePath);
            Set<String> rawClasses = readClassNames(f);
            if (rawClasses == null || rawClasses.isEmpty()) continue;

            Set<String> classes = new HashSet<>(rawClasses.size());
            for (String cls : rawClasses) {
                if (!isIgnoredDuplicateClassEntry(cls)) {
                    classes.add(cls);
                }
            }
            if (classes.isEmpty()) continue;

            classMapByGa.put(gaKey, classes);
            for (String cls : classes) {
                classToGas.computeIfAbsent(cls, k -> new ArrayList<>(2)).add(gaKey);
            }
        }

        // Collect unique overlapping GA pairs
        Set<String> pairs = new LinkedHashSet<>();
        for (List<String> owners : classToGas.values()) {
            if (owners.size() < 2) continue;
            for (int i = 0; i < owners.size(); i++) {
                for (int j = i + 1; j < owners.size(); j++) {
                    String a = owners.get(i);
                    String b = owners.get(j);
                    if (a.compareTo(b) < 0) {
                        pairs.add(a + "\0" + b);
                    } else if (a.compareTo(b) > 0) {
                        pairs.add(b + "\0" + a);
                    }
                }
            }
        }

        Set<String> dropped = new HashSet<>();
        for (String pair : pairs) {
            int sep = pair.indexOf('\0');
            String gaA = pair.substring(0, sep);
            String gaB = pair.substring(sep + 1);
            if (dropped.contains(gaA) || dropped.contains(gaB)) continue;

            Set<String> classesA = classMapByGa.get(gaA);
            Set<String> classesB = classMapByGa.get(gaB);
            if (classesA == null || classesB == null) continue;

            boolean aSubsetOfB = classesB.containsAll(classesA);
            boolean bSubsetOfA = classesA.containsAll(classesB);
            if (aSubsetOfB && !bSubsetOfA) {
                dropped.add(gaA);
                continue;
            }
            if (bSubsetOfA && !aSubsetOfB) {
                dropped.add(gaB);
                continue;
            }

            GraphNode nodeA = mediatedNodes.get(gaA);
            GraphNode nodeB = mediatedNodes.get(gaB);
            int cmp = compareVersionsSafe(scheme, nodeA.version, nodeB.version);
            if (cmp > 0) {
                dropped.add(gaB);
            } else if (cmp < 0) {
                dropped.add(gaA);
            } else if (classesA.size() != classesB.size()) {
                dropped.add(classesA.size() > classesB.size() ? gaB : gaA);
            } else {
                int pA = platformPreferenceScore(nodeA.relativePath);
                int pB = platformPreferenceScore(nodeB.relativePath);
                if (pA != pB) {
                    dropped.add(pA > pB ? gaB : gaA);
                } else {
                    dropped.add(gaB);
                }
            }
        }
        return dropped;
    }

    // 8. PIPELINE EXECUTION

    @Override
    public boolean execute(String[] args, PrintStream out, PrintStream err) throws Exception {
        if (args.length < 1) {
            out.println("[ERROR]|No coordinates supplied");
            return false;
        }

        File cacheDir = getLocalCacheDir();
        VersionScheme versionScheme = new GenericVersionScheme();

        RemoteRepository google = new RemoteRepository.Builder("google", "default", "https://dl.google.com/dl/android/maven2/").build();
        RemoteRepository central = new RemoteRepository.Builder("central", "default", "https://repo1.maven.org/maven2/").build();
        List<RemoteRepository> repos = Arrays.asList(google, central);

        List<GraphNode> allProjectNodes = new ArrayList<>();
        List<Artifact> uncachedRoots = new ArrayList<>();

        // Step 1: Check global cache for each root coordinate
        for (String rawCoord : args) {
            if (rawCoord == null || rawCoord.trim().isEmpty()) continue;
            Artifact rootArtifact = parseCoordinate(rawCoord);
            File depDir = getDependencyDir(cacheDir, rootArtifact.getGroupId(), rootArtifact.getArtifactId(), rootArtifact.getVersion());
            File rootGraphFile = new File(depDir, "graph.bin");

            List<GraphNode> cachedGraph = readDependencyGraph(rootGraphFile, cacheDir);
            if (cachedGraph != null && !cachedGraph.isEmpty()) {
                allProjectNodes.addAll(cachedGraph);
            } else {
                uncachedRoots.add(rootArtifact);
            }
        }

        // Step 2: Two-Phase Resolution for uncached roots
        //   Phase A: Build full dependency graph (.module primary, POM/Aether fallback)
        //   Phase B: Mediate versions & capabilities, then batch-fetch all winning AAR/JAR artifacts together
        if (!uncachedRoots.isEmpty()) {
            RepositorySystem system = Booter.newRepositorySystem();
            RepositorySystemSession session = Booter.newRepositorySystemSession(system, cacheDir);
            HttpClient httpClient = createHttpClient();
            Map<String, Optional<ModuleMetadata>> moduleCache = new HashMap<>();

            Map<String, PlannedNode> plannedNodes = new LinkedHashMap<>();
            Map<String, String> redirectAliases = new LinkedHashMap<>();
            Map<String, String> constraintVersions = new LinkedHashMap<>();
            Set<String> strictConstraintKeys = new HashSet<>();
            Set<String> visitedGavs = new HashSet<>();
            Deque<QueueItem> queue = new ArrayDeque<>();

            for (Artifact rootArt : uncachedRoots) {
                queue.add(new QueueItem(
                        rootArt.getGroupId(),
                        rootArt.getArtifactId(),
                        rootArt.getVersion(),
                        rootArt.getExtension(),
                        null,
                        null,
                        Collections.emptySet(),
                        0
                ));
            }

            // Track highest seen version per GA so newly discovered dependencyConstraints
            // upgrade already-visited modules (e.g. activity-ktx 1.8.1 -> 1.13.1,
            // lifecycle-runtime-ktx 2.6.1 -> 2.10.0, savedstate-ktx 1.2.1 -> 1.4.0).
            Map<String, String> seenModuleVersions = new LinkedHashMap<>();
            Map<String, QueueItem> seenModuleItems = new LinkedHashMap<>();
            Set<String> appliedConstraintUpgrades = new HashSet<>();

            // Phase A: Graph expansion (NO binary AAR/JAR downloads yet)
            while (!queue.isEmpty()) {
                QueueItem item = queue.poll();
                String gavKey = item.groupId + ":" + item.artifactId + ":" + item.version;
                String gaKey = item.groupId + ":" + stripKmpSuffix(item.artifactId);

                // Apply any previously discovered strict constraint for this GA
                String effectiveVersion = item.version;
                if (constraintVersions.containsKey(gaKey)) {
                    String constrained = constraintVersions.get(gaKey);
                    boolean isStrict = strictConstraintKeys.contains(gaKey);
                    if (isStrict || compareVersionsSafe(versionScheme, constrained, effectiveVersion) > 0) {
                        effectiveVersion = constrained;
                        gavKey = item.groupId + ":" + item.artifactId + ":" + effectiveVersion;
                    }
                }

                if (visitedGavs.contains(gavKey)) {
                    String target = redirectAliases.getOrDefault(gavKey, gavKey);
                    linkEdge(plannedNodes, item.parentGavKey, target);
                    continue;
                }
                visitedGavs.add(gavKey);
                seenModuleVersions.putIfAbsent(gaKey, effectiveVersion);
                seenModuleItems.putIfAbsent(gaKey, new QueueItem(
                        item.groupId, item.artifactId, effectiveVersion, item.preferredExtension,
                        item.parentGavKey, null, item.excludes, 0
                ));
                String prevSeenVer = seenModuleVersions.get(gaKey);
                if (compareVersionsSafe(versionScheme, effectiveVersion, prevSeenVer) > 0) {
                    seenModuleVersions.put(gaKey, effectiveVersion);
                }

                ModuleMetadata metadata = fetchModuleMetadata(
                        httpClient, cacheDir, repos, moduleCache,
                        item.groupId, item.artifactId, effectiveVersion, item.explicitModuleUrl
                );

                if (metadata != null) {
                    ModuleVariant selected = selectRuntimeVariant(metadata);
                    if (selected != null) {
                        // Handle Gradle `available-at` redirect to platform-specific module
                        if (selected.availableAt != null && item.redirectDepth < MAX_REDIRECT_DEPTH) {
                            String targetGav = selected.availableAt.group + ":" + selected.availableAt.module + ":" + selected.availableAt.version;
                            redirectAliases.put(gavKey, targetGav);
                            String resolvedTargetUrl = resolveRelativeUrl(metadata.baseUrl, selected.availableAt.url);

                            // Carry forward constraints declared on redirecting umbrella variant
                            // and re-enqueue any already-seen module that is now constrained higher.
                            for (ModuleDependency c : selected.constraints) {
                                if (c.version == null || c.version.isEmpty()) continue;
                                String cGa = c.group + ":" + stripKmpSuffix(c.module);
                                String existing = constraintVersions.get(cGa);
                                boolean updated = false;
                                if (existing == null || c.strict || compareVersionsSafe(versionScheme, c.version, existing) > 0) {
                                    constraintVersions.put(cGa, c.version);
                                    if (c.strict) strictConstraintKeys.add(cGa);
                                    updated = true;
                                }
                                if (updated && seenModuleItems.containsKey(cGa)) {
                                    String upgradeKey = c.group + ":" + c.module + ":" + c.version;
                                    if (!visitedGavs.contains(upgradeKey) && appliedConstraintUpgrades.add(upgradeKey)) {
                                        QueueItem prev = seenModuleItems.get(cGa);
                                        if (c.strict || compareVersionsSafe(versionScheme, c.version, seenModuleVersions.get(cGa)) > 0) {
                                            String cExt = (c.group.startsWith("androidx.") || c.group.startsWith("com.google.android.")) ? "aar" : prev.preferredExtension;
                                            queue.add(new QueueItem(
                                                    c.group, c.module, c.version, cExt,
                                                    prev.parentGavKey, null, prev.excludes, 0
                                            ));
                                        }
                                    }
                                }
                            }

                            queue.addFirst(new QueueItem(
                                    selected.availableAt.group,
                                    selected.availableAt.module,
                                    selected.availableAt.version,
                                    item.preferredExtension,
                                    item.parentGavKey,
                                    resolvedTargetUrl,
                                    item.excludes,
                                    item.redirectDepth + 1
                            ));
                            continue;
                        }

                        // Determine preferred extension from variant files
                        String ext = item.preferredExtension;
                        for (ModuleFileEntry fe : selected.files) {
                            if (fe.name.endsWith(".aar")) {
                                ext = "aar";
                                break;
                            } else if (fe.name.endsWith(".jar")) {
                                ext = "jar";
                            }
                        }

                        PlannedNode pNode = new PlannedNode(
                                item.groupId,
                                item.artifactId,
                                effectiveVersion,
                                ext,
                                metadata.baseUrl,
                                selected.files,
                                selected.capabilities
                        );
                        plannedNodes.put(gavKey, pNode);
                        linkEdge(plannedNodes, item.parentGavKey, gavKey);

                        // Record dependencyConstraints and upgrade already-seen modules in the graph
                        for (ModuleDependency c : selected.constraints) {
                            if (c.version == null || c.version.isEmpty()) continue;
                            String cGa = c.group + ":" + stripKmpSuffix(c.module);
                            String existing = constraintVersions.get(cGa);
                            boolean updated = false;
                            if (existing == null || c.strict || compareVersionsSafe(versionScheme, c.version, existing) > 0) {
                                constraintVersions.put(cGa, c.version);
                                if (c.strict) strictConstraintKeys.add(cGa);
                                updated = true;
                            }
                            if (updated && seenModuleItems.containsKey(cGa)) {
                                String upgradeKey = c.group + ":" + c.module + ":" + c.version;
                                if (!visitedGavs.contains(upgradeKey) && appliedConstraintUpgrades.add(upgradeKey)) {
                                    QueueItem prev = seenModuleItems.get(cGa);
                                    if (c.strict || compareVersionsSafe(versionScheme, c.version, seenModuleVersions.get(cGa)) > 0) {
                                        String cExt = (c.group.startsWith("androidx.") || c.group.startsWith("com.google.android.")) ? "aar" : prev.preferredExtension;
                                        queue.add(new QueueItem(
                                                c.group, c.module, c.version, cExt,
                                                prev.parentGavKey, null, prev.excludes, 0
                                        ));
                                    }
                                }
                            }
                        }

                        // Enqueue variant dependencies
                        for (ModuleDependency dep : selected.dependencies) {
                            if (dep.version == null || dep.version.isEmpty()) {
                                String dGa = dep.group + ":" + stripKmpSuffix(dep.module);
                                String constrained = constraintVersions.get(dGa);
                                if (constrained == null) continue;
                                dep = new ModuleDependency(dep.group, dep.module, constrained, strictConstraintKeys.contains(dGa), dep.excludes);
                            }
                            if (isExcluded(dep.group, dep.module, item.excludes)) continue;

                            Set<ExcludeRule> combinedExcludes = new LinkedHashSet<>(item.excludes);
                            combinedExcludes.addAll(dep.excludes);

                            String dExt = (dep.group.startsWith("androidx.") || dep.group.startsWith("com.google.android.")) ? "aar" : "jar";
                            queue.add(new QueueItem(
                                    dep.group,
                                    dep.module,
                                    dep.version,
                                    dExt,
                                    gavKey,
                                    null,
                                    combinedExcludes,
                                    0
                            ));
                        }
                        continue;
                    }
                }

                // Fallback: Maven POM parsing via Aether
                QueueItem pomItem = effectiveVersion.equals(item.version)
                        ? item
                        : new QueueItem(item.groupId, item.artifactId, effectiveVersion, item.preferredExtension,
                        item.parentGavKey, null, item.excludes, item.redirectDepth);
                expandPomFallback(system, session, repos, cacheDir, redirectAliases, pomItem, plannedNodes, queue);
            }

            // Mediate winning PlannedNodes by GA key before downloading anything
            Map<String, PlannedNode> winningByGa = new LinkedHashMap<>();
            for (PlannedNode node : plannedNodes.values()) {
                String gaKey = node.getGaKey();
                PlannedNode current = winningByGa.get(gaKey);
                if (current == null || shouldReplaceNode(
                        versionScheme,
                        current.version, current.artifactId,
                        node.version, node.artifactId,
                        strictConstraintKeys.contains(gaKey) && current.version.equals(constraintVersions.get(gaKey)),
                        strictConstraintKeys.contains(gaKey) && node.version.equals(constraintVersions.get(gaKey)))) {
                    winningByGa.put(gaKey, node);
                }
            }

            // Capability conflict resolution before downloading (e.g. savedstate-ktx-1.2.1 vs savedstate-android-1.4.0)
            Map<String, String> capabilityWinnerGa = new LinkedHashMap<>();
            Map<String, PlannedNode> capabilityWinnerNode = new LinkedHashMap<>();
            Set<String> droppedGaKeys = new HashSet<>();

            for (Map.Entry<String, PlannedNode> entry : winningByGa.entrySet()) {
                String gaKey = entry.getKey();
                PlannedNode node = entry.getValue();
                List<CapabilityRef> effectiveCaps = new ArrayList<>();
                effectiveCaps.add(new CapabilityRef(node.groupId, stripKmpSuffix(node.artifactId), node.version));
                if (node.capabilities != null) {
                    effectiveCaps.addAll(node.capabilities);
                }

                for (CapabilityRef cap : effectiveCaps) {
                    String capKey = cap.key();
                    String existingGa = capabilityWinnerGa.get(capKey);
                    PlannedNode existingNode = capabilityWinnerNode.get(capKey);
                    if (existingNode == null) {
                        capabilityWinnerGa.put(capKey, gaKey);
                        capabilityWinnerNode.put(capKey, node);
                    } else if (!existingGa.equals(gaKey)) {
                        String capVer = (cap.version != null && !cap.version.isEmpty()) ? cap.version : node.version;
                        int cmp = compareVersionsSafe(versionScheme, capVer, existingNode.version);
                        boolean nodeWins = cmp > 0
                                || (cmp == 0 && platformPreferenceScore(node.artifactId) > platformPreferenceScore(existingNode.artifactId))
                                || (cmp == 0 && existingGa.endsWith("-ktx") && !gaKey.endsWith("-ktx"));
                        if (nodeWins) {
                            droppedGaKeys.add(existingGa);
                            capabilityWinnerGa.put(capKey, gaKey);
                            capabilityWinnerNode.put(capKey, node);
                        } else {
                            droppedGaKeys.add(gaKey);
                        }
                    }
                }
            }
            for (String dropped : droppedGaKeys) {
                winningByGa.remove(dropped);
            }

            // Phase B: Batch-fetch ALL winning AAR/JAR artifacts together
            Map<String, File> fetchedFiles = batchFetchArtifacts(
                    httpClient, system, session, repos, cacheDir, winningByGa.values()
            );

            Map<String, GraphNode> resolvedNodeMap = new LinkedHashMap<>();
            for (PlannedNode node : winningByGa.values()) {
                File f = fetchedFiles.get(node.getGavKey());
                if (f != null && f.exists()) {
                    GraphNode gn = toGraphNode(cacheDir, node, f);
                    resolvedNodeMap.put(node.getGavKey(), gn);
                }
            }

            // Drop folded -ktx artifacts whose classes are empty or fully subsumed by their base artifact
            Map<String, GraphNode> tempByGa = new LinkedHashMap<>();
            for (GraphNode gn : resolvedNodeMap.values()) {
                tempByGa.put(gn.getGaKey(), gn);
            }
            Set<String> subsumedKtxGa = findOverlappingDuplicateKeys(versionScheme, cacheDir, tempByGa);
            if (!subsumedKtxGa.isEmpty()) {
                resolvedNodeMap.entrySet().removeIf(e -> subsumedKtxGa.contains(e.getValue().getGaKey()));
            }

            // Write graph.bin for every winning node in the resolved closure
            for (PlannedNode node : winningByGa.values()) {
                List<GraphNode> subClosure = new ArrayList<>();
                collectPlannedClosure(node.getGavKey(), plannedNodes, resolvedNodeMap, new HashSet<>(), subClosure);
                if (!subClosure.isEmpty()) {
                    File nodeGraphFile = new File(getDependencyDir(cacheDir, node.groupId, node.artifactId, node.version), "graph.bin");
                    writeDependencyGraph(nodeGraphFile, subClosure);
                }
            }

            // Add root closures and persist root graph.bin files
            for (Artifact rootArt : uncachedRoots) {
                String rootGav = getGavKey(rootArt);
                String effectiveRoot = redirectAliases.getOrDefault(rootGav, rootGav);
                File rootGraphFile = new File(getDependencyDir(cacheDir, rootArt.getGroupId(), rootArt.getArtifactId(), rootArt.getVersion()), "graph.bin");

                List<GraphNode> rootClosure = new ArrayList<>();
                collectPlannedClosure(effectiveRoot, plannedNodes, resolvedNodeMap, new HashSet<>(), rootClosure);
                if (rootClosure.isEmpty() && !resolvedNodeMap.isEmpty()) {
                    rootClosure.addAll(resolvedNodeMap.values());
                }
                if (!rootClosure.isEmpty()) {
                    writeDependencyGraph(rootGraphFile, rootClosure);
                    allProjectNodes.addAll(rootClosure);
                }
            }
        }

        if (allProjectNodes.isEmpty()) {
            out.println("MKAPK_RESOLVED");
            return true;
        }

        // Step 3: Final version mediation across cached + newly resolved project closures
        Map<String, GraphNode> mediatedNodes = new LinkedHashMap<>();
        for (GraphNode node : allProjectNodes) {
            String gaKey = node.getGaKey();
            GraphNode currentBest = mediatedNodes.get(gaKey);
            if (currentBest == null || shouldReplaceNode(
                    versionScheme,
                    currentBest.version, currentBest.relativePath,
                    node.version, node.relativePath,
                    false, false)) {
                mediatedNodes.put(gaKey, node);
            }
        }

        Set<String> duplicateGaFinal = findOverlappingDuplicateKeys(versionScheme, cacheDir, mediatedNodes);
        for (String droppedGa : duplicateGaFinal) {
            mediatedNodes.remove(droppedGa);
        }
        Set<String> emittedPaths = new LinkedHashSet<>();

        // Step 4: Emit IPC output
        StringBuilder sb = new StringBuilder("MKAPK_RESOLVED");
        for (Map.Entry<String, GraphNode> entry : mediatedNodes.entrySet()) {
            GraphNode node = entry.getValue();
            File f = (node.file != null && node.file.exists()) ? node.file : new File(cacheDir, node.relativePath);
            if (!f.exists()) continue;

            String absPath = f.getAbsolutePath();
            if (!emittedPaths.add(absPath)) continue;

            sb.append("|").append(absPath);
            if (dynamicClassPathUrls != null) {
                try {
                    dynamicClassPathUrls.add(f.toURI().toURL());
                } catch (Exception ignored) {}
            }
        }

        out.println(sb.toString());
        return true;
    }
}
