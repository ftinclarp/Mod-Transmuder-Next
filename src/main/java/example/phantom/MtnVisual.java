package example.phantom;

import net.fabricmc.fabric.api.resource.ModResourcePack;
import net.fabricmc.fabric.api.resource.ResourceManagerHelper;
import net.fabricmc.fabric.api.resource.ResourcePackActivationType;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.minecraft.client.MinecraftClient;
import net.minecraft.resource.DirectoryResourcePack;
import net.minecraft.resource.ResourcePackInfo;
import net.minecraft.resource.ResourcePackManager;
import net.minecraft.resource.ResourcePackProfile;
import net.minecraft.resource.ResourcePackProvider;
import net.minecraft.resource.ResourcePackSource;
import net.minecraft.resource.ResourceType;
import net.minecraft.text.Text;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * MTN-VISUAL-001: bridge 1.7.10 localization + textures/models into 1.21.1.
 *
 * <ul>
 *   <li><b>Lang</b>: parses every runtime mod jar's {@code assets/<modid>/lang/en_US.lang}
 *       (and {@code en_us.lang}) into {@link #LANG}; items/blocks/containers resolve their display
 *       names from those keys (with StatCollector as a secondary hint during capture).</li>
 *   <li><b>Assets</b>: extracts {@code assets/<nn>/textures/**} of every runtime mod jar and
 *       generates 1.21.1 item/block models + blockstates into
 *       {@code <configDir>/mtn/1.7.10/generated-resources/}, idempotent via a mod-set hash marker.</li>
 *   <li><b>Runtime pack</b>: {@link #installPack} registers the directory as an always-enabled
 *       client resource pack (no manual enabling).</li>
 * </ul>
 * Host-side only; runs against the phantom classloader only via the callbacks in PhantomBridge.
 */
public final class MtnVisual {
    private static final Logger LOG = LoggerFactory.getLogger("phantom-visual");

    /** All parsed en_US/en_us lang key->value pairs across all runtime mod jars. */
    public static final Map<String, String> LANG = new HashMap<>();
    /** Bridged item/block display names, keyed "<modid>:<shortName>" (Text.literal source). */
    public static final Map<String, String> RESOLVED_NAMES = new HashMap<>();
    /** Proxy-container inventory titles, keyed by 1.7.10 TE registry id (e.g. "IronChest.IRON"). */
    public static final Map<String, String> CONTAINER_TITLES = new HashMap<>();
    /** Bridged item/block icon base names, keyed "<modid>:<shortName>" (texture path, no ext/dir). */
    public static final Map<String, String> ICONS = new HashMap<>();

    public static boolean breakLang = false;
    public static boolean breakAssets = false;
    public static boolean packInstalled = false;
    private static boolean generatedThisRun = false;

    private MtnVisual() { }

    /** <configDir>/mtn/1.7.10/generated-resources — the runtime resource pack root. */
    public static Path generatedResourcesDir() {
        return example.phantom.payload.MtnPayload.extractDir().resolve("generated-resources");
    }

    /** The always-enabled runtime resource pack id (namespaced; unrelated to asset namespaces). */
    public static net.minecraft.util.Identifier packId() {
        return net.minecraft.util.Identifier.of("mtnexample", "generated");
    }

    /** The always-enabled runtime resource pack name (profile id). */
    public static String packName() {
        return packId().toString();
    }

    public static String humanize(String raw) {
        if (raw == null || raw.isEmpty()) return raw;
        String s = raw;
        if (s.contains(".")) s = s.substring(s.lastIndexOf('.') + 1);
        if (s.contains("\"")) s = s.replace("\"", "");
        s = s.replace('_', ' ').replace(':', ' ');
        // split camelCase + digits -> words
        StringBuilder out = new StringBuilder();
        char prev = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isUpperCase(c) && i > 0 && (Character.isLowerCase(prev) || Character.isDigit(prev))) {
                out.append(' ');
            }
            out.append(c);
            prev = c;
        }
        String r = out.toString().replaceAll("\\s+", " ").trim();
        if (r.isEmpty()) return raw;
        return Character.toUpperCase(r.charAt(0)) + r.substring(1);
    }

    /** RED hook (breakLang): every resolution returns the raw key prefixed so the localized checks FAIL. */
    public static String resolve(String key) {
        if (breakLang) return "<break-lang>" + key;
        String v = LANG.get(key);
        if (v != null && !v.isEmpty()) return v;
        return humanize(key);
    }

    // ---------------------------------------------------------------- lang

    /** Parse en_US.lang / en_us.lang from every runtime mod jar into {@link #LANG}. */
    public static void parseAllLangs(List<File> modJars) {
        if (breakLang) {
            LOG.warn("phantom.visual: LANG parse SKIPPED (-Dphantom.breakLang=true) -> names fall back to raw/humanized (RED proof)");
            return;
        }
        int files = 0, parsed = 0;
        for (File jar : modJars) {
            int[] f = parseLangJar(jar);
            files += f[0];
            parsed += f[1];
        }
        LOG.info("phantom.visual: parsed " + files + " lang file(s), " + parsed + " key(s) "
                + "(breakLang=" + breakLang + ")");
    }

    /** Returns {langFiles, keysParsed}. Recognises en_US.lang and en_us.lang (first wins). */
    private static int[] parseLangJar(File jar) {
        String[] recognised = { "en_US.lang", "en_us.lang" };
        int[] out = { 0, 0 };
        try (JarFile jf = new JarFile(jar)) {
            Set<String> seenMod = new HashSet<>();
            Enumeration<JarEntry> en = jf.entries();
            while (en.hasMoreElements()) {
                JarEntry e = en.nextElement();
                String n = e.getName();
                if (e.isDirectory() || !n.startsWith("assets/")) continue;
                boolean isLang = false;
                for (String r : recognised) if (n.endsWith("/" + r)) { isLang = true; break; }
                if (!isLang) continue;
                String mod = n.substring("assets/".length());
                int slash = mod.indexOf('/');
                if (slash > 0) mod = mod.substring(0, slash);
                String k = mod + "/" + n.substring(n.lastIndexOf('/') + 1);
                if (!seenMod.add(k)) continue;
                int cnt = 0;
                try (InputStream in = jf.getInputStream(e)) {
                    String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    for (String line : text.split("\n")) {
                        line = line.trim();
                        if (line.isEmpty() || line.startsWith("#")) continue;
                        int eq = line.indexOf('=');
                        if (eq <= 0) continue;
                        String key = line.substring(0, eq).trim();
                        String val = line.substring(eq + 1).trim();
                        if (key.isEmpty()) continue;
                        LANG.putIfAbsent(key, val);
                        cnt++;
                    }
                }
                out[0]++;
                out[1] += cnt;
            }
        } catch (Throwable t) {
            LOG.warn("phantom.visual: parseLangJar(" + jar.getName() + ") failed: " + t);
        }
        return out;
    }

    // ---------------------------------------------------------------- assets + models

    /** Idempotent generation of the runtime resource pack for the given mod jars + bridged facts. */
    public static void extractAndGenerate(List<File> modJars, List<Object[]> facts) {
        Path root = generatedResourcesDir();
        Path marker = root.resolve(".mtn-generated");
        String signature = modSignature(modJars, facts);
        if (!breakAssets && Files.isDirectory(root) && Files.isRegularFile(marker)) {
            try {
                String prev = new String(Files.readAllBytes(marker), StandardCharsets.UTF_8);
                if (signature.equals(prev)) {
                    LOG.info("phantom.visual: generated-resources up to date (marker hash matches; idempotent) -> " + root);
                    return;
                }
            } catch (Throwable t) { /* fall through to regenerate */ }
        }
        LOG.info("phantom.visual: generating runtime resource pack at " + root
                + (breakAssets ? " (BREAK: -Dphantom.breakAssets=true -> assets/models SKIPPED)" : ""));
        try {
            if (Files.isDirectory(root)) {
                try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
                    walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                        try { Files.delete(p); } catch (Throwable ignored) { }
                    });
                }
            }
            Files.createDirectories(root);
            // pack.mcmeta: 1.21.1 (pack_format 34) client_resources pack
            Files.write(root.resolve("pack.mcmeta"), (
                    "{\"pack\":{\"pack_format\":34,\"supported_formats\":[34,34],"
                            + "\"client_resources\":true,"
                            + "\"description\":\"MTN bridged 1.7.10 client_resources\"}}")
                    .getBytes(StandardCharsets.UTF_8));
            if (breakAssets) {
                LOG.warn("phantom.visual: breakAssets -> no textures/models copied; pack empty (RED proof B)");
            } else {
                int tex = 0;
                for (File jar : modJars) tex += extractTexturesFromJar(jar, root);
                generateModels(root, facts);
                LOG.info("phantom.visual: extracted " + tex + " texture(s) + models into " + root);
            }
            if (breakAssets) {
                // RED proof: never leave a valid marker for a deliberately broken (empty) pack.
                Files.deleteIfExists(marker);
            } else {
                Files.write(marker, signature.getBytes(StandardCharsets.UTF_8));
            }
            generatedThisRun = true;
        } catch (Throwable t) {
            LOG.error("phantom.visual: generation FAILED: " + t, t);
        }
    }

    private static String modSignature(List<File> modJars, List<Object[]> facts) {
        StringBuilder sb = new StringBuilder();
        for (File j : modJars) {
            sb.append(j.getName()).append(':').append(j.length()).append(':').append(j.lastModified()).append(';');
        }
        sb.append("pack=v4-model-textures;");
        sb.append("facts=").append(facts.size());
        sb.append("|lang=").append(LANG.size());
        for (String k : new java.util.TreeSet<>(RESOLVED_NAMES.keySet())) sb.append(k).append("=").append(RESOLVED_NAMES.get(k)).append(';');
        for (String k : new java.util.TreeSet<>(CONTAINER_TITLES.keySet())) sb.append(k).append("=").append(CONTAINER_TITLES.get(k)).append(';');
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder h = new StringBuilder();
            for (byte b : d) h.append(String.format("%02x", b));
            return h.toString();
        } catch (Throwable t) {
            return String.valueOf(sb.toString().hashCode());
        }
    }

    /** Copy a mod jar's {@code assets/<ns>/textures/**} into the pack with 1.21.1 paths and LOWERCASE
     *  filenames (vanilla resource packs reject uppercase paths). {@code items}->{@code item},
     *  {@code blocks}->{@code block}; other dirs preserved. Our own models reference the lowercase names. */
    private static int extractTexturesFromJar(File jar, Path root) {
        int copied = 0;
        try (JarFile jf = new JarFile(jar)) {
            Enumeration<JarEntry> en = jf.entries();
            while (en.hasMoreElements()) {
                JarEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String n = e.getName();
                int iTex = n.indexOf("/textures/");
                if (!n.startsWith("assets/") || iTex < 0) continue;
                String rel = iTex + "/textures/".length() > 0 ? n.substring(iTex) : n; // "/textures/..."
                if (rel.startsWith("/")) rel = rel.substring(1);
                String targetRel = rel;
                if (rel.startsWith("textures/items/")) targetRel = "textures/item/" + rel.substring("textures/items/".length());
                else if (rel.startsWith("textures/blocks/")) targetRel = "textures/block/" + rel.substring("textures/blocks/".length());
                int slash = targetRel.lastIndexOf('/');
                if (slash >= 0 && slash < targetRel.length() - 1) {
                    String dir = targetRel.substring(0, slash + 1);
                    String fn = targetRel.substring(slash + 1).toLowerCase(java.util.Locale.ROOT);
                    targetRel = dir + fn;
                }
                Path target = root.resolve("assets").resolve(n.substring("assets/".length(), iTex)).resolve(targetRel).normalize();
                if (!target.startsWith(root)) continue;
                Files.createDirectories(target.getParent());
                try (InputStream in = jf.getInputStream(e)) {
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                }
                copied++;
            }
        } catch (Throwable t) {
            LOG.warn("phantom.visual: extractTexturesFromJar(" + jar.getName() + ") failed: " + t);
        }
        return copied;
    }

    /** Emit item/block models + blockstates for every bridged fact. */
    private static void generateModels(Path root, List<Object[]> facts) {
        int items = 0, blocks = 0;
        List<String> itemsNames = new ArrayList<>(), blockNames = new ArrayList<>();
        for (Object[] factsArr : facts) {
            try {
                boolean isBlock = Boolean.TRUE.equals(factsArr[0]);
                String modid = String.valueOf(factsArr[1]);
                String shortName = String.valueOf(factsArr[2]);
                String pid = modid + ":" + shortName;
                String icon = ICONS.get(pid);
                Path assets = root.resolve("assets").resolve(modid);
                if (isBlock) {
                    boolean hasTE = factsArr.length >= 14 && Boolean.TRUE.equals(factsArr[10]);
                    String tex = icon;
                    // ensure a block texture exists; else fall back to stone/chest placeholder
                    String resolvedTex = ensureTexture(assets, "block", tex, "stone");
                    if (hasTE) {
                        // MTN-RENDER-001: chest-like proxy. The block itself renders through the
                        // MtnChestRenderer BER (real chest model, tier texture from the 1.7.10 TE),
                        // so its blockstate must bake to an EMPTY model (no stretched cube). The
                        // cube model is kept only for the item icon. When no chest tier is known
                        // (non-chest TEs) the plain cube model stays as the blockstate fallback.
                        String tierBlockTex = ensureChestTexture(assets, shortName, tex, resolvedTex);
                        String chestTier = resolveChestTier(assets, shortName, factsArr);
                        writeJson(assets.resolve("models/block").resolve(shortName + ".json"),
                                "{\"parent\":\"minecraft:block/cube_all\",\"textures\":{\"all\":\"" + modid + ":block/" + tierBlockTex + "\"}}");
                        String facingVariants;
                        if (!chestTier.isEmpty()) {
                            writeJson(assets.resolve("models/block").resolve(shortName + "_empty.json"),
                                    "{\"textures\":{\"particle\":\"" + modid + ":block/" + tierBlockTex + "\"},\"elements\":[]}");
                            LOG.info("phantom.visual: chest proxy " + pid + " tier='" + chestTier
                                    + "' -> empty blockstate model + textures/model/" + chestTier + "chest.png (BER)");
                            facingVariants = chestFacingVariants(modid, shortName + "_empty");
                        } else {
                            facingVariants = chestFacingVariants(modid, shortName);
                        }
                        writeJson(assets.resolve("blockstates").resolve(shortName + ".json"),
                                "{\"variants\":{" + facingVariants + "}}");
                    } else {
                        writeJson(assets.resolve("models/block").resolve(shortName + ".json"),
                                "{\"parent\":\"minecraft:block/cube_all\",\"textures\":{\"all\":\"" + modid + ":block/" + resolvedTex + "\"}}");
                        writeJson(assets.resolve("blockstates").resolve(shortName + ".json"),
                                "{\"variants\":{\"\":[{\"model\":\"" + modid + ":block/" + shortName + "\"}]}}");
                    }
                    writeJson(assets.resolve("models/item").resolve(shortName + ".json"),
                            "{\"parent\":\"" + modid + ":block/" + shortName + "\"}");
                    blocks++;
                    blockNames.add(shortName);
                } else {
                    String tex = ensureTexture(assets, "item", icon, "iron_ingot");
                    writeJson(assets.resolve("models/item").resolve(shortName + ".json"),
                            "{\"parent\":\"minecraft:item/generated\",\"textures\":{\"layer0\":\"" + modid + ":item/" + tex + "\"}}");
                    items++;
                    itemsNames.add(shortName);
                }
            } catch (Throwable t) {
                LOG.warn("phantom.visual: model gen for " + java.util.Arrays.toString((Object[]) factsArr) + " failed: " + t);
            }
        }
        LOG.info("phantom.visual: generated " + blocks + " block model(s) [" + String.join(",", blockNames)
                + "] + " + items + " item model(s) [" + String.join(",", itemsNames) + "]");
    }

    /** Ensure a texture exists at assets/<modid>/textures/<kind>/<name>.png, applying 1.7.10 naming
     *  heuristics; returns the actual filename (fallback <vanillaFallback>). */
    private static String ensureTexture(Path assets, String kind, String name, String vanillaFallback) {
        if (name == null || name.isEmpty()) return vanillaFallback;
        Path texDir = assets.resolve("textures").resolve(kind);
        List<String> candidates = new ArrayList<>();
        candidates.add(name);
        candidates.add(name.toLowerCase());
        candidates.add(shorten(name));
        // also try under the old 1.7.10 plural dir
        for (String c : new ArrayList<>(candidates)) {
            if (Files.isRegularFile(texDir.resolve(c + ".png"))) return c;
            String old = "items".equals(kind) ? findPlural(assets, "items", c)
                    : "block".equals(kind) ? findPlural(assets, "blocks", c) : null;
            if (old != null) {
                try { copyFile(assets, old, texDir.resolve(c + ".png")); }
                catch (Throwable t) { }
                return c;
            }
        }
        // model/ dir copy for chest textures
        if ("block".equals(kind)) {
            for (String c : candidates) {
                Path m = assets.resolve("textures/model").resolve(c + ".png");
                if (Files.isRegularFile(m)) {
                    try {
                        Files.createDirectories(texDir);
                        Files.copy(m, texDir.resolve(c + ".png"), StandardCopyOption.REPLACE_EXISTING);
                        return c;
                    } catch (Throwable t) { }
                }
            }
        }
        return vanillaFallback;
    }

    private static String findPlural(Path assets, String pluralDir, String name) {
        Path d = assets.resolve("textures").resolve(pluralDir);
        if (!Files.isDirectory(d)) return null;
        try (java.util.stream.Stream<Path> st = Files.list(d)) {
            for (Path p : st.toList()) {
                String fn = p.getFileName().toString();
                if (fn.equals(name + ".png") || fn.equalsIgnoreCase(name + ".png")) return p.getFileName().toString();
            }
        } catch (Throwable t) { }
        return null;
    }

    private static void copyFile(Path assets, String oldName, Path target) throws Exception {
        Path src = null;
        Path itemsDir = assets.resolve("textures/items");
        Path blocksDir = assets.resolve("textures/blocks");
        if (Files.isRegularFile(itemsDir.resolve(oldName))) src = itemsDir.resolve(oldName);
        else if (Files.isRegularFile(blocksDir.resolve(oldName))) src = blocksDir.resolve(oldName);
        if (src == null) return;
        Files.createDirectories(target.getParent());
        Files.copy(src, target, StandardCopyOption.REPLACE_EXISTING);
    }


    /** MTN-RENDER-001: 4 FACING variants (HorizontalFacingBlock.FACING on every MtnProxyBlock). */
    private static String chestFacingVariants(String modid, String model) {
        String m = "\"model\":\"" + modid + ":block/" + model + "\"";
        return "\"facing=north\":{" + m + "},\"facing=east\":{" + m + ",\"y\":90},"
                + "\"facing=south\":{" + m + ",\"y\":180},\"facing=west\":{" + m + ",\"y\":270}";
    }

    /** MTN-RENDER-001/003-FIX: resolve the chest tier for a proxy TE block by DETECTING the tier's
     *  already-extracted 1.7.10 {@code textures/model/<tier>chest.png} (or {@code <tier>.png}). The
     *  BER reads that model texture directly (renderer texture id {@code <modid>:textures/model/
     *  <tier>chest.png}), so no entity/chest copy is made. Returns the tier (e.g. "iron") or ""
     *  when no tier texture exists (caller falls back to the plain cube model). */
    private static String resolveChestTier(Path assets, String shortName, Object[] factsArr) {
        String tier = factsArr.length >= 17 && factsArr[16] != null ? String.valueOf(factsArr[16]).trim().toLowerCase(java.util.Locale.ROOT) : "";
        if (tier.isEmpty()) return "";
        Path modelDir = assets.resolve("textures/model");
        for (String cand : new String[]{tier + "chest.png", tier + ".png"}) {
            Path p = modelDir.resolve(cand);
            if (Files.isRegularFile(p)) return tier;
        }
        LOG.warn("phantom.visual: chest tier '" + tier + "' for " + shortName + " has no textures/model/<tier>chest.png -> cube fallback");
        return "";
    }

    /** Chest blocks: resolve a tier chest texture GENERICALLY from the 1.7.10 mod's OWN shipped assets —
     *  never from a hardcoded mod/block name. Candidates: the captured icon, the captured block short-name
     *  (and its "block" prefix-stripped form, e.g. blockironchest -> ironchest), then a scan of the mod's
     *  textures/model/ dir for any "*chest.png" (IronChest ships textures/model/ironchest.png & co.). The
     *  chosen model texture is copied to textures/block/<shortName>.png for the cube icon; the in-world
     *  BER uses the model texture directly (see MtnChestRenderer — the single documented tier->file rule). */
    private static String ensureChestTexture(Path assets, String shortName, String icon, String fallbackTex) {
        List<String> names = new ArrayList<>();
        if (icon != null && !icon.isEmpty()) names.add(icon);
        names.add(shortName);
        names.add(shortName.replace("block", ""));
        for (String c : names) {
            if (c.isEmpty()) continue;
            Path m = assets.resolve("textures/model").resolve(c + ".png");
            if (Files.isRegularFile(m)) {
                try {
                    Path texDir = assets.resolve("textures/block");
                    Files.createDirectories(texDir);
                    Files.copy(m, texDir.resolve(shortName + ".png"), StandardCopyOption.REPLACE_EXISTING);
                    return shortName;
                } catch (Throwable t) { }
            }
            Path b = assets.resolve("textures/block").resolve(shortName + ".png");
            if (Files.isRegularFile(b)) return shortName;
        }
        // Generic fallback: scan the mod's textures/model/ for any chest model texture (no names).
        try (java.util.stream.Stream<Path> s = Files.list(assets.resolve("textures/model"))) {
            java.util.List<Path> chests = s.filter(p -> p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).contains("chest"))
                    .collect(java.util.stream.Collectors.toList());
            if (!chests.isEmpty()) {
                String m = chests.get(0).getFileName().toString().replace(".png", "");
                try {
                    Path texDir = assets.resolve("textures/block");
                    Files.createDirectories(texDir);
                    Files.copy(assets.resolve("textures/model").resolve(m + ".png"),
                            texDir.resolve(shortName + ".png"), StandardCopyOption.REPLACE_EXISTING);
                    return shortName;
                } catch (Throwable t) { }
            }
        } catch (Throwable t) { }
        return fallbackTex;
    }

    private static String shorten(String s) {
        // Display-name shortening is intentionally a no-op here: the captured 1.7.10 block name is used
        // as-is; humanizing (snake->camel etc.) happens in MtnVisual.humanize. No per-mod special cases.
        return s;
    }

    private static String writeJson(Path p, String json) throws Exception {
        Files.createDirectories(p.getParent());
        Files.write(p, json.getBytes(StandardCharsets.UTF_8));
        return p.toString();
    }

    // ---------------------------------------------------------------- runtime pack

    /** Register the generated directory as an always-enabled client resource pack (client env only).
     *  Uses fabric-resource-loader-v0's builtin pack API with a synthetic ModContainer whose root
     *  path is the generated-resources directory; must run at client init, before the first reload. */
    public static void installPack() {
        if (packInstalled) return;
        if (Boolean.getBoolean("phantom.breakPack")) {
            LOG.warn("phantom.visual: BREAK-PROOF (-Dphantom.breakPack=true) -> builtin resource pack registration SKIPPED");
            return;
        }
        Path root = generatedResourcesDir();
        if (!Files.isRegularFile(root.resolve("pack.mcmeta"))) {
            LOG.error("phantom.visual: no generated pack.mcmeta at " + root + " -> runtime pack not registered");
            return;
        }
        try {
            ModContainer real = FabricLoader.getInstance().getModContainer("phantom-fabric").orElse(null);
            if (real == null) {
                LOG.error("phantom.visual: host mod container 'phantom-fabric' not found -> runtime pack not registered");
                return;
            }
            ModContainer synthetic = new GeneratedPackContainer(real, root);
            // subPath="." -> the synthetic container root itself IS the pack root; the public
            // (id, container, Text, type) overload prepends "resourcepacks/<id>" and the impl
            // rejects a null subPath.
            boolean ok = net.fabricmc.fabric.impl.resource.loader.ResourceManagerHelperImpl
                    .registerBuiltinResourcePack(packId(), ".", synthetic,
                    Text.literal("mtn_generated"), ResourcePackActivationType.ALWAYS_ENABLED);
            packInstalled = ok;
            LOG.info("phantom.visual: builtin resource pack '" + packId() + "' registered=" + ok
                    + " ALWAYS_ENABLED (fabric-resource-loader-v0) root=" + root);
        } catch (Throwable t) {
            LOG.error("phantom.visual: builtin resource pack registration failed: " + t, t);
        }
    }

    /** Minimal synthetic ModContainer: delegates metadata/origin to the host mod but points its
     *  root path(s) at the generated-resources directory (so Loader itself is untouched). */
    private static final class GeneratedPackContainer implements ModContainer {
        private final ModContainer delegate;
        private final Path root;

        GeneratedPackContainer(ModContainer delegate, Path root) {
            this.delegate = delegate;
            this.root = root;
        }

        @Override public ModMetadata getMetadata() { return delegate.getMetadata(); }
        @Override public List<Path> getRootPaths() { return List.of(root); }
        @Override public ModOrigin getOrigin() { return delegate.getOrigin(); }
        @Override public java.util.Optional<ModContainer> getContainingMod() { return delegate.getContainingMod(); }
        @Override public java.util.Collection<ModContainer> getContainedMods() { return delegate.getContainedMods(); }
        @Override public Path getRootPath() { return root; }
        @Override public Path getPath(String relativePath) { return root.resolve(relativePath); }
    }
}
