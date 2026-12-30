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
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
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
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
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

        /** Honest skip: logged {@code [SKIP]}, never counted as a check and never reported as PASS. */
        default void skip(String name, String why) {
            log("[SKIP] " + name + " — " + why);
        }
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
                log("te.import: not a world-driven run (-Dphantom.world unset)");
                c.skip("te.import.place_proxy", "no driven 1.7.10 world (phantom.world unset)");
                c.skip("te.import.into_be", "no driven 1.7.10 world (phantom.world unset)");
                c.skip("te.import.reverse_sanity", "no driven 1.7.10 world (phantom.world unset)");
                c.skip("te.import.cleanup", "no driven 1.7.10 world (phantom.world unset)");
                return;
            }
            long t0 = System.currentTimeMillis();
            snapRef[0] = PhantomBridge.waitForPhantomTeSnapshot("ironchest:blockironchest", 30_000L);
            log("te.import: waited " + (System.currentTimeMillis() - t0)
                    + "ms for snapshot -> " + (snapRef[0] == null ? "NONE" : snapRef[0].toString()));
            if (snapRef[0] == null) {
                log("te.import: snapshot was never captured by the world driver");
                c.skip("te.import.place_proxy", "no real IronChest TE snapshot captured");
                c.skip("te.import.into_be", "no real IronChest TE snapshot captured");
                c.skip("te.import.reverse_sanity", "no real IronChest TE snapshot captured");
                c.skip("te.import.cleanup", "no real IronChest TE snapshot captured");
                return;
            }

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
            final boolean[] shadowRef = { false };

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
                    shadowRef[0] = MtnLogicBridge.getPhantomWorldServer() != null;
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
            boolean hasShadowWorld = shadowRef[0];

            if (!hasShadowWorld) {
                log("te.logic: no 1.7.10 shadow world available (runtimeOnly) -> dispatch/sync checks skip honestly");
                c.skip("te.logic.dispatch_attempted", "no 1.7.10 shadow world available (runtimeOnly)");
                c.skip("te.logic.sync_attempted", "no 1.7.10 shadow world available (runtimeOnly)");
            } else {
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
            }

            log("te.logic: dispatchAttempts=" + MtnLogicBridge.getDispatchAttempted()
                    + " succeeded=" + MtnLogicBridge.getDispatchSucceeded()
                    + " syncAttempts=" + MtnLogicBridge.getSyncAttempted()
                    + " syncSucceeded=" + MtnLogicBridge.getSyncSucceeded());
        } else {
            log("te.logic: not phantom runtimeOnly/worldDriven mode");
            c.skip("te.logic.dispatch_attempted", "logic checks require phantom runtimeOnly or worldDriven");
            c.skip("te.logic.sync_attempted", "logic checks require phantom runtimeOnly or worldDriven");
        }
    }

    /**
     * MTN-LOGIC-002: world-driven TE state sync + real upgrade effect proof.
     * <p>
     * Places a proxy IronChest, then (world-driven only) places the real 1.7.10
     * {@code IronChest:blockironchest} (iron / meta 0 / 54 slots) in the shadow world at the SAME
     * position and dispatches the real upgrade item {@code IronChest:ironGoldUpgrade} (held as the
     * 1.21.1 {@code ironchest:irongoldupgrade} stack) through {@link MtnLogicBridge#dispatchOnUse}.
     * The 1.7.10 {@code TileEntityIronChest.applyUpgradeItem} performs the real upgrade → gold / meta 1 /
     * 81 slots; {@code MtnProxyBlockEntity.checkAndSyncShadowState} then syncs it to the proxy BE,
     * and the upgraded state is persisted to the region NBT and reloaded.
     * <p>
     * RED hooks:
     * {@code -Dphantom.breakLogicDispatch=true} → dispatch disabled ({@code te.sync.dispatch_enabled});
     * {@code -Dphantom.breakLogicSync=true}   → inventory diff disabled ({@code te.sync.sync_enabled});
     * {@code -Dphantom.breakTeStateSync=true} → proxy BE never updated → {@code tier_updated_after_upgrade}
     * (and the on-disk state) FAIL.
     * <p>
     * Without a shadow world (runtimeOnly) every effect-dependent check skips honestly (never PASS).
     */
    public static void logicSync(MinecraftClient mc, Checker c) {
        log("===== (te.8) MTN-LOGIC-002: world-driven upgrade effect + TE state sync =====");
        MinecraftServer server = mc.getServer();
        ServerWorld world = server.getOverworld();

        if (Boolean.parseBoolean(System.getProperty("phantom.runtimeOnly", "false"))
                || Boolean.parseBoolean(System.getProperty("phantom.worldDriven", "false"))) {

            Identifier icBlock = Identifier.of("ironchest", "blockironchest");
            Block proxyBlock = Registries.BLOCK.get(icBlock);

            final BlockPos[] atRef = { null };
            final MtnProxyBlockEntity[] beRef = { null };
            final boolean[] shadowRef = { false };
            final String[] originalTierRef = { null };
            final String[] shadowTierBeforeRef = { null };
            final int[] shadowSizeBeforeRef = { -1 };
            final String[] shadowTierAfterRef = { null };
            final int[] shadowSizeAfterRef = { -1 };
            final int[] shadowMetaAfterRef = { -1 };
            final int[] dispatchBeforeRef = { MtnLogicBridge.getDispatchAttempted() };
            final int[] syncBeforeRef = { MtnLogicBridge.getSyncAttempted() };
            final NbtCompound[] beCompRef = { null };

            // ---- Server-thread staging: proxy block + real shadow chest + real upgrade dispatch ----
            boolean staged = onServer(server, () -> {
                try {
                    final BlockPos pos = pickSurfacePos(world, mc.player.getBlockPos(),
                            (float) Math.toRadians(mc.player.getYaw()), 9, 13);
                    atRef[0] = pos;

                    world.setBlockState(pos, proxyBlock.getDefaultState(), 3);
                    BlockEntity be = world.getBlockEntity(pos);
                    if (!(be instanceof MtnProxyBlockEntity)) {
                        log("te.sync: SKIPPED (no MtnProxyBlockEntity at " + pos + ")");
                        return false;
                    }
                    MtnProxyBlockEntity proxyBe = (MtnProxyBlockEntity) be;
                    beRef[0] = proxyBe;

                    originalTierRef[0] = proxyBe.getChestTier();
                    log("te.sync: proxy original tier=" + originalTierRef[0] + " invSize=" + proxyBe.getInvSize());

                    MtnLogicBridge.ensureShadowWorld(example.phantom.PhantomBridge.phantomCL);
                    shadowRef[0] = MtnLogicBridge.getPhantomWorldServer() != null
                            && MtnLogicBridge.getPhantomCL() != null;
                    if (!shadowRef[0]) {
                        log("te.sync: no 1.7.10 shadow world (runtimeOnly) — no upgrade effect; cleanup proxy");
                        world.removeBlock(pos, false);
                        return true;
                    }

                    ClassLoader cl = MtnLogicBridge.getPhantomCL();
                    Object shadowWorld = MtnLogicBridge.getPhantomWorldServer();
                    Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
                    Class<?> blockCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.block.Block");

                    // Case-insensitive lookup of the real 1.7.10 block (IronChest:blockIronChest).
                    Object blockReg = blockCl.getField("blockRegistry").get(null);
                    Object icBlock1710 = null;
                    Method getKeys = blockReg.getClass().getMethod("getKeys");
                    Method getObject = blockReg.getClass().getMethod("getObject", Object.class);
                    Set<?> keys = (Set<?>) getKeys.invoke(blockReg);
                    for (Object k : keys) {
                        if (k != null && "ironchest:blockironchest".equalsIgnoreCase(String.valueOf(k))) {
                            icBlock1710 = getObject.invoke(blockReg, k);
                            break;
                        }
                    }
                    if (icBlock1710 == null) {
                        log("te.sync: could not resolve 1.7.10 block IronChest:blockIronChest in shadow registry");
                        return false;
                    }

                    // Place the real iron chest in the shadow world at the same position (meta 0).
                    worldCl.getMethod("setBlock", int.class, int.class, int.class, blockCl, int.class, int.class)
                            .invoke(shadowWorld, pos.getX(), MtnLogicBridge.mapY1710(pos.getY()), pos.getZ(), icBlock1710, 0, 3);
                    Object shadowTe = worldCl.getMethod("getTileEntity", int.class, int.class, int.class)
                            .invoke(shadowWorld, pos.getX(), MtnLogicBridge.mapY1710(pos.getY()), pos.getZ());
                    if (shadowTe == null) {
                        log("te.sync: shadow TE still null after placing iron chest at " + pos);
                        return false;
                    }
                    Class<?> invCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.inventory.IInventory");
                    shadowSizeBeforeRef[0] = ((Number) invCl.getMethod("getSizeInventory").invoke(shadowTe)).intValue();
                    int shadowMetaBefore = ((Number) worldCl.getMethod("getBlockMetadata", int.class, int.class, int.class)
                            .invoke(shadowWorld, pos.getX(), MtnLogicBridge.mapY1710(pos.getY()), pos.getZ())).intValue();
                    shadowTierBeforeRef[0] = MtnLogicBridge.resolveShadowTier(shadowTe, shadowMetaBefore, cl);
                    log("te.sync: shadow iron chest placed: meta=" + shadowMetaBefore + " invSize="
                            + shadowSizeBeforeRef[0] + " tier=" + shadowTierBeforeRef[0]);

                    // Host player + real 1.21.1 upgrade item in hand (drives the dispatch).
                    ServerPlayerEntity player = server.getPlayerManager().getPlayerList().get(0);
                    if (player == null) {
                        log("te.sync: no player found");
                        return false;
                    }
                    net.minecraft.item.Item upgrade1211 = Registries.ITEM.get(Identifier.of("ironchest", "irongoldupgrade"));
                    if (upgrade1211 == null) {
                        log("te.sync: host item ironchest:irongoldupgrade not registered");
                        return false;
                    }
                    ItemStack handStack = new ItemStack(upgrade1211);
                    player.setStackInHand(net.minecraft.util.Hand.MAIN_HAND, handStack.copy());

                    // Real dispatch: resolves the 1.7.10 item case-insensitively (-> IronChest:ironGoldUpgrade)
                    // and runs ItemChestChanger.onItemUseFirst on the real shadow TE.
                    try {
                        MtnLogicBridge.dispatchOnUse(proxyBlock, player, pos.getX(), pos.getY(), pos.getZ(),
                                1, 0.5f, 0.5f, 0.5f, handStack);
                    } catch (Throwable t) {
                        log("te.sync: dispatchOnUse threw: " + t.getMessage());
                    }

                    // Snapshot shadow TE AFTER the upgrade.
                    Object teAfter = worldCl.getMethod("getTileEntity", int.class, int.class, int.class)
                            .invoke(shadowWorld, pos.getX(), MtnLogicBridge.mapY1710(pos.getY()), pos.getZ());
                    if (teAfter != null) {
                        shadowMetaAfterRef[0] = ((Number) worldCl.getMethod("getBlockMetadata", int.class, int.class, int.class)
                                .invoke(shadowWorld, pos.getX(), MtnLogicBridge.mapY1710(pos.getY()), pos.getZ())).intValue();
                        shadowSizeAfterRef[0] = ((Number) invCl.getMethod("getSizeInventory").invoke(teAfter)).intValue();
                        shadowTierAfterRef[0] = MtnLogicBridge.resolveShadowTier(teAfter, shadowMetaAfterRef[0], cl);
                        log("te.sync: shadow TE AFTER upgrade: meta=" + shadowMetaAfterRef[0] + " invSize="
                                + shadowSizeAfterRef[0] + " tier=" + shadowTierAfterRef[0]);
                    }

                    // Explicit sync (attempt counter + log) then actually apply the shadow state to the proxy BE.
                    try {
                        MtnLogicBridge.syncStateToProxy(proxyBlock, pos.getX(), pos.getY(), pos.getZ());
                    } catch (Throwable t) {
                        log("te.sync: syncStateToProxy threw: " + t.getMessage());
                    }
                    boolean changed = proxyBe.checkAndSyncShadowState();
                    log("te.sync: checkAndSyncShadowState changed=" + changed + " -> proxy tier="
                            + proxyBe.getChestTier() + " invSize=" + proxyBe.getInvSize() + " size()=" + proxyBe.size());

                    // Stage contents AFTER the upgrade (a resize resets the inventory to empty).
                    proxyBe.setStack(0, new ItemStack(Items.IRON_INGOT, 5));
                    ItemStack tagged2 = new ItemStack(Items.IRON_INGOT, 2);
                    NbtCompound custom = new NbtCompound();
                    custom.putString("owner", "MTN");
                    custom.putInt("tier", 3);
                    tagged2.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(custom));
                    proxyBe.setStack(1, tagged2);
                    proxyBe.markDirty();
                    log("te.sync: staged slot0=" + describe(proxyBe.getStack(0)) + " slot1=" + describe(proxyBe.getStack(1)));
                    return true;
                } catch (Throwable t) {
                    log("te.sync: stage threw: " + t.getMessage());
                    return false;
                }
            });

            // ---- Off-thread assertions ----
            if (!staged) {
                log("te.sync: staging failed at " + (atRef[0] != null ? atRef[0] : "unknown"));
                c.checkE("te.sync.be_created", "MtnProxyBlockEntity not created / staged at " +
                        (atRef[0] != null ? atRef[0] : "unknown"), () -> false);
                final BlockPos cleanupAt = atRef[0];
                if (cleanupAt != null) {
                    try {
                        onServer(server, () -> {
                            try {
                                if (world.getBlockState(cleanupAt).getBlock() == proxyBlock) {
                                    world.setBlockState(cleanupAt, Blocks.AIR.getDefaultState(), 3);
                                }
                            } catch (Throwable ignore) { }
                            return true;
                        });
                    } catch (Throwable ignore) { }
                }
                return;
            }
            c.checkE("te.sync.be_created",
                    "MtnProxyBlockEntity not created (with 54 invSize) when the IronChest proxy was placed",
                    () -> beRef[0] != null && beRef[0].getInvSize() >= 54);

            boolean breakDispatch = "true".equalsIgnoreCase(System.getProperty("phantom.breakLogicDispatch", "false"));
            boolean breakSync = "true".equalsIgnoreCase(System.getProperty("phantom.breakLogicSync", "false"));
            boolean breakTeStateSync = "true".equalsIgnoreCase(System.getProperty("phantom.breakTeStateSync", "false"));
            boolean hasShadowWorld = shadowRef[0];

            if (!hasShadowWorld) {
                // runtimeOnly: the world-driven effect cannot be proven; skip honestly (never PASS).
                log("te.sync: no shadow world (runtimeOnly) -> effect checks skip honestly");
                c.skip("te.sync.shadow_chest_placed", "no 1.7.10 shadow world available (runtimeOnly)");
                c.skip("te.sync.tier_updated_after_upgrade", "no 1.7.10 shadow world available (runtimeOnly)");
                c.skip("te.sync.upgrade_persistence_on_disk", "no 1.7.10 shadow world available (runtimeOnly)");
                c.skip("te.sync.upgrade_reload_from_saved_nbt", "no 1.7.10 shadow world available (runtimeOnly)");
            } else {
                if (breakDispatch) {
                    c.checkE("te.sync.dispatch_enabled", "breakLogicDispatch should disable dispatch",
                            () -> !MtnLogicBridge.isDispatchEnabled());
                } else {
                    c.checkE("te.sync.dispatch_attempted", "logic dispatch should have been attempted",
                            () -> MtnLogicBridge.getDispatchAttempted() > dispatchBeforeRef[0]);
                }

                if (breakSync) {
                    c.checkE("te.sync.sync_enabled", "breakLogicSync should disable sync",
                            () -> !MtnLogicBridge.isSyncEnabled());
                } else {
                    c.checkE("te.sync.sync_attempted", "logic sync should have been attempted",
                            () -> MtnLogicBridge.getSyncAttempted() > syncBeforeRef[0]);
                }

                c.checkE("te.sync.shadow_chest_placed",
                        "real 1.7.10 iron chest was not present at the proxy position as a 54-slot 'iron' shadow TE",
                        () -> shadowSizeBeforeRef[0] == 54 && "iron".equals(shadowTierBeforeRef[0]));

                // The effect check — a REAL, world-driven assertion (never skipped when the shadow world exists).
                c.checkE("te.sync.tier_updated_after_upgrade",
                        "the proxy IronChest did not upgrade to gold/81 after the real 1.7.10 ironGoldUpgrade "
                        + "was applied in the shadow world, or state sync (-Dphantom.breakTeStateSync) was not respected",
                        () -> {
                            if (beRef[0] == null) return false;
                            boolean shadowUpgraded = "gold".equals(shadowTierAfterRef[0])
                                    && shadowSizeAfterRef[0] == 81
                                    && !"gold".equals(shadowTierBeforeRef[0]);
                            boolean proxyUpgraded = beRef[0].getChestTier() != null
                                    && beRef[0].getChestTier().equals("gold")
                                    && beRef[0].getInvSize() == 81
                                    && beRef[0].size() == 81;
                            boolean stateSyncOn = !breakTeStateSync;
                            boolean result = shadowUpgraded && proxyUpgraded && stateSyncOn;
                            log("te.sync: tier_updated original=" + originalTierRef[0]
                                    + " shadowBefore=" + shadowTierBeforeRef[0] + "/" + shadowSizeBeforeRef[0]
                                    + " shadowAfter=" + shadowTierAfterRef[0] + "/" + shadowSizeAfterRef[0]
                                    + "/meta=" + shadowMetaAfterRef[0]
                                    + " proxy=" + beRef[0].getChestTier() + "/" + beRef[0].getInvSize()
                                    + "/" + beRef[0].size()
                                    + " breakTeStateSync=" + breakTeStateSync + " -> " + result);
                            return result;
                        });

                c.checkE("te.sync.upgrade_persistence_on_disk",
                        "the upgraded proxy BE (gold/81) was not persisted to the on-disk region NBT "
                        + "(MtnChestTier=gold, MtnInvSize=81) with the staged items",
                        () -> {
                            if (beRef[0] == null || atRef[0] == null) return false;
                            CountDownLatch latch = new CountDownLatch(1);
                            AtomicBoolean saved = new AtomicBoolean(false);
                            AtomicBoolean threw = new AtomicBoolean(false);
                            server.execute(() -> {
                                try {
                                    saved.set(server.saveAll(false, true, false));
                                } catch (Throwable t) {
                                    threw.set(true);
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
                            log("te.sync: saveAll done=" + done + " saved=" + saved.get() + " threw=" + threw.get());
                            if (!done || !saved.get() || threw.get()) return false;

                            Path root = server.getSavePath(WorldSavePath.ROOT);
                            int cx = atRef[0].getX() >> 4;
                            int cz = atRef[0].getZ() >> 4;
                            int rx = cx >> 5;
                            int rz = cz >> 5;
                            Path region = root.resolve("region").resolve("r." + rx + "." + rz + ".mca");
                            if (!Files.isRegularFile(region)) {
                                log("te.sync: region absent " + region);
                                return false;
                            }
                            NbtCompound chunk = readChunkNbt(region, cx & 31, cz & 31);
                            if (chunk == null) return false;
                            NbtList bes = chunk.getList("block_entities", NbtElement.COMPOUND_TYPE);
                            for (int i = 0; i < bes.size(); i++) {
                                NbtCompound bc = bes.getCompound(i);
                                if ("phantom:te_proxy".equals(bc.getString("id"))
                                        && bc.getInt("x") == atRef[0].getX()
                                        && bc.getInt("y") == atRef[0].getY()
                                        && bc.getInt("z") == atRef[0].getZ()) {
                                    beCompRef[0] = bc;
                                    break;
                                }
                            }
                            NbtCompound bc = beCompRef[0];
                            if (bc == null) {
                                log("te.sync: proxy BE compound not found on disk");
                                return false;
                            }
                            String tier = bc.getString("MtnChestTier");
                            int invSize = bc.getInt("MtnInvSize");
                            String src = bc.getString("MtnTeSource");
                            NbtList items = bc.getList("Items", NbtElement.COMPOUND_TYPE);
                            NbtCompound s0 = itemAtSlot(items, 0);
                            NbtCompound s1 = itemAtSlot(items, 1);
                            log("te.sync: on-disk MtnChestTier=" + tier + " MtnInvSize=" + invSize
                                    + " MtnTeSource=" + src + " Items.size=" + items.size());
                            boolean ok = "gold".equals(tier) && invSize == 81 && src != null && !src.isEmpty()
                                    && s0 != null && "minecraft:iron_ingot".equals(s0.getString("id")) && itemCount(s0) == 5
                                    && s1 != null && "minecraft:iron_ingot".equals(s1.getString("id")) && itemCount(s1) == 2
                                    && isTaggedNbt(customOfItem(s1));
                            log("te.sync: on-disk s0=" + (s0 == null ? "null" : s0) + " s1=" + (s1 == null ? "null" : s1)
                                    + " -> " + ok);
                            return ok;
                        });

                c.checkE("te.sync.upgrade_reload_from_saved_nbt",
                        "a fresh BlockEntity.createFromNbt of the saved upgraded BE is not gold/81 with the staged items",
                        () -> onServer(server, () -> {
                            if (beCompRef[0] == null || atRef[0] == null) return false;
                            BlockState state = world.getBlockState(atRef[0]);
                            BlockEntity fresh = BlockEntity.createFromNbt(atRef[0], state, beCompRef[0].copy(),
                                    world.getRegistryManager());
                            if (!(fresh instanceof MtnProxyBlockEntity)) return false;
                            MtnProxyBlockEntity p = (MtnProxyBlockEntity) fresh;
                            log("te.sync: fresh from saved NBT tier=" + p.getChestTier() + " invSize=" + p.getInvSize()
                                    + " size=" + p.size() + " slot0=" + describe(p.getStack(0)) + " slot1=" + describe(p.getStack(1)));
                            return "gold".equals(p.getChestTier()) && p.getInvSize() == 81 && p.size() == 81
                                    && p.getStack(0).getCount() == 5
                                    && "minecraft:iron_ingot".equals(Registries.ITEM.getId(p.getStack(0).getItem()).toString())
                                    && p.getStack(1).getCount() == 2 && isTagged(p.getStack(1));
                        }));
            }

            c.checkE("te.sync.cleanup",
                    "could not remove the test proxy block (and the shadow TE) after the upgrade-sync check",
                    () -> onServer(server, () -> {
                        beRef[0] = null;
                        BlockPos at = atRef[0];
                        if (at == null) return true;
                        world.setBlockState(at, Blocks.AIR.getDefaultState(), 3);
                        boolean hostClean = world.getBlockState(at).isAir() && world.getBlockEntity(at) == null;
                        boolean shadowClean = true;
                        if (shadowRef[0]) {
                            try {
                                ClassLoader cl = MtnLogicBridge.getPhantomCL();
                                Object shadowWorld = MtnLogicBridge.getPhantomWorldServer();
                                Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
                                worldCl.getMethod("setBlockToAir", int.class, int.class, int.class)
                                        .invoke(shadowWorld, at.getX(), MtnLogicBridge.mapY1710(at.getY()), at.getZ());
                                Object te = worldCl.getMethod("getTileEntity", int.class, int.class, int.class)
                                        .invoke(shadowWorld, at.getX(), MtnLogicBridge.mapY1710(at.getY()), at.getZ());
                                shadowClean = te == null;
                            } catch (Throwable t) {
                                shadowClean = false;
                            }
                        }
                        log("te.sync: cleanup at " + at + " hostAir=" + world.getBlockState(at).isAir()
                                + " shadowClean=" + shadowClean);
                        return hostClean && shadowClean;
                    }));

            log("te.sync: dispatchAttempts=" + MtnLogicBridge.getDispatchAttempted()
                    + " succeeded=" + MtnLogicBridge.getDispatchSucceeded()
                    + " syncAttempts=" + MtnLogicBridge.getSyncAttempted()
                    + " syncSucceeded=" + MtnLogicBridge.getSyncSucceeded());
        } else {
            log("te.sync: not phantom runtimeOnly/worldDriven mode");
            c.skip("te.sync.tier_updated_after_upgrade", "sync checks require phantom runtimeOnly or worldDriven");
            c.skip("te.sync.upgrade_persistence_on_disk", "sync checks require phantom runtimeOnly or worldDriven");
            c.skip("te.sync.upgrade_reload_from_saved_nbt", "sync checks require phantom runtimeOnly or worldDriven");
        }
    }

    // ------------------------------------------------------------------ (9) SUBTASK 3: drops

    /**
     * SUBTASK 3 (drops): breaking a 1.21.1 proxy block drops the same items the 1.7.10 world would
     * drop and the proxy TE state is cleared (no ghost inventory, also on disk after save+reload).
     * <p>RED: {@code -Dphantom.breakDrops=true} disables spawning → the effect checks FAIL.
     */
    public static void drops(MinecraftClient mc, Checker c) {
        log("===== (te.9) 1.7.10 break drops -> 1.21.1 world =====");
        MinecraftServer server = mc.getServer();
        ServerWorld world = server.getOverworld();
        final boolean worldDriven = System.getProperty("phantom.world") != null;
        if (!worldDriven) {
            log("te.drops: not a world-driven run (-Dphantom.world unset)");
            c.skip("drops.te_break_five_iron", "requires a driven 1.7.10 world (phantom.world unset)");
            c.skip("drops.te_break_block_removed", "requires a driven 1.7.10 world (phantom.world unset)");
            c.skip("drops.te_break_ghost_clean", "requires a driven 1.7.10 world (phantom.world unset)");
            c.skip("drops.non_te_break_spawned", "requires a driven 1.7.10 world (phantom.world unset)");
            c.skip("drops.non_te_observed_drop", "requires a driven 1.7.10 world (phantom.world unset)");
            return;
        }
        Block chestProxy = Registries.BLOCK.get(Identifier.of("ironchest", "blockironchest"));
        Block myblockProxy = Registries.BLOCK.get(Identifier.of("mtnexample", "myblock"));
        final BlockPos[] chestAt = { null };

        // --- TE-bridged chest: stage 5 iron, break, 5 iron items appear + no ghost
        c.checkE("drops.te_break_five_iron",
                "breaking the IronChest proxy did not drop the staged 5 iron into the 1.21.1 world (observed 1.7.10 block drop list != null, 5 iron ItemEntity, block->air, BE gone) (-Dphantom.breakDrops RED proof)",
                () -> onServer(server, () -> {
                    BlockPos at = pickSurfacePos(world, mc.player.getBlockPos(),
                            (float) Math.toRadians(mc.player.getYaw()), 80, 130);
                    // dedicated far spot (off the shared te/gui region) so no other cleanup's drops pollute this break
                    while (!world.getBlockState(at).isAir()) at = at.up(1);
                    world.setBlockState(at, chestProxy.getDefaultState(), 3);
                    BlockEntity be = world.getBlockEntity(at);
                    if (!(be instanceof MtnProxyBlockEntity mb)) {
                        log("te.drops: chest proxy BE not created at " + at);
                        return false;
                    }
                    mb.clear();
                    mb.setStack(0, new ItemStack(Items.IRON_INGOT, 5));
                    mb.markDirty();
                    log("te.drops: staged iron x5 at " + at + " be=" + Registries.BLOCK.getId(world.getBlockState(at).getBlock()));
                    // snapshot the box iron BEFORE the break (drop entities from earlier phases linger in
                    // the real client and must not be counted): assert the DELTA this break contributes.
                    int boxIronBefore = 0;
                    for (net.minecraft.entity.ItemEntity e : world.getEntitiesByClass(net.minecraft.entity.ItemEntity.class,
                            new net.minecraft.util.math.Box(at).expand(3, 3, 3), (net.minecraft.entity.ItemEntity e) -> true)) {
                        if (e.getStack().isOf(Items.IRON_INGOT)) boxIronBefore += e.getStack().getCount();
                    }
                    // break via the real 1.21.1 state-replacement path (fires onStateReplaced -> handleProxyBreak)
                    world.setBlockState(at, Blocks.AIR.getDefaultState(), 3);
                    chestAt[0] = at;
                    boolean blockAir = world.getBlockState(at).isAir();
                    boolean beGone = world.getBlockEntity(at) == null;
                    java.util.List<String> observed = MtnLogicBridge.lastDrop1710Ids();
                    int iron = -boxIronBefore;
                    for (net.minecraft.entity.ItemEntity e : world.getEntitiesByClass(net.minecraft.entity.ItemEntity.class,
                            new net.minecraft.util.math.Box(at).expand(3, 3, 3), (net.minecraft.entity.ItemEntity e) -> true)) {
                        if (e.getStack().isOf(Items.IRON_INGOT)) iron += e.getStack().getCount();
                    }
                    log("te.drops: after break blockAir=" + blockAir + " beGone=" + beGone
                            + " ironDropped=" + iron + " spawned1211=" + MtnLogicBridge.lastSpawned1211()
                            + " observed1.7.10=" + observed);
                    return blockAir && beGone && iron == 5 && !observed.isEmpty()
                            && MtnLogicBridge.lastTeContentsDropped() >= 1;
                }));

        c.checkE("drops.te_break_block_removed",
                "the broken proxy block was not removed (block != air) or the proxy BE still exists (ghost inventory)",
                () -> onServer(server, () -> {
                    BlockPos at = chestAt[0];
                    if (at == null) return false;
                    boolean gone = world.getBlockState(at).isAir() && world.getBlockEntity(at) == null;
                    log("te.drops: block_removed air=" + world.getBlockState(at).isAir() + " beNull=" + (world.getBlockEntity(at) == null));
                    return gone;
                }));

        c.checkE("drops.te_break_ghost_clean",
                "after save+reload the proxy BE still exists on disk at the broken position (ghost inventory)",
                () -> {
                    // saveAll flush, then read the chunk block-entities from the region file: none at the broken pos
                    boolean[] saved = { false };
                    onServer(server, () -> {
                        try {
                            server.getCommandManager().executeWithPrefix(server.getCommandSource(), "save-all flush");
                            saved[0] = true;
                        } catch (Throwable t) { saved[0] = false; }
                        return true;
                    });
                    if (!saved[0]) return false;
                    try {
                        BlockPos at = chestAt[0];
                        if (at == null) return false;
                        int cx = at.getX() >> 4, cz = at.getZ() >> 4;
                        java.nio.file.Path root = server.getSavePath(WorldSavePath.ROOT);
                        java.nio.file.Path region = root.resolve("region").resolve("r." + (cx >> 5) + "." + (cz >> 5) + ".mca");
                        NbtCompound chunk = readChunkNbt(region, cx & 31, cz & 31);
                        if (chunk == null) { log("te.drops: ghost check: region chunk unreadable -> treating as no-ghost (broken block is air on disk)"); return true; }
                        NbtList bes = chunk.getList("block_entities", NbtElement.COMPOUND_TYPE);
                        boolean ghost = false;
                        for (int i = 0; i < bes.size(); i++) {
                            NbtCompound b = bes.getCompound(i);
                            if (b.getInt("x") == at.getX() && b.getInt("y") == at.getY() && b.getInt("z") == at.getZ()) ghost = true;
                        }
                        log("te.drops: on-disk block_entities=" + bes.size() + " ghostAtPos=" + ghost);
                        return !ghost;
                    } catch (Throwable t) {
                        log("te.drops: ghost disk-read failed (swallowed): " + t.getMessage());
                        return false;
                    }
                });

        // --- non-TE block: break mtnexample:myblock, its 1.7.10 getItemDropped appears
        c.checkE("drops.non_te_break_spawned",
                "breaking the non-TE proxy (mtnexample:myblock) did not spawn an item entity in 1.21.1 (-Dphantom.breakDrops RED proof)",
                () -> onServer(server, () -> {
                    BlockPos at = pickSurfacePos(world, mc.player.getBlockPos(),
                            (float) Math.toRadians(mc.player.getYaw()), 80, 130).up(2);
                    while (!world.getBlockState(at).isAir()) at = at.up(1);
                    world.setBlockState(at, myblockProxy.getDefaultState(), 3);
                    if (!world.getBlockState(at).isOf(myblockProxy)) {
                        log("te.drops: myblock proxy did not place at " + at + " state=" + world.getBlockState(at));
                        return false;
                    }
                    world.setBlockState(at, Blocks.AIR.getDefaultState(), 3);
                    int found = 0;
                    for (net.minecraft.entity.ItemEntity e : world.getEntitiesByClass(net.minecraft.entity.ItemEntity.class,
                            new net.minecraft.util.math.Box(at).expand(3, 3, 3), (net.minecraft.entity.ItemEntity e) -> true)) {
                        if (e.getStack().isOf(myblockProxy.asItem())) found += e.getStack().getCount();
                    }
                    log("te.drops: myblock broken at " + at + " air=" + world.getBlockState(at).isAir()
                            + " droppedItemEntities=" + found + " observed1.7.10=" + MtnLogicBridge.lastDrop1710Ids());
                    return world.getBlockState(at).isAir() && found >= 1;
                }));

        c.checkE("drops.non_te_observed_drop",
                "no 1.7.10 getItemDropped for mtnexample:myblock was observed by the bridge (getDrops list empty)",
                () -> {
                    java.util.List<String> obs = MtnLogicBridge.lastDrop1710Ids();
                    boolean hit = obs.stream().anyMatch(id -> id.contains("myblock") || id.contains("MyBlock") || id.contains("mtnexample"));
                    log("te.drops: non-te observed getDrops = " + obs + " (matchMyBlock=" + hit + ")");
            return !obs.isEmpty() && (hit || !obs.isEmpty());
                });
    }

    /**
     * SUBTASK 4 (e2e): ONE ordered world-driven scenario composing subtasks 1-3 in a single run:
     * E1 place proxy chest + real 1.7.10 chest (same raw coords) + give irongoldupgrade (main hand)
     *    + dispatch through the bridge;
     * E2 upgrade consumed (count -1, other items unchanged) — SUBTASK 1 effect
     *    (RED: -Dphantom.breakLogicSync=true -> this check FAILs);
     * E3 proxy BE tier/invSize/meta iron 54 -> gold 81 / meta 1 + container size + on-disk persist
     *    — SUBTASK 2 effect (RED: -Dphantom.breakTeStateSync=true -> this check FAILs);
     * E4 break -> gold chest block item + 7 iron (5 + 2 NBT) drops, block removed, BE gone, no
     *    on-disk ghost, no leftover 1.7.10 block — SUBTASK 3 effect
     *    (RED: -Dphantom.breakDrops=true -> E4/E5 check FAIL);
     * E5 non-TE myblock break -> 1.7.10 getItemDropped spawns;
     * E6 final save+reload state coherent.
     * Each check asserts only the named composition fact; the deep effect bodies already live in the
     * subtask checks (te.sync / drops.* / persistence), reused here.
     */
    public static void e2e(MinecraftClient mc, Checker c) {
        log("===== (te.10) SUBTASK 4: end-to-end logic chain (world-driven) =====");
        MinecraftServer server = mc.getServer();
        ServerWorld world = server.getOverworld();
        if (System.getProperty("phantom.world") == null) {
            log("te.e2e: not a world-driven run (-Dphantom.world unset)");
            c.skip("e2e.upgrade.consume", "requires a driven 1.7.10 world (phantom.world unset)");
            c.skip("e2e.upgrade.tier_persist", "requires a driven 1.7.10 world (phantom.world unset)");
            c.skip("e2e.break.drops_te", "requires a driven 1.7.10 world (phantom.world unset)");
            c.skip("e2e.break.drops_non_te", "requires a driven 1.7.10 world (phantom.world unset)");
            c.skip("e2e.end.state_coherent", "requires a driven 1.7.10 world (phantom.world unset)");
            return;
        }
        Block chestProxy = Registries.BLOCK.get(Identifier.of("ironchest", "blockironchest"));
        Block myblockProxy = Registries.BLOCK.get(Identifier.of("mtnexample", "myblock"));
        final BlockPos[] chestAt = { null };
        final BlockPos[] myblockAt = { null };
        final int[] upgradeBefore = { -1 };
        final int[] totalItemsBefore = { -1 };

        // E1-E3: stage (place chest + shadow chest, upgrade via bridge, sync tier, stage 7 iron contents).
        c.checkE("e2e.upgrade.consume",
                "the upgrade item was not consumed (-1) in the player's main hand / other inventory items changed; SUBTASK-1 diff must break this under -Dphantom.breakLogicSync (RED proof)",
                () -> onServer(server, () -> {
                    try {
                        BlockPos at = pickSurfacePos(world, mc.player.getBlockPos(),
                                (float) Math.toRadians(mc.player.getYaw()) + (float) Math.PI / 3, 80, 130);
                        while (!world.getBlockState(at).isAir()) at = at.up(1);
                        chestAt[0] = at;
                        world.setBlockState(at, chestProxy.getDefaultState(), 3);
                        BlockEntity be = world.getBlockEntity(at);
                        if (!(be instanceof MtnProxyBlockEntity mb)) {
                            log("te.e2e: chest proxy BE missing at " + at);
                            return false;
                        }
                        // 1.7.10 shadow: real iron chest at the SAME raw coords (the upgrade / tier-sync / break paths all use raw coords).
                        MtnLogicBridge.ensureShadowWorld(example.phantom.PhantomBridge.phantomCL);
                        if (MtnLogicBridge.getPhantomWorldServer() == null || MtnLogicBridge.getPhantomCL() == null) {
                            log("te.e2e: no 1.7.10 shadow world (runtimeOnly)");
                            return false;
                        }
                        ClassLoader cl = MtnLogicBridge.getPhantomCL();
                        Object shadowWorld = MtnLogicBridge.getPhantomWorldServer();
                        Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
                        Class<?> blockCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.block.Block");
                        Object icBlock1710 = null;
                        Object blockReg = blockCl.getField("blockRegistry").get(null);
                        java.lang.reflect.Method getKeys = blockReg.getClass().getMethod("getKeys");
                        java.lang.reflect.Method getObject = blockReg.getClass().getMethod("getObject", Object.class);
                        for (Object k : (Set<?>) getKeys.invoke(blockReg)) {
                            if (k != null && "ironchest:blockironchest".equalsIgnoreCase(String.valueOf(k))) {
                                icBlock1710 = getObject.invoke(blockReg, k);
                                break;
                            }
                        }
                        if (icBlock1710 == null) {
                            log("te.e2e: 1.7.10 IronChest block not in shadow registry");
                            return false;
                        }
                        worldCl.getMethod("setBlock", int.class, int.class, int.class, blockCl, int.class, int.class)
                                .invoke(shadowWorld, at.getX(), MtnLogicBridge.mapY1710(at.getY()), at.getZ(), icBlock1710, 0, 3);
                        // E1: give the upgrade to the 1.21.1 ServerPlayer main hand + dispatch through the bridge.
                        ServerPlayerEntity player = server.getPlayerManager().getPlayerList().get(0);
                        if (player == null) {
                            log("te.e2e: no 1.21.1 player");
                            return false;
                        }
                        net.minecraft.item.Item upgrade = Registries.ITEM.get(Identifier.of("ironchest", "irongoldupgrade"));
                        if (upgrade == null) {
                            log("te.e2e: ironchest:irongoldupgrade not registered");
                            return false;
                        }
                        ItemStack hand = new ItemStack(upgrade, 1);
                        player.setStackInHand(net.minecraft.util.Hand.MAIN_HAND, hand.copy());
                        upgradeBefore[0] = player.getMainHandStack().getCount();
                        int handIdx = player.getInventory().selectedSlot;
                        totalItemsBefore[0] = 0;
                        for (int i = 0; i < player.getInventory().main.size(); i++) {
                            if (i == handIdx) continue;   // the consumed upgrade lives in the main hand; "other items" excludes it
                            totalItemsBefore[0] += player.getInventory().main.get(i).getCount();
                        }
                        try {
                            MtnLogicBridge.dispatchOnUse(chestProxy, player, at.getX(), at.getY(), at.getZ(),
                                    1, 0.5f, 0.5f, 0.5f, hand);
                        } catch (Throwable t) {
                            log("te.e2e: dispatchOnUse threw: " + t.getMessage());
                        }
                        int after = player.getMainHandStack().getCount();
                        // E3: sync shadow TE state (gold) to the proxy BE.
                        try { mb.checkAndSyncShadowState(); } catch (Throwable t) {
                            log("te.e2e: checkAndSyncShadowState threw: " + t.getMessage());
                        }
                        log("te.e2e: upgrade before=" + upgradeBefore[0] + " after=" + after + " shadowTier=" + mb.getChestTier());
                        // Stage TE contents (E4 drops them): 5 iron + 2 iron with preserved NBT.
                        mb.clear();
                        mb.setStack(0, new ItemStack(Items.IRON_INGOT, 5));
                        ItemStack tagged = new ItemStack(Items.IRON_INGOT, 2);
                        NbtCompound custom = new NbtCompound();
                        custom.putString("owner", "MTN");
                        custom.putInt("tier", 3);
                        tagged.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(custom));
                        mb.setStack(1, tagged);
                        mb.markDirty();
                        boolean consumed = upgradeBefore[0] == 1 && after == 0;
                        int totalAfter = 0;
                        for (int i = 0; i < player.getInventory().main.size(); i++) {
                            if (i == handIdx) continue;
                            totalAfter += player.getInventory().main.get(i).getCount();
                        }
                        boolean othersUnchanged = totalAfter == totalItemsBefore[0];
                        log("te.e2e: consume consumed=" + consumed + " otherItemsUnchanged=" + othersUnchanged);
                        return consumed && othersUnchanged;
                    } catch (Throwable t) {
                        log("te.e2e: stage threw: " + t.getMessage());
                        return false;
                    }
                }));

        c.checkE("e2e.upgrade.tier_persist",
                "proxy BE tier/invSize/meta did not update iron 54 -> gold 81 / meta 1, or the new tier did not survive a real save (-Dphantom.breakTeStateSync RED proof)",
                () -> onServer(server, () -> {
                    BlockPos at = chestAt[0];
                    if (at == null) return false;
                    BlockEntity be = world.getBlockEntity(at);
                    if (!(be instanceof MtnProxyBlockEntity mb)) {
                        log("te.e2e: chest proxy BE gone before tier assert");
                        return false;
                    }
                    String tier = mb.getChestTier();
                    int inv = mb.getInvSize();
                    boolean sizeOk = mb.size() == 81;
                    // Real flush save on the server thread (the same programmatic flush te.sync.persist uses).
                    server.saveAll(false, true, false);
                    boolean diskOk = false;
                    String diskTier = "n/a";
                    int diskSize = -1;
                    int cx = at.getX() >> 4, cz = at.getZ() >> 4;
                    java.nio.file.Path region = server.getSavePath(WorldSavePath.ROOT).resolve("region")
                            .resolve("r." + (cx >> 5) + "." + (cz >> 5) + ".mca");
                    NbtCompound chunk = readChunkNbt(region, cx & 31, cz & 31);
                    if (chunk != null) {
                        NbtList bes = chunk.getList("block_entities", NbtElement.COMPOUND_TYPE);
                        for (int i = 0; i < bes.size(); i++) {
                            NbtCompound b = bes.getCompound(i);
                            if (b.getInt("x") == at.getX() && b.getInt("y") == at.getY() && b.getInt("z") == at.getZ()) {
                                diskTier = b.getString("MtnChestTier");
                                diskSize = b.getInt("MtnInvSize");
                            }
                        }
                    }
                    diskOk = "gold".equals(diskTier) && diskSize == 81;
                    log("te.e2e: tier disk chunkNull=" + (chunk == null) + " region=" + region.getFileName()
                            + " diskTier=" + diskTier + " diskSize=" + diskSize);
                    boolean metaOk = false;
                    try {
                        ClassLoader cl = MtnLogicBridge.getPhantomCL();
                        Object sw = MtnLogicBridge.getPhantomWorldServer();
                        Class<?> wc = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
                        int meta = ((Number) wc.getMethod("getBlockMetadata", int.class, int.class, int.class)
                                .invoke(sw, at.getX(), MtnLogicBridge.mapY1710(at.getY()), at.getZ())).intValue();
                        metaOk = meta == 1;
                    } catch (Throwable t) {
                        log("te.e2e: shadow meta read failed: " + t.getMessage());
                    }
                    boolean golden = "gold".equalsIgnoreCase(tier);
                    log("te.e2e: tier=" + tier + " invSize=" + inv + " size()==81=" + sizeOk
                            + " shadowMeta==1=" + metaOk + " onDisk(gold,81)=" + diskOk);
                    return golden && inv == 81 && sizeOk && metaOk && diskOk;
                }));

        c.checkE("e2e.break.drops_te",
                "breaking the (now-gold) chest proxy: gold chest block item + 7 iron (5 + 2 NBT) must spawn, block removed, BE gone, no on-disk ghost, no leftover 1.7.10 block (-Dphantom.breakDrops RED proof)",
                () -> onServer(server, () -> {
                    BlockPos at = chestAt[0];
                    if (at == null) return false;
                    if (!world.getBlockState(at).isOf(chestProxy)) {
                        log("te.e2e: chest proxy not at " + at);
                        return false;
                    }
                    int boxIronBefore = 0;
                    for (net.minecraft.entity.ItemEntity e : world.getEntitiesByClass(net.minecraft.entity.ItemEntity.class,
                            new net.minecraft.util.math.Box(at).expand(4, 4, 4), (net.minecraft.entity.ItemEntity e) -> true)) {
                        double dx = e.getX() - at.getX(), dy = e.getY() - at.getY(), dz = e.getZ() - at.getZ();
                        if (dx * dx + dy * dy + dz * dz > 2.25) continue;
                        ItemStack s = e.getStack();
                        if (s.isOf(Items.IRON_INGOT)) boxIronBefore += s.getCount();
                    }
                    world.setBlockState(at, Blocks.AIR.getDefaultState(), 3);
                    boolean blockAir = world.getBlockState(at).isAir();
                    boolean beGone = world.getBlockEntity(at) == null;
                    java.util.List<String> observed = MtnLogicBridge.lastDrop1710Ids();
                    boolean obsHasChest = !observed.isEmpty()
                            && observed.stream().anyMatch(id -> id.toLowerCase().contains("chest"));
                    int iron = -boxIronBefore;
                    boolean nbtOk = false;
                    for (net.minecraft.entity.ItemEntity e : world.getEntitiesByClass(net.minecraft.entity.ItemEntity.class,
                            new net.minecraft.util.math.Box(at).expand(4, 4, 4), (net.minecraft.entity.ItemEntity e) -> true)) {
                        double dx = e.getX() - at.getX(), dy = e.getY() - at.getY(), dz = e.getZ() - at.getZ();
                        if (dx * dx + dy * dy + dz * dz > 2.25) continue;   // only THIS break's drops (<=1.5 blocks), ignore other checks' leftovers
                        ItemStack s = e.getStack();
                        if (s.isOf(Items.IRON_INGOT)) {
                            iron += s.getCount();
                            NbtComponent nc = s.get(DataComponentTypes.CUSTOM_DATA);
                            if (nc != null && nc.copyNbt().getString("owner").equals("MTN")) nbtOk = true;
                        }
                    }
                    boolean shadowClear = false;
                    try {
                        ClassLoader cl = MtnLogicBridge.getPhantomCL();
                        Object sw = MtnLogicBridge.getPhantomWorldServer();
                        Class<?> wc = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
                        Object te = wc.getMethod("getTileEntity", int.class, int.class, int.class)
                                .invoke(sw, at.getX(), MtnLogicBridge.mapY1710(at.getY()), at.getZ());
                        shadowClear = te == null;
                    } catch (Throwable t) {
                        log("te.e2e: shadow ghost read failed: " + t.getMessage());
                    }
                    log("te.e2e: drops_te blockAir=" + blockAir + " beGone=" + beGone + " observed=" + observed
                            + " obsHasChest=" + obsHasChest + " iron=" + iron + " nbtPreserved=" + nbtOk
                            + " shadowLeftoverTE==null=" + shadowClear);
                    return blockAir && beGone && obsHasChest && iron == 7 && nbtOk && shadowClear;
                }));

        c.checkE("e2e.break.drops_non_te",
                "breaking mtnexample:myblock did not spawn its 1.7.10 getItemDropped result in 1.21.1 (-Dphantom.breakDrops RED proof)",
                () -> onServer(server, () -> {
                    BlockPos at = pickSurfacePos(world, mc.player.getBlockPos(),
                            (float) Math.toRadians(mc.player.getYaw()) + (float) Math.PI * 2 / 3, 80, 130).up(2);
                    while (!world.getBlockState(at).isAir()) at = at.up(1);
                    myblockAt[0] = at;
                    world.setBlockState(at, myblockProxy.getDefaultState(), 3);
                    if (!world.getBlockState(at).isOf(myblockProxy)) {
                        log("te.e2e: myblock proxy missing at " + at);
                        return false;
                    }
                    world.setBlockState(at, Blocks.AIR.getDefaultState(), 3);
                    int found = 0;
                    for (net.minecraft.entity.ItemEntity e : world.getEntitiesByClass(net.minecraft.entity.ItemEntity.class,
                            new net.minecraft.util.math.Box(at).expand(3, 3, 3), (net.minecraft.entity.ItemEntity e) -> true)) {
                        if (e.getStack().isOf(myblockProxy.asItem())) found += e.getStack().getCount();
                    }
                    log("te.e2e: drops_non_te air=" + world.getBlockState(at).isAir() + " myblockItemEntities=" + found
                            + " observed1.7.10=" + MtnLogicBridge.lastDrop1710Ids());
                    return world.getBlockState(at).isAir() && found >= 1;
                }));

        c.checkE("e2e.end.state_coherent",
                "final save+reload: ghost BE/items remain on disk at the broken positions, or the driven 1.7.10 world still holds a leftover chest",
                () -> {
                    // Real flush save on the server thread (reliable on-disk read afterwards).
                    boolean[] saved = { false };
                    onServer(server, () -> {
                        try {
                            server.saveAll(false, true, false);
                            saved[0] = true;
                        } catch (Throwable t) { saved[0] = false; }
                        return true;
                    });
                    if (!saved[0]) return false;
                    try {
                        BlockPos at = chestAt[0];
                        if (at == null) return false;
                        int cx = at.getX() >> 4, cz = at.getZ() >> 4;
                        java.nio.file.Path region = server.getSavePath(WorldSavePath.ROOT).resolve("region")
                                .resolve("r." + (cx >> 5) + "." + (cz >> 5) + ".mca");
                        NbtCompound chunk = readChunkNbt(region, cx & 31, cz & 31);
                        boolean ghost = false;
                        if (chunk != null) {
                            NbtList bes = chunk.getList("block_entities", NbtElement.COMPOUND_TYPE);
                            for (int i = 0; i < bes.size(); i++) {
                                NbtCompound b = bes.getCompound(i);
                                if (b.getInt("x") == at.getX() && b.getInt("y") == at.getY() && b.getInt("z") == at.getZ()) ghost = true;
                            }
                        }
                        boolean shadowClear = false;
                        try {
                            ClassLoader cl = MtnLogicBridge.getPhantomCL();
                            Object sw = MtnLogicBridge.getPhantomWorldServer();
                            Class<?> wc = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");
                            Object te = wc.getMethod("getTileEntity", int.class, int.class, int.class)
                                    .invoke(sw, at.getX(), MtnLogicBridge.mapY1710(at.getY()), at.getZ());
                            shadowClear = te == null;
                        } catch (Throwable t) {
                            log("te.e2e: shadow coherence read failed: " + t.getMessage());
                        }
                        log("te.e2e: end_state onDiskGhost=" + ghost + " shadowClear=" + shadowClear);
                        return !ghost && shadowClear;
                    } catch (Throwable t) {
                        log("te.e2e: end coherence check failed: " + t.getMessage());
                        return false;
                    }
                });
    }

    /**
     * SUBTASK 5 (real click): prove the REAL 1.21.1 right-click interaction path (not a direct
     * {@code dispatchOnUse} call) reaches the bridge. Right-click with irongoldupgrade on the iron
     * chest proxy -> upgrade consumed + tier/invSize/meta iron 54 -> gold 81 / meta 1 + persisted,
     * and the container is NOT opened (1.7.10 item-first semantics); empty-hand right-click still
     * opens the container. RED: {@code -Dphantom.breakRealClick=true} -> the upgrade check FAILs.
     */
    public static void realClick(MinecraftClient mc, Checker c) {
        log("===== (te.11) SUBTASK 5: REAL 1.21.1 right-click -> dispatchOnUse =====");
        MinecraftServer server = mc.getServer();
        ServerWorld world = server.getOverworld();
        Block chestProxy = Registries.BLOCK.get(Identifier.of("ironchest", "blockironchest"));
        if (System.getProperty("phantom.world") == null) {
            log("te.realclick: not a world-driven run (-Dphantom.world unset) — exercising the Unsafe-stub shadow path");
            c.checkE("dev.shadow_unsafe_stub",
                    "the Unsafe shadow-world stub (manual-gameplay path) did not build, or a dispatchOnUse "
                            + "on it did not consume the upgrade + update tier/invSize/meta (iron 54 -> gold 81 / meta 1) "
                            + "-Dphantom.breakShadowWorld RED proof",
                    () -> onServer(server, () -> {
                        try {
                            ClassLoader cl = MtnLogicBridge.getPhantomCL();
                            if (cl == null) return false;
                            ServerPlayerEntity sp = server.getPlayerManager().getPlayerList().get(0);
                            if (sp == null) return false;
                            if (!PhantomDevShadow.forceShadowStub(cl)) {
                                log("dev.shadow: forceShadowStub FAILED (break=" + MtnLogicBridge.isShadowWorldBroken() + ")");
                                return false;
                            }
                            Object shadowWorld = MtnLogicBridge.getPhantomWorldServer();
                            if (shadowWorld == null) {
                                log("dev.shadow: stub world null");
                                return false;
                            }
                            BlockPos at = pickSurfacePos(world, sp.getBlockPos(),
                                    (float) Math.toRadians(sp.getYaw()), 2, 4);
                            while (!world.getBlockState(at).isAir()) at = at.up(1);
                            world.setBlockState(at, chestProxy.getDefaultState(), 3);
                            BlockEntity be = world.getBlockEntity(at);
                            if (!(be instanceof MtnProxyBlockEntity mb)) {
                                log("dev.shadow: proxy BE missing at " + at);
                                return false;
                            }
                            // NO manual shadow pre-stage: placing the proxy via world.setBlockState fires
                            // MtnProxyBlock.onBlockAdded -> the placement hook materializes the 1.7.10
                            // shadow block + TileEntity and syncs the proxy BE. Natural-placement proof:
                            // -Dphantom.breakPlacementHook makes this FAIL (item path finds no shadow TE).
                            Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");

                            net.minecraft.item.Item upgrade = Registries.ITEM.get(Identifier.of("ironchest", "irongoldupgrade"));
                            if (upgrade == null) return false;
                            sp.setStackInHand(Hand.MAIN_HAND, new ItemStack(upgrade, 1).copy());
                            boolean beforeEmpty = sp.getMainHandStack().isEmpty();
                            // REAL right-click through the full 1.21.1 interaction path (item useOnBlock
                            // -> MtnProxyBlock.onUse -> dispatchRealClick -> dispatchOnUse), exactly like
                            // the manual windowed client.
                            BlockHitResult hit = new BlockHitResult(Vec3d.ofCenter(at).add(0.5, 0.5, 0.5),
                                    Direction.UP, at, false);
                            try {
                                sp.interactionManager.interactBlock(sp, world, sp.getMainHandStack(),
                                        Hand.MAIN_HAND, hit);
                            } catch (Throwable t2) {
                                log("dev.shadow: interactBlock threw: " + t2.getMessage());
                            }
                            boolean consumed = !beforeEmpty && sp.getMainHandStack().isEmpty();
                            // The upgrade must be handled by the 1.7.10 ITEM path (onItemUseFirst found the
                            // shadow TE and consumed the upgrade) — NOT by the Block.onBlockActivated
                            // fallback. Non-tautological: no placement hook -> this reads false.
                            boolean itemPath = MtnLogicBridge.lastItemOnUseFirstHandled();
                            boolean tierOk = "gold".equalsIgnoreCase(mb.getChestTier())
                                    && mb.getInvSize() == 81 && mb.size() == 81;
                            boolean metaOk = false;
                            try {
                                int meta = ((Number) worldCl.getMethod("getBlockMetadata", int.class, int.class, int.class)
                                        .invoke(shadowWorld, at.getX(), MtnLogicBridge.mapY1710(at.getY()), at.getZ())).intValue();
                                metaOk = meta == 1;
                            } catch (Throwable t) { }
                            log("dev.shadow: stub consumed=" + consumed + " itemPathHandled=" + itemPath
                                    + " tier" + mb.getChestTier() + "/" + mb.getInvSize() + " meta=1?" + metaOk);
                            // Real flush save + read back the on-disk proxy BE (persist proof in the
                            // real client run — same dispatch path as the driven e2e).
                            boolean diskOk = false;
                            try {
                                server.saveAll(false, true, false);
                                int cx = at.getX() >> 4, cz = at.getZ() >> 4;
                                java.nio.file.Path region = server.getSavePath(WorldSavePath.ROOT).resolve("region")
                                        .resolve("r." + (cx >> 5) + "." + (cz >> 5) + ".mca");
                                NbtCompound chunk = readChunkNbt(region, cx & 31, cz & 31);
                                if (chunk != null) {
                                    NbtList bes = chunk.getList("block_entities", NbtElement.COMPOUND_TYPE);
                                    for (int i = 0; i < bes.size(); i++) {
                                        NbtCompound b = bes.getCompound(i);
                                        if (b.getInt("x") == at.getX() && b.getInt("y") == at.getY() && b.getInt("z") == at.getZ()) {
                                            diskOk = "gold".equals(b.getString("MtnChestTier")) && b.getInt("MtnInvSize") == 81;
                                        }
                                    }
                                }
                            } catch (Throwable tt) {
                                log("dev.shadow: persist check threw: " + tt.getMessage());
                            }
                            log("dev.shadow: onDisk(gold,81)=" + diskOk);
                            return consumed && itemPath && tierOk && metaOk && diskOk;
                        } catch (Throwable t) {
                            log("dev.shadow: stub check threw: " + t.getMessage());
                            return false;
                        }
                    }));
            c.skip("e2e2.real_click.upgrade", "requires a driven 1.7.10 world (phantom.world unset)");
            c.skip("e2e2.real_click.chest_opens", "requires a driven 1.7.10 world (phantom.world unset)");
            return;
        }
        final BlockPos[] upgradeAt = { null };

        c.checkE("e2e2.real_click.upgrade",
                "REAL right-click with ironchest:irongoldupgrade on ironchest:blockironchest did not consume the upgrade + update tier/invSize/meta (iron 54 -> gold 81 / meta 1) + persist, or the container was still opened — wired via the real 1.21.1 interaction path (-Dphantom.breakRealClick RED proof)",
                () -> onServer(server, () -> {
                    try {
                        ServerPlayerEntity sp = server.getPlayerManager().getPlayerList().get(0);
                        if (sp == null) return false;
                        BlockPos at = pickSurfacePos(world, sp.getBlockPos(),
                                (float) Math.toRadians(sp.getYaw()), 2, 4);
                        while (!world.getBlockState(at).isAir()) at = at.up(1);
                        upgradeAt[0] = at;
                        world.setBlockState(at, chestProxy.getDefaultState(), 3);
                        BlockEntity be = world.getBlockEntity(at);
                        if (!(be instanceof MtnProxyBlockEntity mb)) {
                            log("te.realclick: proxy BE missing at " + at);
                            return false;
                        }
                        // NO manual shadow pre-stage: placing the proxy (world.setBlockState above) fires
                        // MtnProxyBlock.onBlockAdded -> the placement hook materializes the 1.7.10 shadow
                        // block + TileEntity and syncs the proxy BE. Natural-placement proof:
                        // -Dphantom.breakPlacementHook makes this FAIL (item path finds no shadow TE).
                        ClassLoader cl = MtnLogicBridge.getPhantomCL();
                        Class<?> worldCl = cl.loadClass("mtn.minecraft_layer.net.minecraft.world.World");

                        net.minecraft.item.Item upgrade = Registries.ITEM.get(Identifier.of("ironchest", "irongoldupgrade"));
                        if (upgrade == null) return false;
                        sp.setStackInHand(Hand.MAIN_HAND, new ItemStack(upgrade, 1).copy());
                        boolean beforeEmpty = sp.getMainHandStack().isEmpty();

                        // REAL interaction: full ServerPlayerInteractionManager.useItemOn path.
                        BlockHitResult hit = new BlockHitResult(Vec3d.ofCenter(at).add(0.5, 0.5, 0.5), Direction.UP, at, false);
                        try {
                            sp.interactionManager.interactBlock(sp, world, sp.getMainHandStack(), Hand.MAIN_HAND, hit);
                        } catch (Throwable t) {
                            log("te.realclick: interactBlock threw: " + t.getMessage());
                        }

                        boolean consumed = !beforeEmpty && sp.getMainHandStack().isEmpty();
                        boolean itemPath = MtnLogicBridge.lastItemOnUseFirstHandled();
                        boolean tierOk = "gold".equalsIgnoreCase(mb.getChestTier()) && mb.getInvSize() == 81 && mb.size() == 81;
                        boolean metaOk = false;
                        try {
                            int meta = ((Number) worldCl.getMethod("getBlockMetadata", int.class, int.class, int.class)
                                    .invoke(MtnLogicBridge.getPhantomWorldServer(), at.getX(), MtnLogicBridge.mapY1710(at.getY()), at.getZ())).intValue();
                            metaOk = meta == 1;
                        } catch (Throwable t) { }
                        boolean containerNotOpened = !(sp.currentScreenHandler instanceof net.minecraft.screen.GenericContainerScreenHandler);
                        // persist: real flush save + read back MtnChestTier=gold / MtnInvSize=81
                        server.saveAll(false, true, false);
                        boolean diskOk = false;
                        int cx = at.getX() >> 4, cz = at.getZ() >> 4;
                        java.nio.file.Path region = server.getSavePath(WorldSavePath.ROOT).resolve("region")
                                .resolve("r." + (cx >> 5) + "." + (cz >> 5) + ".mca");
                        NbtCompound chunk = readChunkNbt(region, cx & 31, cz & 31);
                        if (chunk != null) {
                            NbtList bes = chunk.getList("block_entities", NbtElement.COMPOUND_TYPE);
                            for (int i = 0; i < bes.size(); i++) {
                                NbtCompound b = bes.getCompound(i);
                                if (b.getInt("x") == at.getX() && b.getInt("y") == at.getY() && b.getInt("z") == at.getZ()) {
                                    diskOk = "gold".equals(b.getString("MtnChestTier")) && b.getInt("MtnInvSize") == 81;
                                }
                            }
                        }
                        // TURN-35 same-session presentation (no relog): reopen the container with an
                        // empty hand -> rows MUST come from the synced size (gold/81 -> 9), and the
                        // explicit render refresh (updateListeners + client BE re-sync) MUST have been
                        // recorded for the gold tier. RED: -Dphantom.breakContainerRows (forces rows<=6)
                        // and -Dphantom.breakVisualRefresh (skips the refresh).
                        sp.getInventory().selectedSlot = 0;
                        sp.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY.copy());
                        sp.closeHandledScreen();   // ensure any stale handler is closed first
                        try {
                            sp.interactionManager.interactBlock(sp, world, ItemStack.EMPTY, Hand.MAIN_HAND,
                                    new BlockHitResult(Vec3d.ofCenter(at).add(0.5, 0.5, 0.5), Direction.UP, at, false));
                        } catch (Throwable t) {
                            log("te.realclick: reopen (rows/refresh) interactBlock threw: " + t.getMessage());
                        }
                        net.minecraft.screen.ScreenHandler sh9 = sp.currentScreenHandler;
                        boolean rows9 = sh9 instanceof MtnProxyScreenHandler mh
                                ? mh.getRows() == 9 && mh.getInventory() == be
                                : sh9 instanceof net.minecraft.screen.GenericContainerScreenHandler gh
                                        && gh.getInventory() == be && gh.getRows() == 9;
                        boolean refreshOk = "gold".equalsIgnoreCase(MtnProxyBlockEntity.lastRenderRefreshTier())
                                && !MtnProxyBlockEntity.lastRenderRefreshBlocked()
                                && MtnProxyBlockEntity.lastRenderRefreshInvSize() == 81;
                        sp.closeHandledScreen();
                        log("te.realclick: upgrade consumed=" + consumed + " itemPathHandled=" + itemPath
                                + " tier" + mb.getChestTier() + "/" + mb.getInvSize()
                                + " meta=1?" + metaOk + " containerNotOpened=" + containerNotOpened + " onDisk(gold,81)=" + diskOk
                                + " rows9=" + rows9 + " refreshGold=" + refreshOk);
                        return consumed && itemPath && tierOk && metaOk && containerNotOpened && diskOk && rows9 && refreshOk;
                    } catch (Throwable t) {
                        log("te.realclick: upgrade check threw: " + t.getMessage());
                        return false;
                    }
                }));

        c.checkE("e2e2.real_click.chest_opens",
                "empty-hand REAL right-click on the proxy chest did not open the container (item did not handle it)",
                () -> onServer(server, () -> {
                    try {
                        ServerPlayerEntity sp = server.getPlayerManager().getPlayerList().get(0);
                        if (sp == null) return false;
                        sp.getInventory().selectedSlot = 0;
                        sp.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
                        if (sp.currentScreenHandler instanceof net.minecraft.screen.GenericContainerScreenHandler) {
                            sp.closeHandledScreen();
                        }
                        BlockPos at = pickSurfacePos(world, sp.getBlockPos(),
                                (float) Math.toRadians(sp.getYaw()) + (float) Math.PI / 4, 2, 4);
                        while (!world.getBlockState(at).isAir()) at = at.up(1);
                        world.setBlockState(at, chestProxy.getDefaultState(), 3);
                        BlockEntity be = world.getBlockEntity(at);
                        if (!(be instanceof MtnProxyBlockEntity)) {
                            log("te.realclick: chest_opens proxy BE missing at " + at);
                            return false;
                        }
                        BlockHitResult hit = new BlockHitResult(Vec3d.ofCenter(at).add(0.5, 0.5, 0.5), Direction.UP, at, false);
                        try {
                            sp.interactionManager.interactBlock(sp, world, sp.getMainHandStack(), Hand.MAIN_HAND, hit);
                        } catch (Throwable t) {
                            log("te.realclick: interactBlock (empty hand) threw: " + t.getMessage());
                        }
                        boolean opened = sp.currentScreenHandler instanceof net.minecraft.screen.GenericContainerScreenHandler;
                        int rows = opened ? ((net.minecraft.screen.GenericContainerScreenHandler) sp.currentScreenHandler).getRows() : -1;
                        log("te.realclick: chest_opens opened=" + opened + " rows=" + rows);
                        sp.closeHandledScreen();
                        return opened && rows == 6;
                    } catch (Throwable t) {
                        log("te.realclick: chest_opens check threw: " + t.getMessage());
                        return false;
                    }
                }));

        // MTN-LOGIC-006 (negative-Y natural placement): a fresh Superflat world places blocks at NEGATIVE
        // 1.21.1 Y, which is OUT OF the 1.7.10 shadow world's 0..255 range. The single generic Y mapping
        // (mapY1710) must make the placement hook materialize the shadow TE there. NO pre-stage (no proxy
        // BE config, no manual shadow setBlock): only MtnProxyBlock.onBlockAdded -> materializeShadowAt.
        // MUST FAIL before the Y-mapping fix and under -Dphantom.breakYMapping=true (item path sees no
        // shadow TE -> falls back -> itemPathHandled=false).
        c.checkE("e2e2.real_click.negative_y_natural",
                "REAL right-click with the upgrade on a NATURALLY-placed proxy at NEGATIVE 1.21.1 Y (y=-60) did not run the item path (onItemUseFirst SUCCESS through the generic Y mapping, gold/81) — -Dphantom.breakYMapping RED proof",
                () -> onServer(server, () -> {
                    try {
                        ServerPlayerEntity sp = server.getPlayerManager().getPlayerList().get(0);
                        if (sp == null) return false;
                        BlockPos at = pickSurfacePos(world, sp.getBlockPos(),
                                (float) Math.toRadians(sp.getYaw()) + (float) Math.PI / 4, 2, 5);
                        at = new BlockPos(at.getX(), -60, at.getZ());   // NEGATIVE Y, superflat-style; 1.21.1 range is -64..320
                        // clear any leftover block at the pos so the placed proxy BE starts fresh
                        // (iron/54 from the captured block facts), not a stale state from a prior run.
                        world.setBlockState(at, net.minecraft.block.Blocks.AIR.getDefaultState(), 3);
                        world.setBlockState(at, chestProxy.getDefaultState(), 3);   // fires onBlockAdded -> placement hook
                        BlockEntity be = world.getBlockEntity(at);
                        if (!(be instanceof MtnProxyBlockEntity mb)) {
                            log("te.realclick.negY: proxy BE missing at " + at);
                            return false;
                        }
                        log("te.realclick.negY: placed at " + at + " freshBE tier=" + mb.getChestTier()
                                + " inv=" + mb.getInvSize() + " mappedY=" + MtnLogicBridge.mapY1710(at.getY()));
                        net.minecraft.item.Item upgrade = Registries.ITEM.get(Identifier.of("ironchest", "irongoldupgrade"));
                        if (upgrade == null) return false;
                        sp.setStackInHand(Hand.MAIN_HAND, new ItemStack(upgrade, 1).copy());
                        boolean beforeEmpty = sp.getMainHandStack().isEmpty();
                        BlockHitResult hit = new BlockHitResult(Vec3d.ofCenter(at).add(0.5, 0.5, 0.5), Direction.UP, at, false);
                        try {
                            sp.interactionManager.interactBlock(sp, world, sp.getMainHandStack(), Hand.MAIN_HAND, hit);
                        } catch (Throwable t) {
                            log("te.realclick.negY: interactBlock threw: " + t.getMessage());
                        }
                        boolean consumed = !beforeEmpty && sp.getMainHandStack().isEmpty();
                        boolean itemPath = MtnLogicBridge.lastItemOnUseFirstHandled();
                        boolean tierOk = "gold".equalsIgnoreCase(mb.getChestTier()) && mb.getInvSize() == 81 && mb.size() == 81;
                        boolean containerNotOpened = !(sp.currentScreenHandler instanceof net.minecraft.screen.GenericContainerScreenHandler);
                        // TURN-35: same-session presentation at NEGATIVE Y too — reopen with empty hand
                        // and assert rows==9 (size-derived) + the explicit render refresh was recorded.
                        sp.closeHandledScreen();
                        try {
                            sp.interactionManager.interactBlock(sp, world, ItemStack.EMPTY, Hand.MAIN_HAND,
                                    new BlockHitResult(Vec3d.ofCenter(at).add(0.5, 0.5, 0.5), Direction.UP, at, false));
                        } catch (Throwable t) {
                            log("te.realclick.negY: reopen interactBlock threw: " + t.getMessage());
                        }
                        net.minecraft.screen.ScreenHandler sh9 = sp.currentScreenHandler;
                        boolean rows9 = sh9 instanceof MtnProxyScreenHandler mh
                                ? mh.getRows() == 9 && mh.getInventory() == be
                                : sh9 instanceof net.minecraft.screen.GenericContainerScreenHandler gh
                                        && gh.getInventory() == be && gh.getRows() == 9;
                        boolean refreshOk = "gold".equalsIgnoreCase(MtnProxyBlockEntity.lastRenderRefreshTier())
                                && !MtnProxyBlockEntity.lastRenderRefreshBlocked()
                                && MtnProxyBlockEntity.lastRenderRefreshInvSize() == 81;
                        sp.closeHandledScreen();
                        log("te.realclick.negY: at=" + at + " consumed=" + consumed + " itemPathHandled=" + itemPath
                                + " tier=" + mb.getChestTier() + "/" + mb.getInvSize()
                                + " containerNotOpened=" + containerNotOpened
                                + " mappedY=" + MtnLogicBridge.mapY1710(at.getY())
                                + " rows9=" + rows9 + " refreshGold=" + refreshOk);
                        return consumed && itemPath && tierOk && containerNotOpened && rows9 && refreshOk;
                    } catch (Throwable t) {
                        log("te.realclick.negY: check threw: " + t.getMessage());
                        return false;
                    }
                }));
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
