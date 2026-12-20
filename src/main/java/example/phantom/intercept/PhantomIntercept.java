package example.phantom.intercept;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** Minimal transformer registry. Class-loading is single-threaded per loader, but the
 *  registries are concurrently-safe (CopyOnWriteArrayList / ConcurrentHashMap) so it is
 *  also safe to register from any thread. Transformers must be stateless. */
public final class PhantomIntercept {
    @FunctionalInterface
    public interface Transformer {
        /** @param internalName e.g. "mtn/minecraft_layer/net/minecraft/client/Minecraft"
         *  @param source       raw class file bytes
         *  @return            (possibly transformed) class file bytes, never null */
        byte[] transform(String internalName, byte[] source);
    }

    private final Map<String, Transformer> exact   = new ConcurrentHashMap<>();
    private final List<Map.Entry<String, Transformer>> prefixes = new CopyOnWriteArrayList<>();

    public PhantomIntercept registerExact(String internalName, Transformer t) { exact.put(internalName, t); return this; }
    public PhantomIntercept registerPrefix(String prefix, Transformer t)       { prefixes.add(Map.entry(prefix, t)); return this; }

    public boolean matches(String internalName) {
        if (exact.containsKey(internalName)) return true;
        for (Map.Entry<String, Transformer> e : prefixes) if (internalName.startsWith(e.getKey())) return true;
        return false;
    }

    /** Applies each matching transformer in registration order. */
    public byte[] apply(String internalName, byte[] source) {
        Transformer t = exact.get(internalName);
        if (t != null) source = t.transform(internalName, source);
        for (Map.Entry<String, Transformer> e : prefixes)
            if (internalName.startsWith(e.getKey())) source = e.getValue().transform(internalName, source);
        return source;
    }
}
