package example.phantom;

import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtByte;
import net.minecraft.nbt.NbtByteArray;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtDouble;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtFloat;
import net.minecraft.nbt.NbtInt;
import net.minecraft.nbt.NbtIntArray;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtLong;
import net.minecraft.nbt.NbtLongArray;
import net.minecraft.nbt.NbtShort;
import net.minecraft.nbt.NbtString;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;

/**
 * MTN-TE-BRIDGE-001: pure conversion utility between the 1.7.10 {@code NBTTagCompound} tree
 * (loaded from the phantom class loader, accessed by reflection) and the 1.21.1 {@code NbtCompound}
 * tree (host class loader). Also converts 1.7.10 ItemStacks &lt;-&gt; 1.21.1 ItemStacks:
 *
 * <ul>
 *   <li>1.7.10 -&gt; 1.21.1: item registry name (e.g. {@code minecraft:iron_ingot}, or a bridged
 *       proxy id) -&gt; host Item; count = stackSize; 1.7.10 damage stored in
 *       {@code custom_data.MtnDmg}; 1.7.10 tag NBTTagCompound stored as {@code custom_data}.</li>
 *   <li>1.21.1 -&gt; 1.7.10: host Item id -&gt; 1.7.10 item (by registry name, then by captured
 *       id), 1.7.10 tag restored from custom_data (MtnDmg stripped), damage/count restored.</li>
 * </ul>
 *
 * <p>Everything is reflective on the phantom side; the host side uses the yarn-mapped classes
 * directly (this class is host-only, never loaded through the phantom class loader).
 */
public final class MtnNbtBridge {
    private MtnNbtBridge() { }

    // NBT tag ids (identical in 1.7.10 and 1.21.1)
    private static final int TAG_END = 0, TAG_BYTE = 1, TAG_SHORT = 2, TAG_INT = 3, TAG_LONG = 4,
            TAG_FLOAT = 5, TAG_DOUBLE = 6, TAG_BYTE_ARRAY = 7, TAG_STRING = 8, TAG_LIST = 9,
            TAG_COMPOUND = 10, TAG_INT_ARRAY = 11, TAG_LONG_ARRAY = 12;

    /** custom_data key under which the 1.7.10 ItemStack damage value is carried. */
    public static final String KEY_DAMAGE = "MtnDmg";
    /** custom_data key under which a bridged proxy's source TE id is recorded (informational). */
    public static final String KEY_SOURCE = "MtnSource";

    private static Throwable lastError;

    public static Throwable lastError() { return lastError; }

    // ================================================================== 1.7.10 -> 1.21.1

    /** Convert a 1.7.10 {@code NBTTagCompound} (phantom CL object) to a host {@code NbtCompound}. */
    public static NbtCompound to1211(Object nbt1710) {
        lastError = null;
        if (nbt1710 == null) return null;
        try {
            return (NbtCompound) convert1710To1211(nbt1710);
        } catch (Throwable t) {
            lastError = t;
            return null;
        }
    }

