package example.phantom.payload;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * MTN-PAYLOAD-001: the standalone 1.7.10 runtime payload lives INSIDE mtn-layer-1.7.10.jar under
 * {@code mtn_payload/1.7.10/} and is extracted here on first run — NO {@code -Dphantom.*} flags and
 * NO external MTN-1.7.10-mcp stand at runtime. Extraction is idempotent (a marker file stores a hash
 * of the layer jar's payload; a matching marker skips re-extraction and logs once).
 */
public final class MtnPayload {

    private MtnPayload() {}

    /** Layer jar path: resolved from the FabricLoader mod origin (mtn-layer) unless -Dphantom.layerJar
     *  was set explicitly (override wins). */
    public static Optional<Path> layerJarPath() {
        String overridden = System.getProperty("phantom.layerJar", "");
        if (!overridden.isEmpty()) return Optional.of(new File(overridden).toPath().toAbsolutePath());
        return modOriginPath("mtn-layer");
    }

    /** First mod-origin path for a Fabric library mod id. */
    public static Optional<Path> modOriginPath(String id) {
        Optional<ModContainer> mc = FabricLoader.getInstance().getModContainer(id);
        if (mc.isPresent()) {
            List<Path> paths = mc.get().getOrigin().getPaths();
            if (!paths.isEmpty()) return Optional.of(paths.get(0).toAbsolutePath());
        }
        return Optional.empty();
    }

    /**
     * True when {@code -Dphantom.gamedir} was set by a per-run caller (run-headless passes the
     * workspace) rather than defaulted by {@code PhantomBridge.setDefaultProp} to the derived
     * {@code <gameDir>/mtn-runtime} (parity/launcher runs send no {@code -Dphantom.*} flags). Only a
     * genuine per-run gamedir gets the {@code runtime-mtn} sub-path; the derived default must never be
     * re-nested (else extraction lands at {@code <gameDir>/mtn-runtime/runtime-mtn/extract} and the
     * phantom registers 0 facts).
     */
    private static boolean isPerRunGamedir() {
        String g = System.getProperty("phantom.gamedir", "");
        if (g == null || g.isEmpty()) return false;
        Path derived = FabricLoader.getInstance().getGameDir().resolve("mtn-runtime").toAbsolutePath();
        return !java.nio.file.Paths.get(g).toAbsolutePath().equals(derived);
    }

    /** Extraction destination: per-run under {@code -Dphantom.gamedir}/runtime-mtn when set
     *  (headless/run-headless), else the global {@code <FabricLoader configDir>/mtn/1.7.10}. */
    public static Path extractDir() {
        if (isPerRunGamedir()) {
            return java.nio.file.Paths.get(System.getProperty("phantom.gamedir"))
                    .resolve("runtime-mtn/extract").toAbsolutePath();
        }
        return FabricLoader.getInstance().getConfigDir().resolve("mtn/1.7.10").toAbsolutePath();
    }

    /** Default 1.7.10 runtime gamedir — per-run {@code <gamedir>/runtime-mtn} when
     *  {@code -Dphantom.gamedir} is set (headless), else the persistent {@code <gameDir>/mtn-runtime}
     *  (manual launcher). */
    public static Path default1710GameDir() {
        if (isPerRunGamedir()) {
            return java.nio.file.Paths.get(System.getProperty("phantom.gamedir"))
                    .resolve("runtime-mtn").toAbsolutePath();
        }
        return FabricLoader.getInstance().getGameDir().resolve("mtn-runtime").toAbsolutePath();
    }

    /** Default 1.7.10 gamedir: per-run {@code <gamedir>/runtime-mtn} when {@code -Dphantom.gamedir}
     *  is set (headless runs are isolated per workspace), else the persistent
     *  {@code <gameDir>/mtn-runtime} (manual launcher). */
    public static Path defaultGamedir() {
        if (isPerRunGamedir()) {
            return java.nio.file.Paths.get(System.getProperty("phantom.gamedir"))
                    .resolve("runtime-mtn").toAbsolutePath();
        }
        return FabricLoader.getInstance().getGameDir().resolve("mtn-runtime").toAbsolutePath();
    }

    /** Default runtime-mod staging dir: {@code <configDir>/mtn/1.7.10/relocated-mods}. */
    public static Path relocatedModsDir() {
        return extractDir().resolve("relocated-mods").toAbsolutePath();
    }

    /** Extract the mtn_payload/1.7.10/* entries of the layer jar into {@link #extractDir()}
     *  (idempotent; logs via a small marker hash). Returns the extraction directory. */
    public static Path extract(Path layerJar) throws IOException {
        Path dest = extractDir();
        Files.createDirectories(dest);
        String marker = payloadHash(layerJar);
        Path markerFile = dest.resolve(".mtn-payload");
        if (Files.isRegularFile(markerFile)) {
            String prev = new String(Files.readAllBytes(markerFile), StandardCharsets.UTF_8);
            if (marker != null && prev != null && prev.equals(marker)) {
                ensureNativeAliases(dest); // repair aliases on an already-extracted payload (idempotent)
                return dest; // already extracted for this layer jar (idempotent)
            }
        }
        // Marker mismatch or absent -> CLEAN re-extract (BREAK-PROOF B): a previous layer jar's
        // extracted payload must never mask a missing mtn_payload/1.7.10 in the current jar.
        if (Files.isDirectory(dest)) {
            try (java.util.stream.Stream<Path> walk = Files.walk(dest)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.delete(p); } catch (IOException ignored) { }
                });
            }
        }
        Files.createDirectories(dest);
        try (JarFile jf = new JarFile(layerJar.toFile())) {
            Enumeration<JarEntry> en = jf.entries();
            String prefix = "mtn_payload/1.7.10/";
            while (en.hasMoreElements()) {
                JarEntry e = en.nextElement();
                String name = e.getName();
                if (e.isDirectory() || !name.startsWith(prefix)) continue;
                String rel = name.substring(prefix.length());
                Path target = dest.resolve(rel).normalize();
                if (!target.startsWith(dest)) continue; // path-traversal guard
                Files.createDirectories(target.getParent());
                try (InputStream in = jf.getInputStream(e)) {
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        ensureNativeAliases(dest);
        if (marker != null) Files.write(markerFile, marker.getBytes(StandardCharsets.UTF_8));
        return dest;
    }

    /**
     * MTN-PAYLOAD-NATIVES-ALIAS: the payload only ships the 64-bit natives
     * ({@code liblwjgl64.so}, {@code libopenal64.so}, {@code libjinput-linux64.so}), but LWJGL
     * 2.9.1 / jinput ask the OS loader for the unsuffixed names. Create the non-64 aliases next to
     * the 64-bit files: symlink (preferred), plain copy fallback. Idempotent and repair-safe: a
     * correct alias is left alone, a dangling/wrong one is replaced, a regular-file copy is kept.
     */
    static void ensureNativeAliases(Path dest) {
        Path natives = dest.resolve("natives");
        if (!Files.isDirectory(natives)) return;
        String[][] aliases = {
                {"liblwjgl.so", "liblwjgl64.so"},
                {"libopenal.so", "libopenal64.so"},
                {"libjinput-linux.so", "libjinput-linux64.so"},
        };
        for (String[] a : aliases) {
            Path alias = natives.resolve(a[0]);
            Path target = natives.resolve(a[1]);
            if (!Files.isRegularFile(target)) continue; // no 64-bit native -> nothing to alias
            try {
                if (Files.isSymbolicLink(alias)) {
                    if (a[1].equals(String.valueOf(Files.readSymbolicLink(alias)))) continue;
                    Files.delete(alias);
                } else if (Files.isRegularFile(alias) && Files.size(alias) > 0) {
                    continue; // copy fallback from an earlier run is fine
                }
                try {
                    Files.createSymbolicLink(alias, target.getFileName());
                    System.out.println("[mtn-payload] natives alias: " + a[0] + " -> " + a[1]);
                } catch (UnsupportedOperationException | IOException symlinkFailed) {
                    Files.copy(target, alias, StandardCopyOption.REPLACE_EXISTING);
                    System.out.println("[mtn-payload] natives alias (copy): " + a[0] + " <- " + a[1]);
                }
            } catch (IOException e) {
                System.out.println("[mtn-payload] natives alias failed: " + a[0] + " (" + e + ")");
            }
        }
    }

    /** Loose hash of the layer jar (payload identity marker for idempotent re-extraction). */
    private static String payloadHash(Path layerJar) {
        try (InputStream in = Files.newInputStream(layerJar)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) >= 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception t) {
            return null;
        }
    }

    /** Auto-detect 1.7.10 runtime mod jars inside the Fabric game-dir mods folder:
     *  <ul>
     *    <li>fabric.mod.json only -> Fabric mod (skip);</li>
     *    <li>mcmod.info (mcversion 1.7.10 or absent) and NO fabric.mod.json -> 1.7.10 runtime mod;</li>
     *    <li>both -> Fabric-only unless META-INF/mtn-runtime.properties target=1.7.10 (then runtime too);</li>
     *    <li>no metadata but relocated mtn/minecraft_layer/ or mtn/forge_layer/ classes -> runtime with warning.</li>
     *  </ul>
     *  The 4 MTN library jars are Fabric library mods (fabric.mod.json only) and are NOT detected. */
    public static List<File> autoDetectRuntimeMods(Path modsDir) {
        List<File> out = new ArrayList<File>();
        File dir = modsDir.toFile();
        if (!dir.isDirectory()) return out;
        File[] jars = dir.listFiles((d, n) -> n.endsWith(".jar"));
        if (jars == null) return out;
        for (File j : jars) {
            String verdict = classify(j);
            if (verdict == null) continue;
            out.add(j);
            System.out.println("[mtn-payload] auto-detect: " + j.getName() + " -> " + verdict);
        }
        return out;
    }

    /** Classification verdict below, or null when the jar is NOT a 1.7.10 runtime mod. */
    private static String classify(File j) {
        boolean hasFabric = false, hasMcMod = false, hasTarget = false;
        String mcVersion = null;
        boolean relocatedClasses = false;
        try (JarFile jf = new JarFile(j)) {
            Enumeration<JarEntry> en = jf.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                if ("fabric.mod.json".equals(n)) hasFabric = true;
                else if ("mcmod.info".equals(n)) hasMcMod = true;
                else if (n.startsWith("META-INF/mtn-runtime.properties")) hasTarget = true;
                else if (n.startsWith("mtn/minecraft_layer/") || n.startsWith("mtn/forge_layer/")) relocatedClasses = true;
            }
            if (hasMcMod) {
                JarEntry me = jf.getJarEntry("mcmod.info");
                if (me != null) {
                    try (InputStream in = jf.getInputStream(me)) {
                        String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                        int i = text.indexOf("\"mcversion\""); 
                        if (i >= 0) {
                            int a = text.indexOf('"', i + 11);
                            int b = a >= 0 ? text.indexOf('"', a + 1) : -1;
                            if (a >= 0 && b >= 0) mcVersion = text.substring(a + 1, b);
                        }
                    }
                }
            }
        } catch (IOException ignored) {
            return null;
        }
        if (hasFabric && !hasMcMod && !hasTarget) return null;                    // Fabric mod
        // MTN-COMPAT-001: real 1.7.10 mod jars built by ForgeGradle keep "${minecraftVersion}"
        // unsubstituted in mcmod.info (or carry a concrete "1.7.10"); both are 1.7.10 candidates.
        // MTN-COMPAT-001: real 1.7.10 mod jars built by ForgeGradle keep "${minecraftVersion}"
        // unsubstituted in mcmod.info (or carry a concrete "1.7.10"); both are 1.7.10 candidates.
        // MTN-MORE-TESTS-001 (gap 3): many old 1.7.10 mods (e.g. Compact Kinetic Generators) carry an
        // EMPTY mcversion ("") — that is a 1.7.10 candidate too, NOT a skip (previously such mods were
        // silently not auto-detected, so their registry content never bridged).
        boolean mcOk = mcVersion == null || mcVersion.isEmpty()
                || mcVersion.equals("1.7.10") || mcVersion.contains("${");
        if (hasMcMod && mcOk) {
            if (hasFabric && !hasTarget) return null;                              // both -> Fabric-only
            String note = mcVersion == null ? "absent"
                    : (mcVersion.contains("${") ? "placeholder(" + mcVersion + "), assume 1.7.10 (warn)"
                    : mcVersion);
            return "mcmod.info (mcversion=" + note + ") runtime mod";
        }
        if (hasTarget) return "META-INF/mtn-runtime.properties target=1.7.10 runtime mod";
        if (relocatedClasses) return "relocated mtn/* classes, no metadata (runtime mod, warning)";
        return null;
    }
}
