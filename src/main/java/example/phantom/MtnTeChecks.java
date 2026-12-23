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
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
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
        float yawRad = (float) Math.toRadians(mc.player.getYaw());
        int dsx = Math.round(-(float) Math.sin(yawRad));
        int dsz = Math.round((float) Math.cos(yawRad));
        if (dsx == 0 && dsz == 0) dsz = 1;
        BlockPos base = mc.player.getBlockPos();
        BlockPos pos = null;
        for (int dist = 9; dist <= 13 && pos == null; dist++) {
            int x = base.getX() + dsx * dist;
            int z = base.getZ() + dsz * dist;
            int topY = world.getTopY(Heightmap.Type.MOTION_BLOCKING, x, z);
            BlockPos cand = new BlockPos(x, topY, z);
            if (world.getBlockState(cand).isAir() && world.getBlockState(cand.up()).isAir()
                    && world.isChunkLoaded(x >> 4, z >> 4)) {
                pos = cand;
            }
        }
        if (pos == null) {
            final BlockPos fallback = new BlockPos(base.getX() + dsx * 9, base.getY() + 6, base.getZ() + dsz * 9);
            pos = fallback;
        }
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