    private static NbtElement convert1710To1211(Object tag) throws Exception {
        ClassLoader cl = PhantomBridge.phantomCL;
        if (cl == null) throw new IllegalStateException("phantomCL not set");
        int type = ((Number) tag.getClass().getMethod("getId").invoke(tag)).intValue();
        switch (type) {
            case TAG_BYTE:
                return NbtByte.of(((Number) tag.getClass().getMethod("func_150290_f").invoke(tag)).byteValue());
            case TAG_SHORT:
                return NbtShort.of(((Number) tag.getClass().getMethod("func_150289_e").invoke(tag)).shortValue());
            case TAG_INT:
                return NbtInt.of(((Number) tag.getClass().getMethod("func_150287_d").invoke(tag)).intValue());
            case TAG_LONG:
                return NbtLong.of(((Number) tag.getClass().getMethod("func_150291_c").invoke(tag)).longValue());
            case TAG_FLOAT:
                return NbtFloat.of(((Number) tag.getClass().getMethod("func_150288_h").invoke(tag)).floatValue());
            case TAG_DOUBLE:
                return NbtDouble.of(((Number) tag.getClass().getMethod("func_150286_g").invoke(tag)).doubleValue());
            case TAG_BYTE_ARRAY:
                return new NbtByteArray((byte[]) tag.getClass().getMethod("func_150292_c").invoke(tag));
            case TAG_STRING:
                return NbtString.of(String.valueOf(tag.getClass().getMethod("func_150285_a_").invoke(tag)));
            case TAG_LIST: {
                // 1.7.10 NBTTagList (layer) exposes NO get(int)/tagAt; its elements live in the
                // private `tagList` field. Read it reflectively and convert each NBTBase by getId().
                Field tagListF = findField(tag.getClass(), "tagList", "field_74747_a");
                java.util.List<?> raw = (java.util.List<?>) tagListF.get(tag);
                NbtList out = new NbtList();
                if (raw != null) {
                    for (Object at : raw) {
                        if (at == null) continue;
                        NbtElement e = convert1710To1211(at);
                        if (e != null) out.add(e);
                    }
                }
                return out;
            }
            case TAG_COMPOUND: {
                NbtCompound out = new NbtCompound();
                Set<?> keys = (Set<?>) findMethod(tag.getClass(), new String[]{"func_150296_c", "getKeySet"}).invoke(tag);
                Method getTag = findMethod(tag.getClass(), new String[]{"getTag", "func_74781_a"}, String.class);
                Method getType = findMethod(tag.getClass(), new String[]{"func_150299_b", "getTagType"}, String.class);
                for (Object k : keys) {
                    String key = String.valueOf(k);
                    int t = ((Number) getType.invoke(tag, key)).intValue();
                    Object v = getTag.invoke(tag, key);
                    if (v == null) continue;
                    NbtElement e = convertByType(v, t);
                    if (e != null) out.put(key, e);
                }
                return out;
            }
            case TAG_INT_ARRAY:
                return new NbtIntArray((int[]) tag.getClass().getMethod("func_150302_c").invoke(tag));
            case TAG_LONG_ARRAY:
                return new NbtLongArray((long[]) tag.getClass().getMethod("func_150301_c").invoke(tag));
            default:
                throw new IllegalArgumentException("unknown 1.7.10 NBT tag type " + type);
        }
    }

    /** Convert with an explicit type hint (needed for primitive tags whose 1.7.10 accessor name
     *  differs from what we can infer from the class alone). */
    private static NbtElement convertByType(Object tag, int type) throws Exception {
        switch (type) {
            case TAG_BYTE:
                return NbtByte.of(((Number) tag.getClass().getMethod("func_150290_f").invoke(tag)).byteValue());
            case TAG_SHORT:
                return NbtShort.of(((Number) tag.getClass().getMethod("func_150289_e").invoke(tag)).shortValue());
            case TAG_INT:
                return NbtInt.of(((Number) tag.getClass().getMethod("func_150287_d").invoke(tag)).intValue());
            case TAG_LONG:
                return NbtLong.of(((Number) tag.getClass().getMethod("func_150291_c").invoke(tag)).longValue());
            case TAG_FLOAT:
                return NbtFloat.of(((Number) tag.getClass().getMethod("func_150288_h").invoke(tag)).floatValue());
            case TAG_DOUBLE:
                return NbtDouble.of(((Number) tag.getClass().getMethod("func_150286_g").invoke(tag)).doubleValue());
            case TAG_BYTE_ARRAY:
                return new NbtByteArray((byte[]) tag.getClass().getMethod("func_150292_c").invoke(tag));
            case TAG_STRING:
                return NbtString.of(String.valueOf(tag.getClass().getMethod("func_150285_a_").invoke(tag)));
            default:
                return convert1710To1211(tag);
        }
    }

    private static Method findMethod(Class<?> c, String... names) throws NoSuchMethodException {
        for (String n : names) {
            try { return c.getMethod(n); } catch (NoSuchMethodException ignore) { }
            for (Class<?> x = c; x != null; x = x.getSuperclass()) {
                try {
                    Method m = x.getDeclaredMethod(n);
                    m.setAccessible(true);
                    return m;
                } catch (NoSuchMethodException ignore) { }
            }
        }
        throw new NoSuchMethodException(c.getName() + " none of " + java.util.Arrays.toString(names));
    }

