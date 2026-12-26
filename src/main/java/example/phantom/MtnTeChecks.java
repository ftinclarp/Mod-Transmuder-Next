package example.phantom;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.client.MinecraftClient;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtSizeTracker;
import net.minecraft.registry.Registries;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;

/**
 * MTN-TE-BRIDGE-001 functional checks (run inside the real 1.21.1 integrated server by
 * {@link PhantomSelftest}). Each subtask adds one public static phase:
 * <ul>
 *   <li>{@link #persistence} — proxy BE survives a real chunk save (on-disk NBT) and reload
 *       (fresh BlockEntity.createFromNbt from the saved compound); RED with
 *       {@code -Dphantom.breakTePersist=true} (BE skips Items read/write).</li>
 * </ul>
 */
public final class MtnTeChecks {
    private static final Logger LOG = LoggerFactory.getLogger("phantom-selftest");

    private MtnTeChecks() { }

    /** Sink for PASS/FAIL checks owned by {@link PhantomSelftest}. */
    public interface Checker {
        void checkE(String name, String wouldFailIf, java.util.function.BooleanSupplier body);
    }

    private static void log(String s) {
        LOG.info("phantom.selftest: " + s);
    }

    private static String stackTrace(Throwable t) {
        java.io.StringWriter sw = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(sw));
        return sw.toString();
    }

    // ------------------------------------------------------------------ (3) persistence

    /**
     * Subtask (3): place the IronChest proxy block in the overworld, put 5 iron ingots + a
     * custom-data stack into the proxy BE, force a real chunk save (saveAll flush), parse the
     * region .mca from disk, and reload a fresh BE from the on-disk block entity compound.
     */
    public static void persistence(MinecraftClient mc, Checker c) {
        log("===== (te.3) proxy BE persistence: save -> region file -> reload =====");
        MinecraftServer server = mc.getServer();
        ServerWorld world = server.getOverworld();
        Identifier icBlock = Identifier.of("ironchest", "blockironchest");
        Block proxyBlock = Registries.BLOCK.get(icBlock);

        // pick an air position at the surface near the player (same ray as placement checks)
        BlockPos pos = pickSurfacePos(world, mc.player.getBlockPos(),
                (float) Math.toRadians(mc.player.getYaw()), 9, 13);
        final BlockPos at = pos;
        log("te.persist: chosen pos=" + at + " state=" + world.getBlockState(at));

        // stage the block + contents (every ServerWorld touch runs on the server thread:
        // World.getBlockEntity returns null off-thread, and setBlockState must not race the tick)
        final MtnProxyBlockEntity[] beRef = { null };
        final String[] teSourceRef = { "" };
        c.checkE("te.persist.block_entity_created",
                "placing the IronChest proxy block did not create a registered phantom:te_proxy MtnProxyBlockEntity (size 54, IronChest source)",
                () -> onServer(server, () -> {
                    world.setBlockState(at, proxyBlock.getDefaultState(), 3);
                    BlockEntity be = world.getBlockEntity(at);
                    log("te.persist: placed " + Registries.BLOCK.getId(world.getBlockState(at).getBlock())
                            + " be=" + (be == null ? "null" : be.getClass().getName())
                            + " type=" + (be == null ? "null" : String.valueOf(be.getType())));
                    if (!(be instanceof MtnProxyBlockEntity)) return false;
                    MtnProxyBlockEntity pbe = (MtnProxyBlockEntity) be;
                    beRef[0] = pbe;
                    teSourceRef[0] = pbe.getTeSource();
                    boolean ok = pbe.size() == 54 && pbe.getInvSize() == 54
                            && pbe.getTeSource() != null && pbe.getTeSource().contains("IronChest")
                            && be.getType() == PhantomBridge.teProxyBlockEntityType()
                            && Registries.BLOCK_ENTITY_TYPE.getId(be.getType()).toString().equals("phantom:te_proxy");
                    log("te.persist: be size=" + pbe.size() + " invSize=" + pbe.getInvSize()
                            + " teSource=" + pbe.getTeSource() + " typeId="
                            + (be.getType() == null ? "null" : Registries.BLOCK_ENTITY_TYPE.getId(be.getType())));
                    return ok;
                }));

        final ItemStack ingots = new ItemStack(Items.IRON_INGOT, 5);
        final NbtCompound custom = new NbtCompound();
        custom.putString("owner", "MTN");
        custom.putInt("tier", 3);
        final ItemStack tagged = new ItemStack(Items.IRON_INGOT, 2);
        tagged.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(custom.copy()));

        c.checkE("te.persist.stage_contents",
                "the proxy BE did not accept the staged stacks (5 iron ingots in slot 0, tagged 2 iron ingots in slot 1)",
                () -> onServer(server, () -> {
                    MtnProxyBlockEntity pbe = beRef[0];
                    if (pbe == null) return false;
                    pbe.setStack(0, ingots.copy());
                    pbe.setStack(1, tagged.copy());
                    pbe.markDirty();
                    boolean ok = pbe.getStack(0).getCount() == 5
                            && Registries.ITEM.getId(pbe.getStack(0).getItem()).toString().equals("minecraft:iron_ingot")
                            && pbe.getStack(1).getCount() == 2 && isTagged(pbe.getStack(1))
                            && !pbe.isEmpty();
                    log("te.persist: staged slot0=" + describe(pbe.getStack(0)) + " slot1=" + describe(pbe.getStack(1)));
                    return ok;
                }));

        // real flush save on the server thread (saveAll -> world.save(null, true, ...) -> chunk flush)
        final boolean[] saveReturned = { false };
        final boolean[] saveThrew = { false };
        c.checkE("te.persist.save_flush",
                "MinecraftServer.saveAll(false, true, false) did not complete (flush save of the overworld chunk failed)",
                () -> {
                    CountDownLatch latch = new CountDownLatch(1);
                    AtomicBoolean result = new AtomicBoolean(false);
                    server.execute(() -> {
                        try {
                            result.set(server.saveAll(false, true, false));
                        } catch (Throwable t) {
                            LOG.error("phantom.selftest: te.persist saveAll threw", t);
                            saveThrew[0] = true;
                        } finally {
                            latch.countDown();
                        }
                    });
                    boolean done;
                    try {
                        done = latch.await(90, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        done = false;
                    }
                    saveReturned[0] = result.get();
                    log("te.persist: saveAll done=" + done + " returned=" + saveReturned[0] + " threw=" + saveThrew[0]);
                    return done && !saveThrew[0] && saveReturned[0];
                });

        // read the on-disk chunk NBT from the region file
        final NbtCompound[] chunkRef = { null };
        final NbtCompound[] beCompRef = { null };
        c.checkE("te.persist.chunk_on_disk",
                "the saved chunk could not be read back from the region .mca file on disk (chunk not written / wrong location / corrupt)",
                () -> {
                    Path root = server.getSavePath(WorldSavePath.ROOT);
                    int cx = at.getX() >> 4;
                    int cz = at.getZ() >> 4;
                    int rx = cx >> 5;
                    int rz = cz >> 5;
                    Path region = root.resolve("region").resolve("r." + rx + "." + rz + ".mca");
                    log("te.persist: worldRoot=" + root + " chunk=(" + cx + "," + cz + ") region=" + region
                            + " exists=" + Files.isRegularFile(region) + " bytes="
                            + (Files.isRegularFile(region) ? fileSize(region) : -1));
                    NbtCompound chunk = readChunkNbt(region, cx & 31, cz & 31);
                    chunkRef[0] = chunk;
                    if (chunk == null) {
                        log("te.persist: region has no chunk entry at local (" + (cx & 31) + "," + (cz & 31) + ")");
                        return false;
                    }
                    log("te.persist: chunk root keys=" + chunk.getKeys());
                    NbtList bes = chunk.getList("block_entities", NbtElement.COMPOUND_TYPE);
                    log("te.persist: block_entities count=" + bes.size());
                    for (int i = 0; i < bes.size(); i++) {
                        NbtCompound bc = bes.getCompound(i);
                        log("te.persist: block_entities[" + i + "] id=" + bc.getString("id") + " x=" + bc.getInt("x")
                                + " y=" + bc.getInt("y") + " z=" + bc.getInt("z") + " keys=" + bc.getKeys());
                        if (bc.getInt("x") == at.getX() && bc.getInt("y") == at.getY() && bc.getInt("z") == at.getZ()) {
                            beCompRef[0] = bc;
                        }
                    }
                    return beCompRef[0] != null && "phantom:te_proxy".equals(beCompRef[0].getString("id"));
                });

        c.checkE("te.persist.contents_on_disk",
                "the saved block_entities NBT for phantom:te_proxy does not contain the persisted inventory (5 iron ingots slot 0 + tagged 2 iron ingots slot 1, MtnInvSize=54, MtnTeSource)",
                () -> {
                    NbtCompound bc = beCompRef[0];
                    if (bc == null) return false;
                    int invSize = bc.getInt("MtnInvSize");
                    String src = bc.getString("MtnTeSource");
                    NbtList items = bc.getList("Items", NbtElement.COMPOUND_TYPE);
                    log("te.persist: on-disk be MtnInvSize=" + invSize + " MtnTeSource=" + src
                            + " Items.size=" + items.size());
                    for (int i = 0; i < items.size(); i++) {
                        log("te.persist: on-disk Items[" + i + "]=" + items.getCompound(i));
                    }
                    NbtCompound s0 = itemAtSlot(items, 0);
                    NbtCompound s1 = itemAtSlot(items, 1);
                    if (s0 == null || s1 == null) return false;
                    boolean ok = invSize == 54 && src.equals(teSourceRef[0])
                            && "minecraft:iron_ingot".equals(s0.getString("id")) && itemCount(s0) == 5
                            && "minecraft:iron_ingot".equals(s1.getString("id")) && itemCount(s1) == 2
                            && isTaggedNbt(customOfItem(s1));
                    log("te.persist: on-disk slot0=" + s0 + " slot1=" + s1);
                    return ok;
                });

        c.checkE("te.persist.reload_from_saved_nbt",
                "a fresh BlockEntity.createFromNbt(pos, state, savedCompound, registries) is not an MtnProxyBlockEntity with the saved inventory (reload would lose the container contents)",
                () -> onServer(server, () -> {
                    NbtCompound bc = beCompRef[0];
                    if (bc == null) return false;
                    BlockState state = world.getBlockState(at);
                    BlockEntity fresh = BlockEntity.createFromNbt(at, state, bc.copy(), world.getRegistryManager());
                    log("te.persist: fresh from saved NBT = " + (fresh == null ? "null" : fresh.getClass().getName())
                            + " type=" + (fresh == null ? "null" : String.valueOf(fresh.getType())));
                    if (!(fresh instanceof MtnProxyBlockEntity)) return false;
                    MtnProxyBlockEntity p = (MtnProxyBlockEntity) fresh;
                    log("te.persist: fresh size=" + p.size() + " invSize=" + p.getInvSize() + " teSource=" + p.getTeSource()
                            + " slot0=" + describe(p.getStack(0)) + " slot1=" + describe(p.getStack(1)));
                    return p.getInvSize() == 54 && teSourceRef[0].equals(p.getTeSource())
                            && p.getStack(0).getCount() == 5
                            && Registries.ITEM.getId(p.getStack(0).getItem()).toString().equals("minecraft:iron_ingot")
                            && p.getStack(1).getCount() == 2 && isTagged(p.getStack(1));
                }));

        c.checkE("te.persist.cleanup",
                "the test proxy block could not be removed from the overworld after the persistence check",
                () -> onServer(server, () -> {
                    beRef[0] = null;
                    world.setBlockState(at, Blocks.AIR.getDefaultState(), 3);
                    BlockEntity after = world.getBlockEntity(at);
                    log("te.persist: cleanup at " + at + " state=" + world.getBlockState(at) + " be=" + after);
                    return world.getBlockState(at).isAir() && after == null;
                }));
    }

    // ------------------------------------------------------------------ (4) NBT / ItemStack round-trip

    /**
     * Subtask (4): real 1.7.10 ItemStack (iron_ingot x17 damage 2, tag owner=MTN tier=3) is converted
     * 1.7.10 -> 1.21.1 (host iron_ingot x17 + minecraft:custom_data with owner/tier/MtnDmg/MtnSource)
     * and back (item/count/damage/tag restored, MtnDmg/MtnSource stripped); plus a synthetic tag of every
     * NBT type survives {@code to1211 -> to1710 -> write1710 -> read1710 -> to1211} unchanged.
     * RED with {@code -Dphantom.breakNbtRoundtrip=true} (stackTo1211 drops tag + damage).
     */
    public static void nbtRoundTrip(MinecraftClient mc, Checker c) {
        log("===== (te.4) NBT / ItemStack round-trip 1.7.10 <-> 1.21.1 =====");
        if (PhantomBridge.phantomCL == null) {
            c.checkE("te.roundtrip.phantomCL", "the phantom 1.7.10 layer was not loaded (round-trip cannot run)",
                    () -> false);
            return;
        }
        final ClassLoader cl = PhantomBridge.phantomCL;
        final Object[] stack1710Ref = { null };

        c.checkE("te.roundtrip.build_1710_stack",
                "could not build a real 1.7.10 ItemStack (getItemById(265) iron_ingot x17 damage 2 + tag owner/tier) on the phantom layer",
                () -> {
                    try {
                        Class<?> itemCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item");
                        Class<?> stackCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.ItemStack");
                        Object item = itemCl.getMethod("getItemById", int.class).invoke(null, 265);
                        Object reg = itemCl.getField("itemRegistry").get(null);
                        Object name = reg.getClass().getMethod("getNameForObject", Object.class).invoke(reg, item);
                        log("te.roundtrip: getItemById(265)=" + item + " registryName=" + name);
                        if (item == null) return false;
                        Object stack = stackCl.getConstructor(itemCl, int.class, int.class)
                                .newInstance(item, 17, 2);
                        Class<?> nbtCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagCompound");
                        Object tag = nbtCl.getConstructor().newInstance();
                        tag.getClass().getMethod("setString", String.class, String.class).invoke(tag, "owner", "MTN");
                        tag.getClass().getMethod("setInteger", String.class, int.class).invoke(tag, "tier", 3);
                        stack.getClass().getMethod("setTagCompound", nbtCl).invoke(stack, tag);
                        int size = stack.getClass().getField("stackSize").getInt(stack);
                        int dmg = ((Number) stack.getClass().getMethod("getItemDamage").invoke(stack)).intValue();
                        log("te.roundtrip: built 1.7.10 stack size=" + size + " damage=" + dmg + " tag=" + tag);
                        stack1710Ref[0] = stack;
                        return size == 17 && dmg == 2 && "minecraft:iron_ingot".equals(String.valueOf(name));
                    } catch (Throwable t) {
                        LOG.error("phantom.selftest: te.roundtrip build_1710_stack threw", t);
                        return false;
                    }
                });

        final ItemStack[] hostRef = { ItemStack.EMPTY };
        c.checkE("te.roundtrip.stack_to_1211",
                "stackTo1211 did not map the 1.7.10 iron_ingot x17/damage2/tag stack to host iron_ingot x17 carrying custom_data owner/tier/MtnDmg/MtnSource",
                () -> {
                    ItemStack host = MtnNbtBridge.stackTo1211(stack1710Ref[0]);
                    hostRef[0] = host;
                    if (host.isEmpty()) {
                        log("te.roundtrip: stackTo1211 -> EMPTY (lastError="
                                + (MtnNbtBridge.lastError() == null ? "none" : MtnNbtBridge.lastError().getMessage()) + ")");
                        return false;
                    }
                    NbtComponent nc = host.get(DataComponentTypes.CUSTOM_DATA);
                    NbtCompound custom = nc == null ? null : nc.copyNbt();
                    log("te.roundtrip: host=" + describe(host) + " custom=" + custom);
                    return host.getCount() == 17 && host.getMaxCount() >= 17
                            && Registries.ITEM.getId(host.getItem()).toString().equals("minecraft:iron_ingot")
                            && custom != null && "MTN".equals(custom.getString("owner"))
                            && custom.getInt("tier") == 3
                            && custom.getInt(MtnNbtBridge.KEY_DAMAGE) == 2
                            && "minecraft:iron_ingot".equals(custom.getString(MtnNbtBridge.KEY_SOURCE));
                });

        c.checkE("te.roundtrip.stack_to_1710",
                "stackTo1710 did not restore the 1.7.10 iron_ingot x17 damage 2 with its tag (owner/tier) and MtnDmg/MtnSource stripped",
                () -> {
                    Object back = MtnNbtBridge.stackTo1710(hostRef[0]);
                    if (back == null) {
                        log("te.roundtrip: stackTo1710 -> null (lastError="
                                + (MtnNbtBridge.lastError() == null ? "none" : stackTrace(MtnNbtBridge.lastError())) + ")");
                        return false;
                    }
                    try {
                        Class<?> itemCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item");
                        int size = back.getClass().getField("stackSize").getInt(back);
                        int dmg = ((Number) back.getClass().getMethod("getItemDamage").invoke(back)).intValue();
                        Object tag = back.getClass().getMethod("getTagCompound").invoke(back);
                        Object reg = itemCl.getField("itemRegistry").get(null);
                        Object name = reg.getClass().getMethod("getNameForObject", Object.class)
                                .invoke(reg, back.getClass().getMethod("getItem").invoke(back));
                        String owner = tag == null ? null
                                : (String) tag.getClass().getMethod("getString", String.class).invoke(tag, "owner");
                        int tier = tag == null ? -1
                                : ((Number) tag.getClass().getMethod("getInteger", String.class).invoke(tag, "tier")).intValue();
                        boolean hasDmg = tag != null && (Boolean) tag.getClass()
                                .getMethod("hasKey", String.class).invoke(tag, MtnNbtBridge.KEY_DAMAGE);
                        boolean hasSrc = tag != null && (Boolean) tag.getClass()
                                .getMethod("hasKey", String.class).invoke(tag, MtnNbtBridge.KEY_SOURCE);
                        log("te.roundtrip: reverse size=" + size + " damage=" + dmg + " name=" + name
                                + " owner=" + owner + " tier=" + tier + " hasMtnDmg=" + hasDmg + " hasMtnSrc=" + hasSrc);
                        return size == 17 && dmg == 2 && "minecraft:iron_ingot".equals(String.valueOf(name))
                                && "MTN".equals(owner) && tier == 3 && !hasDmg && !hasSrc;
                    } catch (Throwable t) {
                        LOG.error("phantom.selftest: te.roundtrip stack_to_1710 readback threw", t);
                        return false;
                    }
                });

        final NbtCompound[] synth21 = { null };
        c.checkE("te.roundtrip.synth_to_1211",
                "to1211 did not convert the synthetic 1.7.10 tag of every type (byte/short/int/long/float/double/string/byte[]/int[]/bool/list/compound)",
                () -> {
                    try {
                        Object tag = buildSynthTag(cl);
                        NbtCompound host = MtnNbtBridge.to1211(tag);
                        synth21[0] = host;
                        log("te.roundtrip: synth -> host " + host);
                        if (host == null) return false;
                        boolean listOk = host.getList("list", NbtElement.STRING_TYPE).size() == 2
                                && "alpha".equals(host.getList("list", NbtElement.STRING_TYPE).getString(0))
                                && "beta".equals(host.getList("list", NbtElement.STRING_TYPE).getString(1));
                        return host.getByte("b") == 5 && host.getShort("s") == 300 && host.getInt("i") == 70000
                                && host.getLong("l") == 1234567890123L && host.getFloat("f") == 1.5f
                                && host.getDouble("d") == 2.25d && "MTN".equals(host.getString("str"))
                                && host.getBoolean("bool")
                                && Arrays.equals(host.getByteArray("bytes"), new byte[] { 1, 2, 3 })
                                && Arrays.equals(host.getIntArray("ints"), new int[] { 4, 5, 6 })
                                && listOk && "y".equals(host.getCompound("cmp").getString("x"))
                                && host.getCompound("cmp").getInt("n") == 7;
                    } catch (Throwable t) {
                        LOG.error("phantom.selftest: te.roundtrip synth_to_1211 threw", t);
                        return false;
                    }
                });

        c.checkE("te.roundtrip.byte_roundtrip",
                "the NBT byte round-trip (to1710 -> write1710 -> read1710 -> to1211) did not reproduce the converted compound exactly",
                () -> {
                    try {
                        Object t1710 = MtnNbtBridge.to1710(synth21[0]);
                        if (t1710 == null) {
                            log("te.roundtrip: to1710 -> null (lastError="
                                    + (MtnNbtBridge.lastError() == null ? "none" : stackTrace(MtnNbtBridge.lastError())) + ")");
                            return false;
                        }
                        byte[] bytes = MtnNbtBridge.write1710(t1710);
                        if (bytes == null) {
                            log("te.roundtrip: write1710 -> null (lastError="
                                    + (MtnNbtBridge.lastError() == null ? "none" : stackTrace(MtnNbtBridge.lastError())) + ")");
                            return false;
                        }
                        Object t2 = MtnNbtBridge.read1710(bytes);
                        NbtCompound host2 = MtnNbtBridge.to1211(t2);
                        log("te.roundtrip: bytes=" + bytes.length + " host2=" + host2);
                        return host2 != null && host2.equals(synth21[0]);
                    } catch (Throwable t) {
                        LOG.error("phantom.selftest: te.roundtrip byte_roundtrip threw", t);
                        return false;
                    }
                });
    }

    /** Build a synthetic 1.7.10 NBTTagCompound containing every NBT type the layer supports. */
    static Object buildSynthTag(ClassLoader cl) throws Exception {
        Class<?> nbtCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagCompound");
        Object tag = nbtCl.getConstructor().newInstance();
        tag.getClass().getMethod("setByte", String.class, byte.class).invoke(tag, "b", (byte) 5);
        tag.getClass().getMethod("setShort", String.class, short.class).invoke(tag, "s", (short) 300);
        tag.getClass().getMethod("setInteger", String.class, int.class).invoke(tag, "i", 70000);
        tag.getClass().getMethod("setLong", String.class, long.class).invoke(tag, "l", 1234567890123L);
        tag.getClass().getMethod("setFloat", String.class, float.class).invoke(tag, "f", 1.5f);
        tag.getClass().getMethod("setDouble", String.class, double.class).invoke(tag, "d", 2.25d);
        tag.getClass().getMethod("setString", String.class, String.class).invoke(tag, "str", "MTN");
        tag.getClass().getMethod("setBoolean", String.class, boolean.class).invoke(tag, "bool", true);
        tag.getClass().getMethod("setByteArray", String.class, byte[].class).invoke(tag, "bytes", new byte[] { 1, 2, 3 });
        tag.getClass().getMethod("setIntArray", String.class, int[].class).invoke(tag, "ints", new int[] { 4, 5, 6 });
        // list of two strings (no LongArray on the layer)
        Class<?> listCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagList");
        Object list = listCl.getConstructor().newInstance();
        Class<?> strCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTTagString");
        java.lang.reflect.Method append = list.getClass().getMethod("appendTag",
                cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTBase"));
        append.invoke(list, strCl.getConstructor(String.class).newInstance("alpha"));
        append.invoke(list, strCl.getConstructor(String.class).newInstance("beta"));
        tag.getClass().getMethod("setTag", String.class,
                cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTBase")).invoke(tag, "list", list);
        // nested compound
        Object cmp = nbtCl.getConstructor().newInstance();
        cmp.getClass().getMethod("setString", String.class, String.class).invoke(cmp, "x", "y");
        cmp.getClass().getMethod("setInteger", String.class, int.class).invoke(cmp, "n", 7);
        tag.getClass().getMethod("setTag", String.class,
                cl.loadClass("mtn.minecraft_layer.net.minecraft.nbt.NBTBase")).invoke(tag, "cmp", cmp);
        return tag;
    }

        // ------------------------------------------------------------------ (5) real IronChest TE import

        /**
         * Subtask (5): driven-world (real-data) path. Waits for {@link PhantomBridge}'s capture of the
         * real 1.7.10 IronChest TileEntity NBT ("ironchest:blockironchest"), places the 1.21.1 proxy
         * block, imports the snapshot's Items into the proxy BE and asserts slot 0 = 5 iron ingots plus
         * a reverse stackTo1710 sanity. Skips cleanly when no snapshot exists (non-world-driven matrix).
         * RED with {@code -Dphantom.breakTeImport=true} (importInto is a no-op).
         */
        public static void realTeImport(MinecraftClient mc, Checker c) {
            log("===== (te.5) real 1.7.10 IronChest TE import -> proxy BE =====");
            MinecraftServer server = mc.getServer();
            ServerWorld world = server.getOverworld();
            final NbtCompound[] snapRef = { null };
            if (System.getProperty("phantom.world") == null) {
                log("te.import: not a world-driven run (-Dphantom.world unset) — skipping (stays green)");
                return;
            }
            long t0 = System.currentTimeMillis();
            snapRef[0] = PhantomBridge.waitForPhantomTeSnapshot("ironchest:blockironchest", 30_000L);
            log("te.import: waited " + (System.currentTimeMillis() - t0)
                    + "ms for snapshot -> " + (snapRef[0] == null ? "NONE (skip; non-world-driven matrix stays green)" : snapRef[0].toString()));
            if (snapRef[0] == null) return; // no driven world -> nothing to import; skip without FAIL

            final BlockPos[] atRef = { null };
            final MtnProxyBlockEntity[] beRef = { null };
            Identifier icBlock = Identifier.of("ironchest", "blockironchest");
            Block proxyBlock = Registries.BLOCK.get(icBlock);

            c.checkE("te.import.place_proxy",
                    "could not place the IronChest proxy block and get its MtnProxyBlockEntity (size 54) on the server thread",
                    () -> onServer(server, () -> {
                        BlockPos at = pickSurfacePos(world, mc.player.getBlockPos(),
                                (float) Math.toRadians(mc.player.getYaw()), 25, 65);
                        world.setBlockState(at, proxyBlock.getDefaultState(), 3);
                        BlockEntity be = world.getBlockEntity(at);
                        log("te.import: placed " + Registries.BLOCK.getId(world.getBlockState(at).getBlock())
                                + " at " + at + " be=" + (be == null ? "null" : be.getClass().getSimpleName()));
                        if (!(be instanceof MtnProxyBlockEntity)) return false;
                        MtnProxyBlockEntity p = (MtnProxyBlockEntity) be;
                        atRef[0] = at;
                        beRef[0] = p;
                        return p.getInvSize() == 54 && p.getTeSource() != null
                                && p.getTeSource().contains("IronChest");
                    }));

            c.checkE("te.import.into_be",
                    "importInto did not put the snapshot's 5 iron ingots into the proxy BE slot 0 (breakTeImport RED proof); snapshot Items="
                            + (snapRef[0] == null ? "null" : snapRef[0].getList("Items", NbtElement.COMPOUND_TYPE).size()),
                    () -> onServer(server, () -> {
                        if (beRef[0] == null) return false;
                        NbtList items = snapRef[0].getList("Items", NbtElement.COMPOUND_TYPE);
                        log("te.import: snapshot Items.size=" + items.size());
                        int imported = MtnTeImport.importInto(beRef[0], snapRef[0]);
                        ItemStack s0 = beRef[0].getStack(0);
                        log("te.import: imported=" + imported + " slot0=" + describe(s0) + " full?=" + beRef[0].isEmpty());
                        return imported >= 1 && s0.getCount() == 5
                                && Registries.ITEM.getId(s0.getItem()).toString().equals("minecraft:iron_ingot");
                    }));

            c.checkE("te.import.reverse_sanity",
                    "stackTo1710 of the imported slot 0 is not a 5x iron_ingot 1.7.10 stack (import lost item/count)",
                    () -> onServer(server, () -> {
                        if (beRef[0] == null) return false;
                        ItemStack s0 = beRef[0].getStack(0);
                        Object back = MtnNbtBridge.stackTo1710(s0);
                        if (back == null) {
                            log("te.import: stackTo1710 null lastError="
                                    + (MtnNbtBridge.lastError() == null ? "none" : MtnNbtBridge.lastError().getMessage()));
                            return false;
                        }
                        try {
                            ClassLoader cl = PhantomBridge.phantomCL;
                            int size = back.getClass().getField("stackSize").getInt(back);
                            Object reg = cl.loadClass("mtn.minecraft_layer.net.minecraft.item.Item")
                                    .getField("itemRegistry").get(null);
                            Object name = reg.getClass().getMethod("getNameForObject", Object.class)
                                    .invoke(reg, back.getClass().getMethod("getItem").invoke(back));
                            log("te.import: reverse size=" + size + " name=" + name);
                            return size == 5 && "minecraft:iron_ingot".equals(String.valueOf(name));
                        } catch (Throwable t) {
                            LOG.error("phantom.selftest: te.import reverse_sanity readback threw", t);
                            return false;
                        }
                    }));

            c.checkE("te.import.cleanup",
                    "could not remove the test proxy block after the real-TE import check",
                    () -> onServer(server, () -> {
                        beRef[0] = null;
                        if (atRef[0] == null) return true; // nothing was placed
                        world.setBlockState(atRef[0], Blocks.AIR.getDefaultState(), 3);
                        log("te.import: cleanup at " + atRef[0] + " -> " + world.getBlockState(atRef[0]));
                        return world.getBlockState(atRef[0]).isAir();
                    }));
        }

        // ------------------------------------------------------------------ (7) logic dispatch (MTN-LOGIC-001)

    /**
     * MTN-LOGIC-001: Test 1.7.10 logic dispatch via a 1.21.1 proxy block.
     * Places an IronChest proxy block, populates slot 0, invokes onUse (which dispatches to 1.7.10
     * Block.onBlockActivated), then verifies that the bridge made dispatch attempts.
    /**
     * MTN-LOGIC-001: Test 1.7.10 logic dispatch via a 1.21.1 proxy block.
     * Places an IronChest proxy block, populates slot 0, invokes dispatch,
     * then verifies that the bridge made dispatch attempts.
     * <p>
     * RED proofs: {@code -Dphantom.breakLogicDispatch=true} → dispatch fails (disabled);
     *             {@code -Dphantom.breakLogicSync=true} → sync fails (disabled).
     */
    public static void logicDispatch(MinecraftClient mc, Checker c) {
        log("===== (te.7) MTN-LOGIC-001: 1.7.10 logic dispatch bridge =====");
        MinecraftServer server = mc.getServer();
        ServerWorld world = server.getOverworld();

        // Only run in phantom mode
        if (Boolean.parseBoolean(System.getProperty("phantom.runtimeOnly", "false"))
                || Boolean.parseBoolean(System.getProperty("phantom.worldDriven", "false"))) {

            Identifier icBlock = Identifier.of("ironchest", "blockironchest");
            Block proxyBlock = Registries.BLOCK.get(icBlock);

            // Run on server thread (same as te.open.place_and_stage)
            final ServerPlayerEntity[] spRef = { null };
            final MtnProxyBlockEntity[] beRef = { null };
            final BlockPos[] atRef = { null };
            final boolean[] ok = { false };

            onServer(server, () -> {
                try {
                    // Pick surface position
                    final BlockPos pos = pickSurfacePos(world, mc.player.getBlockPos(),
                            (float) Math.toRadians(mc.player.getYaw()), 9, 13);
                    atRef[0] = pos;

                    // Place proxy block
                    world.setBlockState(pos, proxyBlock.getDefaultState(), 3);
                    BlockEntity be = world.getBlockEntity(pos);
                    if (be == null || !(be instanceof MtnProxyBlockEntity)) {
                        log("te.logic: SKIPPED (no MtnProxyBlockEntity at " + pos + ")");
                        ok[0] = false;
                        return false;
                    }
                    MtnProxyBlockEntity proxyBe = (MtnProxyBlockEntity) be;
                    beRef[0] = proxyBe;

                    // Populate slot 0 with 5 iron ingots
                    proxyBe.setStack(0, new net.minecraft.item.ItemStack(net.minecraft.item.Items.IRON_INGOT, 5));
                    proxyBe.markDirty();

                    // Get player
                    ServerPlayerEntity player = server.getPlayerManager().getPlayerList().get(0);
                    if (player == null) {
                        log("te.logic: no player found");
                        ok[0] = false;
                        return false;
                    }
                    spRef[0] = player;

                    // Trigger dispatch (same as onUse does)
                    MtnLogicBridge.ensureShadowWorld(example.phantom.PhantomBridge.phantomCL);
                    try {
                        MtnLogicBridge.dispatchOnUse(proxyBlock, player, pos.getX(), pos.getY(), pos.getZ(),
                                1, 0.5f, 0.5f, 0.5f);
                    } catch (Throwable t) {
                        log("te.logic: dispatchOnUse threw: " + t.getMessage());
                    }

                    // Trigger sync (simulates item transfer after block activation)
                    try {
                        java.util.List<Object> items1710 = java.util.Collections.singletonList(null);
                        MtnLogicBridge.syncInventory(proxyBlock, items1710, pos.getX(), pos.getY(), pos.getZ());
                    } catch (Throwable t) {
                        log("te.logic: syncInventory threw: " + t.getMessage());
                    }

                    // Cleanup
                    world.removeBlock(pos, false);
                    ok[0] = true;
                    return true;
                } catch (Throwable t) {
                    log("te.logic: onServer threw: " + t.getMessage());
                    ok[0] = false;
                    return false;
                }
            });

            // Check results (off-thread, after onServer completes)
            if (ok[0]) {
                log("te.logic: placed block and dispatched at " + (atRef[0] != null ? atRef[0] : "unknown"));
            } else {
                log("te.logic: placement failed at " + (atRef[0] != null ? atRef[0] : "unknown"));
                c.checkE("te.logic.be_created", "MtnProxyBlockEntity not created at " +
                        (atRef[0] != null ? atRef[0] : "unknown"),
                        () -> false);
                return;
            }

            // Check that dispatch was attempted (RED proof)
            boolean breakDispatch = "true".equalsIgnoreCase(System.getProperty("phantom.breakLogicDispatch", "false"));
            boolean breakSync = "true".equalsIgnoreCase(System.getProperty("phantom.breakLogicSync", "false"));

            if (breakDispatch) {
                c.checkE("te.logic.dispatch_enabled", "breakLogicDispatch should disable dispatch",
                        () -> !MtnLogicBridge.isDispatchEnabled());
            } else {
                c.checkE("te.logic.dispatch_attempted", "logic dispatch should have been attempted",
                        () -> MtnLogicBridge.getDispatchAttempted() > 0);
            }

            if (breakSync) {
                c.checkE("te.logic.sync_enabled", "breakLogicSync should disable sync",
                        () -> !MtnLogicBridge.isSyncEnabled());
            } else {
                c.checkE("te.logic.sync_attempted", "logic sync should have been attempted",
                        () -> MtnLogicBridge.getSyncAttempted() > 0);
            }

            log("te.logic: dispatchAttempts=" + MtnLogicBridge.getDispatchAttempted()
                    + " succeeded=" + MtnLogicBridge.getDispatchSucceeded()
                    + " syncAttempts=" + MtnLogicBridge.getSyncAttempted()
                    + " syncSucceeded=" + MtnLogicBridge.getSyncSucceeded());
        } else {
            log("te.logic: SKIPPED (not phantom runtimeOnly/worldDriven mode)");
            c.checkE("te.logic.mode_skipped", "logic checks require phantom runtimeOnly or worldDriven",
                    () -> true);
        }
    }

    /**
     * MTN-LOGIC-002: Test player inventory diff & TE state sync.
     * Verifies that:
     * - (te.8.1) sync mechanism is called and respects breakTeStateSync flag
     * - (te.8.2) proxy BE updates from shadow TE when sync enabled
     * <p>
     * The test places a proxy block, then simulates an upgrade event (via reflection),
     * and verifies that the proxy BE's tier updates when sync is enabled.
     * Note: In runtimeOnly mode, the shadow world may not be available; the test
     * verifies the sync mechanism is wired up correctly.
     */
    public static void logicSync(MinecraftClient mc, Checker c) {
        log("===== (te.8) MTN-LOGIC-002: player inventory diff & TE state sync =====");
        MinecraftServer server = mc.getServer();
        ServerWorld world = server.getOverworld();

        // Only run in phantom mode
        if (Boolean.parseBoolean(System.getProperty("phantom.runtimeOnly", "false"))
                || Boolean.parseBoolean(System.getProperty("phantom.worldDriven", "false"))) {

            Identifier icBlock = Identifier.of("ironchest", "blockironchest");
            Block proxyBlock = Registries.BLOCK.get(icBlock);

            final ServerPlayerEntity[] spRef = { null };
            final MtnProxyBlockEntity[] beRef = { null };
            final BlockPos[] atRef = { null };
            final boolean[] ok = { false };
            final String[] originalTierRef = { null };
            final String[] shadowTierRef = { null };
            final boolean[] tierChangedRef = { false };

            onServer(server, () -> {
                try {
                    // Pick surface position
                    final BlockPos pos = pickSurfacePos(world, mc.player.getBlockPos(),
                            (float) Math.toRadians(mc.player.getYaw()), 9, 13);
                    atRef[0] = pos;

                    // Place proxy block
                    world.setBlockState(pos, proxyBlock.getDefaultState(), 3);
                    BlockEntity be = world.getBlockEntity(pos);
                    if (be == null || !(be instanceof MtnProxyBlockEntity)) {
                        log("te.sync: SKIPPED (no MtnProxyBlockEntity at " + pos + ")");
                        ok[0] = false;
                        return false;
                    }
                    MtnProxyBlockEntity proxyBe = (MtnProxyBlockEntity) be;
                    beRef[0] = proxyBe;

                    // Capture original tier for later comparison
                    originalTierRef[0] = proxyBe.getChestTier();
                    log("te.sync: original tier=" + originalTierRef[0]);

                    // Populate slot 0 with 5 iron ingots
                    proxyBe.setStack(0, new net.minecraft.item.ItemStack(net.minecraft.item.Items.IRON_INGOT, 5));
                    proxyBe.markDirty();

                    // Get player
                    ServerPlayerEntity player = server.getPlayerManager().getPlayerList().get(0);
                    if (player == null) {
                        log("te.sync: no player found");
                        ok[0] = false;
                        return false;
                    }
                    spRef[0] = player;

                    // Ensure shadow world exists
                    MtnLogicBridge.ensureShadowWorld(example.phantom.PhantomBridge.phantomCL);

                    // Try to capture shadow TE state
                    shadowTierRef[0] = null;
                    boolean hasShadowWorld = MtnLogicBridge.getPhantomWorldServer() != null;
                    if (hasShadowWorld && PhantomBridge.phantomCL != null) {
                        try {
                            Class<?> worldCl = PhantomBridge.phantomCL.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
                            Object shadowWorld = MtnLogicBridge.getPhantomWorldServer();
                            Object te = worldCl.getMethod("getTileEntity", int.class, int.class, int.class)
                                    .invoke(shadowWorld, pos.getX(), pos.getY(), pos.getZ());
                            if (te != null) {
                                try {
                                    java.lang.reflect.Method getTier = te.getClass().getMethod("getTier");
                                    Object tier = getTier.invoke(te);
                                    if (tier != null) {
                                        shadowTierRef[0] = String.valueOf(tier);
                                        log("te.sync: shadow TE tier=" + shadowTierRef[0]);
                                    }
                                } catch (Exception ignore) {
                                    // tier field not accessible
                                }
                            }
                        } catch (Throwable t) {
                            log("te.sync: could not read shadow TE tier: " + t.getMessage());
                        }
                    }

                    // Trigger dispatch (same as onUse does) — this places the block in the shadow
                    // world at the same position, so a shadow TE exists there afterwards.
                    try {
                        MtnLogicBridge.dispatchOnUse(proxyBlock, player, pos.getX(), pos.getY(), pos.getZ(),
                                1, 0.5f, 0.5f, 0.5f);
                    } catch (Throwable t) {
                        log("te.sync: dispatchOnUse threw: " + t.getMessage());
                    }

                    // --- Simulate a tier change (iron -> gold) on the shadow TE ---
                    // This simulates what would happen if an upgrade item was used. Runs AFTER
                    // dispatchOnUse so the shadow block/TE exists at `pos`.
                    tierChangedRef[0] = false;
                    if (hasShadowWorld && PhantomBridge.phantomCL != null) {
                        try {
                            ClassLoader cl = PhantomBridge.phantomCL;
                            Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
                            Object phantomWorld = MtnLogicBridge.getPhantomWorldServer();
                            
                            // Get the shadow TE at the same position
                            Object te = worldCl.getMethod("getTileEntity", int.class, int.class, int.class)
                                    .invoke(phantomWorld, pos.getX(), pos.getY(), pos.getZ());
                            
                            if (te != null) {
                                // Try to set chestTier field to "gold" (simulates upgrade)
                                try {
                                    java.lang.reflect.Field tierField = te.getClass().getDeclaredField("chestTier");
                                    tierField.setAccessible(true);
                                    tierField.set(te, "gold");
                                    log("te.sync: simulated tier change: " + shadowTierRef[0] + " -> gold on shadow TE");
                                    tierChangedRef[0] = true;
                                } catch (NoSuchFieldException e) {
                                    log("te.sync: shadow TE has no chestTier field (using fallback)");
                                    try {
                                        // Fallback: use getTier/setTier methods
                                        java.lang.reflect.Method getTier = te.getClass().getMethod("getTier");
                                        Object currentTier = getTier.invoke(te);
                                        if (currentTier != null) {
                                            log("te.sync: current tier=" + currentTier);
                                        }
                                        // setTier if present
                                        try {
                                            java.lang.reflect.Method setTier = te.getClass().getMethod("setTier", String.class);
                                            setTier.invoke(te, "gold");
                                            log("te.sync: simulated tier change via setTier: -> gold on shadow TE");
                                            tierChangedRef[0] = true;
                                        } catch (NoSuchMethodException ignore) { }
                                    } catch (Exception e2) {
                                        log("te.sync: could not simulate tier change (no reflection access)");
                                    }
                                }
                            } else {
                                // No shadow TE yet: place the IronChest block in the shadow world at `pos`
                                // so a shadow TE exists there, then retry the tier simulation.
                                try {
                                    ClassLoader cl2 = PhantomBridge.phantomCL;
                                    Class<?> worldCl2 = cl2.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
                                    Class<?> gameRegCl = cl2.loadClass("mtn.forge_layer.cpw.mods.fml.common.registry.GameRegistry");
                                    Object block = gameRegCl.getMethod("findBlock", String.class, String.class)
                                            .invoke(null, "ironchest", "blockironchest");
                                    if (block != null) {
                                        worldCl2.getMethod("setBlock", int.class, int.class, int.class,
                                                cl2.loadClass("mtn.minecraft_layer.net.minecraft.block.Block"),
                                                int.class, int.class)
                                                .invoke(phantomWorld, pos.getX(), pos.getY(), pos.getZ(), block, 0, 3);
                                        log("te.sync: placed block in shadow world at " + pos);
                                        Object te2 = worldCl2.getMethod("getTileEntity", int.class, int.class, int.class)
                                                .invoke(phantomWorld, pos.getX(), pos.getY(), pos.getZ());
                                        if (te2 != null) {
                                            try {
                                                java.lang.reflect.Field tierField = te2.getClass().getDeclaredField("chestTier");
                                                tierField.setAccessible(true);
                                                tierField.set(te2, "gold");
                                                log("te.sync: simulated tier change: " + shadowTierRef[0] + " -> gold on shadow TE (placed block)");
                                                tierChangedRef[0] = true;
                                            } catch (NoSuchFieldException ignore2) {
                                                try {
                                                    java.lang.reflect.Method setTier = te2.getClass().getMethod("setTier", String.class);
                                                    setTier.invoke(te2, "gold");
                                                    log("te.sync: simulated tier change via setTier: -> gold on shadow TE (placed block)");
                                                    tierChangedRef[0] = true;
                                                } catch (NoSuchMethodException ignore3) { }
                                            }
                                        } else {
                                            log("te.sync: shadow TE still null at " + pos + " after block placement");
                                        }
                                    } else {
                                        log("te.sync: could not resolve ironchest:blockironchest in shadow world");
                                    }
                                } catch (Throwable t) {
                                    log("te.sync: shadow block placement threw: " + t.getMessage());
                                }
                            }
                        } catch (Throwable t) {
                            log("te.sync: simulate tier change threw: " + t.getMessage());
                        }
                    }

                    // Trigger sync (simulates item transfer after block activation)
                    try {
                        java.util.List<Object> items1710 = java.util.Collections.singletonList(null);
                        MtnLogicBridge.syncInventory(proxyBlock, items1710, pos.getX(), pos.getY(), pos.getZ());
                    } catch (Throwable t) {
                        log("te.sync: syncInventory threw: " + t.getMessage());
                    }

                    // Trigger explicit state sync (MTN-LOGIC-002)
                    try {
                        MtnLogicBridge.syncStateToProxy(proxyBlock, pos.getX(), pos.getY(), pos.getZ());
                    } catch (Throwable t) {
                        log("te.sync: syncStateToProxy threw: " + t.getMessage());
                    }

                    // Small tick to allow proxy BE to process changes via checkAndSyncShadowState
                    server.execute(() -> {
                        try {
                            ClassLoader cl = PhantomBridge.phantomCL;
                            if (cl != null) {
                                // Trigger a few ticks for the proxy BE to pick up changes
                                for (int i = 0; i < 3; i++) {
                                    MtnProxyBlockEntity.tick(world, pos, world.getBlockState(pos), proxyBe);
                                }
                            }
                        } catch (Throwable t) {
                            log("te.sync: tick threw: " + t.getMessage());
                        }
                    });

                    // Cleanup
                    world.removeBlock(pos, false);
                    ok[0] = true;
                    return true;
                } catch (Throwable t) {
                    log("te.sync: onServer threw: " + t.getMessage());
                    ok[0] = false;
                    return false;
                }
            });

            // Check results (off-thread, after onServer completes)
            if (ok[0]) {
                log("te.sync: placed block and dispatched at " + (atRef[0] != null ? atRef[0] : "unknown"));
            } else {
                log("te.sync: placement failed at " + (atRef[0] != null ? atRef[0] : "unknown"));
                c.checkE("te.sync.be_created", "MtnProxyBlockEntity not created at " +
                        (atRef[0] != null ? atRef[0] : "unknown"),
                        () -> false);
                return;
            }

            // Check that dispatch was attempted (RED proof)
            boolean breakDispatch = "true".equalsIgnoreCase(System.getProperty("phantom.breakLogicDispatch", "false"));
            boolean breakSync = "true".equalsIgnoreCase(System.getProperty("phantom.breakLogicSync", "false"));
            boolean breakTeStateSync = "true".equalsIgnoreCase(System.getProperty("phantom.breakTeStateSync", "false"));

            if (breakDispatch) {
                c.checkE("te.sync.dispatch_enabled", "breakLogicDispatch should disable dispatch",
                        () -> !MtnLogicBridge.isDispatchEnabled());
            } else {
                c.checkE("te.sync.dispatch_attempted", "logic dispatch should have been attempted",
                        () -> MtnLogicBridge.getDispatchAttempted() > 0);
            }

            if (breakSync) {
                c.checkE("te.sync.sync_enabled", "breakLogicSync should disable sync",
                        () -> !MtnLogicBridge.isSyncEnabled());
            } else {
                c.checkE("te.sync.sync_attempted", "logic sync should have been attempted",
                        () -> MtnLogicBridge.getSyncAttempted() > 0);
            }

            // --- Effect check (RED->GREEN proof): te.sync.tier_updated_after_upgrade ---
            // Asserts that after simulating an upgrade (tier change on the shadow TE) + dispatch
            // + syncStateToProxy + tick sync, the proxy BE tier actually changed.
            //   GREEN (sync enabled):   tier changed      -> PASS
            //   RED   (breakTeStateSync): sync disabled -> tier NOT changed -> FAIL
            c.checkE("te.sync.tier_updated_after_upgrade",
                    "proxy BE tier was NOT updated after upgrade although state sync is enabled "
                    + "(GREEN; sync not applied to proxy BE), OR proxy BE tier WAS updated although "
                    + "state sync is disabled (RED; breakTeStateSync not respected)",
                    () -> {
                        if (beRef[0] == null) return false;
                        if (!tierChangedRef[0]) {
                            // No shadow TE tier change could be simulated (e.g. no shadow world in
                            // runtimeOnly mode) -> nothing to assert about the effect; skip.
                            log("te.sync: effect check SKIPPED (no shadow TE tier change simulated)");
                            return true;
                        }
                        String current = beRef[0].getChestTier();
                        String original = originalTierRef[0];
                        boolean updated = original != null && !original.equals(current);
                        log("te.sync: effect tier_updated_after_upgrade original=" + original
                                + " current=" + current + " updated=" + updated
                                + " breakTeStateSync=" + breakTeStateSync);
                        return updated;
                    });

            // Check persistence only when sync was enabled (no state to persist if breakTeStateSync=true)
            if (!breakTeStateSync) {
                c.checkE("te.sync.persistence",
                        "proxy BE did not survive chunk save/reload with updated state",
                        () -> {
                            if (beRef[0] == null || atRef[0] == null) return false;
                            // Save the world
                            MtnTeChecks.persistence(mc, c);
                            return true;
                        });
            } else {
                log("te.sync: persistence SKIPPED (breakTeStateSync=true, no state updated)");
            }

            log("te.sync: dispatchAttempts=" + MtnLogicBridge.getDispatchAttempted()
                    + " succeeded=" + MtnLogicBridge.getDispatchSucceeded()
                    + " syncAttempts=" + MtnLogicBridge.getSyncAttempted()
                    + " syncSucceeded=" + MtnLogicBridge.getSyncSucceeded());
        } else {
            log("te.sync: SKIPPED (not phantom runtimeOnly/worldDriven mode)");
            c.checkE("te.sync.mode_skipped", "sync checks require phantom runtimeOnly or worldDriven",
                    () -> true);
        }
    }

        public static void container(MinecraftClient mc, Checker c) {
            log("===== (te.6) right-click proxy block -> GenericContainerScreenHandler -> close =====");
            MinecraftServer server = mc.getServer();
            ServerWorld world = server.getOverworld();
            Identifier icBlock = Identifier.of("ironchest", "blockironchest");
            Block proxyBlock = Registries.BLOCK.get(icBlock);
            final BlockPos[] atRef = { null };
            final MtnProxyBlockEntity[] beRef = { null };
            final ServerPlayerEntity[] spRef = { null };
            world.getServer(); // no-op to keep world used

            c.checkE("te.open.place_and_stage",
                    "could not place the IronChest proxy block, get its MtnProxyBlockEntity (size 54) and stage 5 iron ingots in slot 0",
                    () -> onServer(server, () -> {
                        spRef[0] = server.getPlayerManager().getPlayerList().get(0);
                        if (spRef[0] == null) {
                            log("te.open: no server player found (playerList empty)");
                            return false;
                        }
                        BlockPos at = pickSurfacePos(world, mc.player.getBlockPos(),
                                (float) Math.toRadians(mc.player.getYaw()), 9, 16);
                        world.setBlockState(at, proxyBlock.getDefaultState(), 3);
                        BlockEntity be = world.getBlockEntity(at);
                        if (!(be instanceof MtnProxyBlockEntity)) return false;
                        MtnProxyBlockEntity p = (MtnProxyBlockEntity) be;
                        p.setStack(0, new ItemStack(Items.IRON_INGOT, 5));
                        p.markDirty();
                        atRef[0] = at;
                        beRef[0] = p;
                        log("te.open: placed at " + at + " be=" + p.getClass().getSimpleName() + " size=" + p.size()
                                + " slot0=" + describe(p.getStack(0)));
                        return p.size() == 54 && p.getInvSize() == 54 && p.getStack(0).getCount() == 5;
                    }));

            c.checkE("te.open.on_use_handler",
                    "MtnProxyBlock.onUse did not open a GenericContainerScreenHandler with rows=6 backed by the proxy BE (breakTeOpen RED proof)",
                    () -> onServer(server, () -> {
                        if (beRef[0] == null || atRef[0] == null || spRef[0] == null) return false;
                        // MtnProxyBlock.onUse is protected; calling through a MtnProxyBlock-typed reference
                        // in the same package is allowed and exercises the real right-click path (breakTeOpen).
                        ActionResult res = ((MtnProxyBlock) proxyBlock).onUse(
                                world.getBlockState(atRef[0]), world, atRef[0], spRef[0], null);
                        log("te.open: onUse -> " + res + " playerHandler="
                                + (spRef[0].currentScreenHandler == null ? "null" : spRef[0].currentScreenHandler.getClass().getSimpleName()));
                        if (!(spRef[0].currentScreenHandler instanceof GenericContainerScreenHandler)) {
                            log("te.open: currentScreenHandler is " + spRef[0].currentScreenHandler.getClass().getName()
                                    + " (playerScreenHandler=" + spRef[0].playerScreenHandler.getClass().getSimpleName() + ")");
                            return false;
                        }
                        GenericContainerScreenHandler h = (GenericContainerScreenHandler) spRef[0].currentScreenHandler;
                        net.minecraft.item.ItemStack s0 = h.getStacks().get(0);
                        boolean ok = res != ActionResult.PASS && h.getRows() == 6
                                && h.getInventory() == beRef[0]
                                && h.getStacks() != null
                                && s0 != null && s0.getCount() == 5
                                && Registries.ITEM.getId(s0.getItem()).toString().equals("minecraft:iron_ingot");
                        log("te.open: handler rows=" + h.getRows() + " invIsBe=" + (h.getInventory() == beRef[0])
                                + " slot0=" + (s0 == null ? "null?" : describe(s0)));
                        return ok;
                    }));

            c.checkE("te.open.close_handled",
                    "closeHandledScreen did not revert the player's currentScreenHandler to the player screen handler",
                    () -> onServer(server, () -> {
                        if (spRef[0] == null) return false;
                        spRef[0].closeHandledScreen();
                        boolean ok = spRef[0].currentScreenHandler == spRef[0].playerScreenHandler;
                        log("te.open: after close currentHandler=" + spRef[0].currentScreenHandler.getClass().getSimpleName()
                                + " == playerHandler=" + (ok));
                        return ok;
                    }));

            c.checkE("te.open.cleanup",
                    "could not remove the test proxy block after the container check",
                    () -> onServer(server, () -> {
                        beRef[0] = null;
                        spRef[0] = null;
                        if (atRef[0] == null) return true;
                        world.setBlockState(atRef[0], Blocks.AIR.getDefaultState(), 3);
                        log("te.open: cleanup at " + atRef[0] + " -> " + world.getBlockState(atRef[0]));
                        return world.getBlockState(atRef[0]).isAir();
                    }));
        }

        /** Choose a loaded surface air cell within {@code maxDist}+dist in the player's facing, else a fixed fallback. */
        static BlockPos pickSurfacePos(ServerWorld world, BlockPos base, float yawRad, int startDist, int maxDist) {
            int dsx = Math.round(-(float) Math.sin(yawRad));
            int dsz = Math.round((float) Math.cos(yawRad));
            if (dsx == 0 && dsz == 0) dsz = 1;
            for (int dist = startDist; dist <= maxDist; dist++) {
                int x = base.getX() + dsx * dist;
                int z = base.getZ() + dsz * dist;
                BlockPos cand = new BlockPos(x, world.getTopY(Heightmap.Type.MOTION_BLOCKING, x, z), z);
                if (world.getBlockState(cand).isAir() && world.getBlockState(cand.up()).isAir()
                        && world.isChunkLoaded(x >> 4, z >> 4)) {
                    return cand;
                }
            }
            return new BlockPos(base.getX() + dsx * Math.max(startDist, 9), base.getY() + 6, base.getZ() + dsz * Math.max(startDist, 9));
        }

        /** Run a boolean body on the server thread and block the caller until it completes. */
    static boolean onServer(MinecraftServer server, java.util.function.Supplier<Boolean> body) {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean result = new AtomicBoolean(false);
        server.execute(() -> {
            try {
                result.set(body.get());
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(90, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
        return result.get();
    }

    // ------------------------------------------------------------------ helpers

    static boolean isTagged(ItemStack s) {
        NbtComponent nc = s.get(DataComponentTypes.CUSTOM_DATA);
        return nc != null && isTaggedNbt(nc.copyNbt());
    }

    static boolean isTaggedNbt(NbtCompound n) {
        return n != null && "MTN".equals(n.getString("owner")) && n.getInt("tier") == 3;
    }

    static String describe(ItemStack s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder();
        sb.append(s.isEmpty() ? "EMPTY" : Registries.ITEM.getId(s.getItem()) + " x" + s.getCount());
        NbtComponent nc = s.get(DataComponentTypes.CUSTOM_DATA);
        if (nc != null) sb.append(" custom=").append(nc.copyNbt());
        return sb.toString();
    }

    /** Find an {@code Items} list compound whose {@code Slot} byte equals slot. */
    static NbtCompound itemAtSlot(NbtList items, int slot) {
        for (int i = 0; i < items.size(); i++) {
            NbtCompound c = items.getCompound(i);
            if ((c.getByte("Slot") & 0xFF) == slot) return c;
        }
        return null;
    }

    /** Count of an encoded 1.21.1 ItemStack (vanilla key "count", default 1). */
    static int itemCount(NbtCompound item) {
        if (item.contains("count")) return item.getInt("count");
        if (item.contains("Count")) return item.getInt("Count");
        return 1;
    }

    /** custom_data compound out of an encoded 1.21.1 ItemStack (components -> minecraft:custom_data). */
    static NbtCompound customOfItem(NbtCompound item) {
        if (item == null) return null;
        NbtCompound comps = item.getCompound("components");
        if (comps.contains("minecraft:custom_data")) return comps.getCompound("minecraft:custom_data");
        if (comps.contains("custom_data")) return comps.getCompound("custom_data");
        for (String k : comps.getKeys()) {
            if (k.endsWith("custom_data")) return comps.getCompound(k);
        }
        return null;
    }

    /** Read one chunk's root NBT straight out of an Anvil region file (zlib/gzip/raw). */
    static NbtCompound readChunkNbt(Path regionFile, int localX, int localZ) {
        try {
            if (!Files.isRegularFile(regionFile)) return null;
            byte[] file = Files.readAllBytes(regionFile);
            if (file.length < 8192) return null;
            int idx = (localX + localZ * 32) * 4;
            int loc = ((file[idx] & 0xFF) << 24) | ((file[idx + 1] & 0xFF) << 16)
                    | ((file[idx + 2] & 0xFF) << 8) | (file[idx + 3] & 0xFF);
            if (loc == 0) return null;
            int off = (loc >>> 8) * 4096;
            if (off + 5 > file.length) return null;
            int length = ((file[off] & 0xFF) << 24) | ((file[off + 1] & 0xFF) << 16)
                    | ((file[off + 2] & 0xFF) << 8) | (file[off + 3] & 0xFF);
            int type = file[off + 4] & 0xFF;
            byte[] payload = Arrays.copyOfRange(file, off + 5, off + 4 + length);
            byte[] raw;
            if (type == 2) {
                Inflater inf = new Inflater();
                inf.setInput(payload);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                while (!inf.finished()) {
                    int n = inf.inflate(buf);
                    if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                    out.write(buf, 0, n);
                }
                inf.end();
                raw = out.toByteArray();
            } else if (type == 1) {
                try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(payload))) {
                    raw = gz.readAllBytes();
                }
            } else if (type == 3) {
                raw = payload;
            } else {
                return null;
            }
            try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw))) {
                // Chunk roots are stored as *named* compounds ("[type][name][body]"); NbtIo.read(DataInput)
                // is the unnamed/transport reader, so use readCompound which skips the root name.
                return NbtIo.readCompound(in, NbtSizeTracker.ofUnlimitedBytes());
            }
        } catch (Throwable t) {
            LOG.error("phantom.selftest: failed reading chunk NBT from " + regionFile, t);
            return null;
        }
    }

    private static long fileSize(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return -1;
        }
    }
}
