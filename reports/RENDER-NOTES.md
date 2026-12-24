# MTN-RENDER-001 render notes (checkpoint)

State: DONE — selftest 68/68 PASS (6 new `render.chest_*` checks) verified by `./scripts/run-headless.sh -Dphantom.selftest=true` (exit 0, BUILD SUCCESSFUL).
Files checked (ranges): PhantomBridge.java facts/probe/proxy-ctor; MtnVisual.java generator
(signature/installPack/generateModels/ensureChestTexture); MtnProxyBlock.java (whole, 123 lines);
MtnProxyBlockEntity.java (whole, 240 lines); PhantomBridgeClient.java (whole); build.gradle 149-189;
PhantomSelftest.java 1-70, 355-490, 547-700; MtnGuiChecks.java 60-115, 179-231.
Generated: assets/ironchest/textures/entity/chest/iron.png (byte-identical to model/ironchest.png),
models/block/blockironchest_empty.json, blockstates/blockironchest.json with 4 facing variants.
Renderer: MtnChestRenderer (vanilla single-chest ModelPart bottom/lid/lock from
ChestBlockEntityRenderer.getSingleTexturedModelData, entity-cutout layer
<mod>:textures/entity/chest/<tier>.png, FACING rotation, ChestLidAnimator -> getAnimationProgress,
synced block event type 1).
RED PROOFS (non-tautological): -Dphantom.breakChestRenderer=true -> render.chest_ber_registered FAIL
(1 failure, exit 1); -Dphantom.breakChestTexture=true -> render.chest_geometry_scale/facing/lid +
visual.models_resolve FAIL (4 failures, exit 1). Reverting both flags -> 68/68 PASS.
Screenshots saved by selftest: reports/VISUAL-1211-chest-world.png, reports/GUI-1211-open.png,
reports/GUI-1211-reopen.png.
Dist: MTN-dist/mods/mod-transmuder-next.jar refreshed to build/libs hash
8c2f1b32... (196515 bytes).
Next: commit + push fast-forward; trees clean; append deferred gaps to MIGRATION-ISSUES.md.
UNVERIFIED: none.