    private static Method findMethod(Class<?> c, String[] names, Class<?>... params) throws NoSuchMethodException {
        for (String n : names) {
            try { return c.getMethod(n, params); } catch (NoSuchMethodException ignore) { }
            for (Class<?> x = c; x != null; x = x.getSuperclass()) {
                try {
                    Method m = x.getDeclaredMethod(n, params);
                    m.setAccessible(true);
                    return m;
                } catch (NoSuchMethodException ignore) { }
            }
        }
        throw new NoSuchMethodException(c.getName() + " none of " + java.util.Arrays.toString(names));
    }

    private static Field findField(Class<?> c, String... names) throws NoSuchFieldException {
        for (String n : names) {
            for (Class<?> x = c; x != null; x = x.getSuperclass()) {
                try {
                    Field f = x.getDeclaredField(n);
                    f.setAccessible(true);
                    return f;
                } catch (NoSuchFieldException ignore) { }
            }
        }
        throw new NoSuchFieldException(c.getName() + " none of " + java.util.Arrays.toString(names));
    }

    // ================================================================== 1.21.1 -> 1.7.10

    /** Convert a host {@code NbtCompound} to a 1.7.10 {@code NBTTagCompound} via phantomCL. */
    public static Object to1710(NbtCompound nbt1211) {
        lastError = null;
        if (nbt1211 == null) return null;
        try {
            ClassLoader cl = PhantomBridge.phantomCL;
            if (cl == null) throw new IllegalStateException("phantomCL not set");
            Class<?> compoundCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagCompound");
            return convert1211To1710(nbt1211, compoundCl);
        } catch (Throwable t) {
            lastError = t;
            return null;
        }
    }

