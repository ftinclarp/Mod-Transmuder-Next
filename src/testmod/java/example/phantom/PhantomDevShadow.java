package example.phantom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * TURN-38 (B): DEV-ONLY "force the runtimeOnly Unsafe-stub shadow path" helper for the dev shadow
 * check (MtnTeChecks "dev.shadow_unsafe_stub"). Lives in the TESTMOD source set so the production jar
 * carries zero such automation (the former MtnLogicBridge.forceShadowStub was removed from prod). It
 * reuses the package-private core bootstrap of MtnLogicBridge (buildMinecraftStub/createShadowServer).
 */
public final class PhantomDevShadow {
    private PhantomDevShadow() { }

    private static final Logger LOG = LoggerFactory.getLogger("phantom-logic");

    /** Force the RE-free Unsafe-stub shadow path (manual-gameplay path) for the dev shadow check. */
    public static boolean forceShadowStub(ClassLoader cl) {
        if (MtnLogicBridge.getPhantomWorldServer() != null) {
            LOG.info("phantom.logic: forceShadowStub — shadow world already present; reusing it");
            return true;
        }
        Object mc = MtnLogicBridge.buildMinecraftStub(cl);
        if (mc == null) return false;
        return MtnLogicBridge.createShadowServer(cl, mc);
    }
}
