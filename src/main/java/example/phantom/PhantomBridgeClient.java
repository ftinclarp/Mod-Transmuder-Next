package example.phantom;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendereregistry.v1.BlockEntityRendererRegistry;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.render.block.entity.ChestBlockEntityRenderer;
import net.minecraft.client.render.block.entity.BlockEntityRenderer;
import net.minecraft.client.util.ScreenshotRecorder;
import net.minecraft.item.Item;
import net.minecraft.item.ItemGroup;
import net.minecraft.item.ItemGroups;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.Collection;

/**
 * Fabric client hooks (TEST-ONLY, gated by -Dphantom.* properties).
 *
 * <p><b>-Dphantom.close_1211_secs=N</b> (N&gt;0): T-5.1 HOOK 3 — N seconds after client start,
 * call the 1.21.1 client's REAL window-close path (getWindow().close()) ONCE.
 *
 * <p><b>-Dphantom.touch=true</b>: TOUCH-001 — visual touch of the 1.21.1 proxy registry bridge.
 * Waits for the title screen, loads the existing "New World" save via the real integrated-server
 * loader, materialises the creative tabs (ItemGroups.updateDisplayContext, no GUI opened), places
 * mtn_example:myblock / mtn_example:mychest_block in front of the player, holds
 * mtn_example:myitem in the main hand, saves one screenshot (ScreenshotRecorder -&gt;
 * &lt;runDirectory&gt;/screenshots/TOUCH-world.png) and cleanly stops the client with
 * scheduleStop() (never getWindow().close()).
 *
 * <p>OFF by default: no property =&gt; no tick handler registered at all.
 */
public class PhantomBridgeClient implements ClientModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("phantom-bridge");

    @Override
    public void onInitializeClient() {
        // TURN-52 / GLOBAL FIX Phase 1: ALL dev hooks/automation (selftest, smoke, touch, idle_secs,
        // close_1211_secs, world-driver, /give, onUse stubs) live in the TESTMOD PhantomDevClientHooks,
        // armed below by ONE reflective call (testmod jar absent in production -> arm is a no-op).
        // The world-join SHADOW WARM-UP below is BOOTSTRAP, not dev automation: ON by default, no flags,
        // it never /gives /setBlock /clicks /stubs.
        // TURN-52 / GLOBAL FIX Phase 1: NO simulated 1.21.1 screens for the bridged 1.7.10 GuiContainers.
        // The proxy block FAIL-FASTs on use (MtnUnsupported.failGui -> "FAIL: unsupported GuiContainer");
        // the old MtnProxyChestScreen/MtnProxyScreenHandler moved to the testmod dev harness.
        // MTN-LOGIC-006 / TURN-38 (#1): world-join SHADOW WARM-UP is BOOTSTRAP — enabled by default with
        // NO -D flags, exactly like the bootstrap dim/registry setup. It pre-creates the single 1.7.10
        // shadow world / stub IN THE BACKGROUND at world join so the first naturally-placed chest never
        // stalls on lazy shadow bootstrap. It does NOT /give, does NOT setBlock, does NOT click/open a
        // world, does NOT create a synthetic player, and does NOT mutate world/inventory. Real automation
        // (selftest, world-driver, /give, place/click/break, synthetic stub, gui1211) stays behind
        // -Dphantom.selftest=true.
        try {
            ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
                try {
                    MtnLogicBridge.warmUpShadowWorld();
                } catch (Throwable t) {
                    LOG.warn("phantom.logic: world-join shadow warm-up failed (swallowed): " + t.getMessage());
                }
            });
            LOG.info("phantom.bridge: world-join shadow warm-up armed (bootstrap, ON by default, async)");
        } catch (Throwable t) {
            LOG.warn("phantom.bridge: world-join shadow warm-up arm failed: " + t.getMessage());
        }
        // MTN-VISUAL-002: register the generated pack as an ALWAYS_ENABLED builtin pack at client
        // init, i.e. BEFORE the first resource reload/bake (not from CLIENT_STARTED).
        MtnVisual.installPack();
        // TURN-52 / GLOBAL FIX Phase 1: FAIL-FAST BER — the 1.7.10 TileEntitySpecialRenderer is NOT
        // simulated. The registered renderer draws nothing and logs
        // "FAIL: unsupported TileEntitySpecialRenderer ..." naming the real TESR (probe output).
        try {
            if (PhantomBridge.phantomTeProxyBeTypeRegistered()) {
                BlockEntityRendererRegistry.INSTANCE.register(PhantomBridge.teProxyBlockEntityType(),
                        ctx -> MtnUnsupported.failRenderer());
                LOG.error("phantom.visual: registered FAIL-FAST BER for phantom:te_proxy"
                        + " (unsupported TESR(s): " + MtnUnsupported.tesrSummary()
                        + "; block renderTypes: " + MtnUnsupported.renderTypeSummary() + ")");
            }
        } catch (Throwable t) {
            LOG.error("phantom.visual: FAIL-FAST BER registration failed: " + t);
        }
        // GLOBAL FIX Phase 1: dev-only lives in the TESTMOD. One reflective arm (dev classpath only).
        try {
            Object dev = Class.forName("example.phantom.PhantomDevClientHooks").getDeclaredConstructor().newInstance();
            dev.getClass().getMethod("onInitializeClient").invoke(dev);
        } catch (ClassNotFoundException e) {
            LOG.info("phantom.bridge: PhantomDevClientHooks absent (production jar) — no dev hooks armed");
        } catch (Throwable t) {
            LOG.warn("phantom.bridge: PhantomDevClientHooks arm failed: " + t.getMessage());
        }
    }

    // ---- the following are TESTMOD-only (moved to PhantomDevClientHooks) ----
    // registerTouch / act / verifyPlaced / describe / fmt  (development automation)
}