    private static Object convert1211To1710(NbtElement el, Class<?> compoundCl) throws Exception {
        ClassLoader cl = PhantomBridge.phantomCL;
        if (el == null) return null;
        byte type = el.getType();
        // NBT numeric tags are AbstractNbtNumber (NOT java.lang.Number), so cast through it.
        net.minecraft.nbt.AbstractNbtNumber num = type >= TAG_BYTE && type <= TAG_DOUBLE
                ? (net.minecraft.nbt.AbstractNbtNumber) el : null;
        switch (type) {
            case TAG_BYTE:
                return cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagByte")
                        .getConstructor(byte.class).newInstance(num.byteValue());
            case TAG_SHORT:
                return cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagShort")
                        .getConstructor(short.class).newInstance(num.shortValue());
            case TAG_INT:
                return cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagInt")
                        .getConstructor(int.class).newInstance(num.intValue());
            case TAG_LONG:
                return cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagLong")
                        .getConstructor(long.class).newInstance(num.longValue());
            case TAG_FLOAT:
                return cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagFloat")
                        .getConstructor(float.class).newInstance(num.floatValue());
            case TAG_DOUBLE:
                return cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagDouble")
                        .getConstructor(double.class).newInstance(num.doubleValue());
            case TAG_BYTE_ARRAY:
                return cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagByteArray")
                        .getConstructor(byte[].class).newInstance((Object) ((NbtByteArray) el).getByteArray());
            case TAG_STRING:
                return cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagString")
                        .getConstructor(String.class).newInstance(((NbtString) el).asString());
            case TAG_LIST: {
                NbtList list = (NbtList) el;
                Object out = cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagList")
                        .getConstructor().newInstance();
                Method append = out.getClass().getMethod("appendTag",
                        cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTBase"));
                for (int i = 0; i < list.size(); i++) {
                    Object e = convert1211To1710(list.get(i), compoundCl);
                    if (e != null) append.invoke(out, e);
                }
                return out;
            }
            case TAG_COMPOUND: {
                NbtCompound c = (NbtCompound) el;
                Object out = compoundCl.getConstructor().newInstance();
                Method setTag = out.getClass().getMethod("setTag", String.class,
                        cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTBase"));
                for (String key : c.getKeys()) {
                    NbtElement v = c.get(key);
                    if (v == null) continue;
                    Object e = convert1211To1710(v, compoundCl);
                    if (e != null) setTag.invoke(out, key, e);
                }
                return out;
            }
            case TAG_INT_ARRAY:
                return cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagIntArray")
                        .getConstructor(int[].class).newInstance((Object) ((NbtIntArray) el).getIntArray());
            case TAG_LONG_ARRAY:
                // The 1.7.10 layer jar has NO NBTTagLongArray class (verified by javap), so a
                // TAG_Long_Array cannot be represented on the 1.7.10 side. Fail loudly instead of
                // silently dropping data.
                throw new UnsupportedOperationException(
                        "1.7.10 layer has no NBTTagLongArray; cannot convert TAG_Long_Array");
            default:
                throw new IllegalArgumentException("unknown 1.21.1 NBT tag type " + type);
        }
    }

    // ================================================================== NBT <-> bytes (1.7.10)

    /** Serialise a 1.7.10 NBTTagCompound to uncompressed NBT bytes (CompressedStreamTools.write). */
    public static byte[] write1710(Object nbt1710) {
        lastError = null;
        try {
            ClassLoader cl = PhantomBridge.phantomCL;
            Class<?> cst = cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.CompressedStreamTools");
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            cst.getMethod("write", cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagCompound"),
                    java.io.DataOutput.class).invoke(null, nbt1710, new java.io.DataOutputStream(bos));
            return bos.toByteArray();
        } catch (Throwable t) {
            lastError = t;
            return null;
        }
    }

    /** Parse uncompressed 1.7.10 NBT bytes into an NBTTagCompound (CompressedStreamTools.read). */
    public static Object read1710(byte[] bytes) {
        lastError = null;
        try {
            ClassLoader cl = PhantomBridge.phantomCL;
            Class<?> cst = cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.CompressedStreamTools");
            // The layer declares read(DataInputStream) (NOT DataInput), so load the exact signature.
            return cst.getMethod("read", java.io.DataInputStream.class)
                    .invoke(null, new java.io.DataInputStream(new java.io.ByteArrayInputStream(bytes)));
        } catch (Throwable t) {
            lastError = t;
            return null;
        }
    }

    // ================================================================== ItemStack 1.7.10 -> 1.21.1

    /** Convert a 1.7.10 ItemStack (phantom CL object) into a host ItemStack (proxy item + custom_data). */
    public static ItemStack stackTo1211(Object stack1710) {
        lastError = null;
        if (stack1710 == null) return ItemStack.EMPTY;
        try {
            ClassLoader cl = PhantomBridge.phantomCL;
            Object item = stack1710.getClass().getMethod("getItem").invoke(stack1710);
            if (item == null) return ItemStack.EMPTY;
            int count = ((Number) stack1710.getClass().getField("stackSize").get(stack1710)).intValue();
            int damage = ((Number) stack1710.getClass().getMethod("getItemDamage").invoke(stack1710)).intValue();
            Object tag = stack1710.getClass().getMethod("getTagCompound").invoke(stack1710);
            String name = null;
            try {
                Object reg = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item").getField("itemRegistry").get(null);
                Object nm = reg.getClass().getMethod("getNameForObject", Object.class).invoke(reg, item);
                if (nm != null) name = String.valueOf(nm);
            } catch (Throwable ignore) { }
            net.minecraft.item.Item hostItem = resolveHostItem(name, item);
            if (hostItem == null) {
                lastError = new IllegalStateException("no 1.21.1 item for 1.7.10 item name=" + name);
                return ItemStack.EMPTY;
            }
            if (Boolean.parseBoolean(System.getProperty("phantom.breakNbtRoundtrip", "false"))) {
                // BREAK-PROOF: pretend the 1.7.10 stack carried no tag and no damage metadata, so
                // the round-trip check (owner/tier/MtnDmg in custom_data) goes RED. Default is OFF.
                tag = null;
                damage = 0;
            }
            ItemStack host = new ItemStack(hostItem, Math.max(1, count));
            NbtCompound custom = new NbtCompound();
            if (tag != null) {
                NbtCompound conv = to1211(tag);
                if (conv != null) {
                    for (String k : conv.getKeys()) {
                        NbtElement e = conv.get(k);
                        if (e != null) custom.put(k, e);
                    }
                }
            }
            if (damage != 0) custom.putInt(KEY_DAMAGE, damage);
            if (name != null) custom.putString(KEY_SOURCE, name);
            if (!custom.getKeys().isEmpty()) {
                host.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(custom));
            }
            return host;
        } catch (Throwable t) {
            lastError = t;
            return ItemStack.EMPTY;
        }
    }

    private static net.minecraft.item.Item resolveHostItem(String name, Object item1710) {
        if (name != null) {
            net.minecraft.item.Item direct = net.minecraft.registry.Registries.ITEM.get(
                    net.minecraft.util.Identifier.tryParse(name));
            if (direct != null) return direct;
            // fall back: sanitized proxy id (matches how capture sanitizes names)
            String[] sp = name.split(":", 2);
            String modid = PhantomBridge.sanitizePublic(sp.length == 2 ? sp[0] : "minecraft");
            String shortName = PhantomBridge.sanitizePublic(sp.length == 2 ? sp[1] : name);
            net.minecraft.item.Item prox = net.minecraft.registry.Registries.ITEM.get(
                    net.minecraft.util.Identifier.tryParse(modid + ":" + shortName));
            if (prox != null) return prox;
            // vanilla item whose 1.7.10 name differs only by alias? try the raw 1.7.10 lookup
            if (name.startsWith("minecraft:")) {
                net.minecraft.item.Item v = net.minecraft.registry.Registries.ITEM.get(
                        net.minecraft.util.Identifier.tryParse(name));
                if (v != null) return v;
            }
        }
        return null;
    }

    // ================================================================== ItemStack 1.21.1 -> 1.7.10

    /** Convert a host ItemStack back into a 1.7.10 ItemStack (phantom CL object). */
    public static Object stackTo1710(ItemStack host) {
        lastError = null;
        if (host == null || host.isEmpty()) return null;
        try {
            ClassLoader cl = PhantomBridge.phantomCL;
            net.minecraft.util.Identifier id = net.minecraft.registry.Registries.ITEM.getId(host.getItem());
            Object item1710 = resolve1710Item(cl, id.toString(), host.getCount());
            if (item1710 == null) {
                lastError = new IllegalStateException("no 1.7.10 item for 1.21.1 id " + id);
                return null;
            }
            int count = host.getCount();
            int damage = 0;
            NbtCompound custom = null;
            NbtComponent nc = host.get(DataComponentTypes.CUSTOM_DATA);
            if (nc != null) custom = nc.copyNbt();
            Object tag1710 = null;
            if (custom != null) {
                if (custom.contains(KEY_DAMAGE)) damage = custom.getInt(KEY_DAMAGE);
                NbtCompound clean = custom.copy();
                clean.remove(KEY_DAMAGE);
                clean.remove(KEY_SOURCE);
                if (!clean.getKeys().isEmpty()) tag1710 = to1710(clean);
            }
            Class<?> itemCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item");
            Class<?> stackCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.ItemStack");
            Object stack = stackCl.getConstructor(itemCl, int.class, int.class).newInstance(item1710, count, damage);
            if (tag1710 != null) {
                stackCl.getMethod("setTagCompound",
                        cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagCompound")).invoke(stack, tag1710);
            }
            return stack;
        } catch (Throwable t) {
            lastError = t;
            return null;
        }
    }

    private static Object resolve1710Item(ClassLoader cl, String hostId, int count) {
        try {
            Class<?> itemCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item");
            Object reg = itemCl.getField("itemRegistry").get(null);
            Object item = reg.getClass().getMethod("getObject", String.class).invoke(reg, hostId);
            if (item != null) return item;
            // case-sanitized (IronChest -> ironchest) — proxy id is sanitized, 1.7.10 registry is not
            String[] sp = hostId.split(":", 2);
            if (sp.length == 2) {
                Object direct = null;
                try { direct = reg.getClass().getMethod("getObject", Object.class).invoke(reg, hostId); } catch (Throwable ignore) { }
                if (direct != null) return direct;
            }
            // numeric id from captured facts (proxy item id matches the 1.7.10 registry id)
            int numeric = PhantomBridge.proxyItemNumericId(hostId);
            if (numeric >= 0) {
                Object byId = itemCl.getMethod("getItemById", int.class).invoke(null, numeric);
                if (byId != null) return byId;
            }
            return null;
        } catch (Throwable t) {
            lastError = t;
            return null;
        }
    }
}
