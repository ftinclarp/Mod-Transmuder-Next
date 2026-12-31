# MTN-SRG-001 — real CurseForge SRG IronChest as the canonical fixture + SRG->MCP remap proof (TURN-50)

Goal reset: MTN runs a NORMAL CurseForge 1.7.10 jar (reobfuscated, SRG member names) on 1.21.1. The old
`ironchest-1.7.10.jar` was a dev/MCP-named fixture (native Forge 1.7.10 crashed: NoSuchFieldError `dirt`,
mcmod.info `${modVersion}` placeholders). Canonical fixture is now the real SRG jar:
`ironchest-1.7.10-6.0.62.742-universal.jar` sha256 `a300fcf2c43ab26eb1eb380a13efdcc6c1c46f0a502da219a4b58337df52ef7b`
(confirmed SRG: `getstatic net/minecraft/init/Blocks.field_150346_d`, not dirt).

## Item 2 — fixture swap (DONE)
- dev/MCP jar removed from `run/mods`, `MTN-next/minecraft/mods`, `MTN-dist/mods` -> preserved as a clearly
  marked dev fixture OUTSIDE mods/: `MTN-dev-fixtures/ironchest-1.7.10.devMCP-fixture.jar` (+ README).
- the SRG universal jar installed as the SINGLE IronChest in all three mods/ dirs (+ MTN-reference, which
  already had only it). Byte-identical: sha256 `a300fcf2…` in every mods/ dir. No duplicate modid/classes.
- new `mtn-transformer-1.7.10.jar` (bundled srgmcp union) synced to instance + MTN-dist.

## Item 3/4 — SRG->MCP remap path audit + proof (DONE, dry/static)
Pipeline (unchanged, generic): mod jar -> `Relocator.remapJar` pre-relocation (namespace relocation +
SRG->MCP) -> relocated jar on the phantom CL -> FML discovery -> per-class Relocator idempotent re-run.
Maps: configured MCP conf dir (wins, default mcp908) MERGED with the bundled canonical union resources
`/srgmcp/{fields,methods}.csv` inside mtn-transformer-1.7.10.jar (fills every gap; no external conf needed).

Merge-count audit (keyed by SRG name, side-0 client preference):
  fields:  mcp908 lines=6502 unique=3997 ; mcp_stable_12 lines=4791 unique=4791 ; merged=4946 (>= max) OK
  methods: mcp908 lines=6504 unique=3889 ; mcp_stable_12 lines=4819 unique=4819 ; merged=4949 (>= max) OK
  (the earlier "6504 vs 4949" scare was raw-LINE count vs unique-SRG-key count; merged is the union).
  Conflicts (same SRG -> different MCP name between tables): 65 fields / 88 methods. MCP-conf-wins keeps the
  layer's naming base; stable_12 fills only absent keys (e.g. func_147452_c->addBlockEvent,
  func_145979_i->checkForAdjacentChests, field_145987_o->numPlayersUsing — all layer-verified).

DiagSrg (tools/shadow-tick-diag/DiagSrg.java) runs the ACTUAL Relocator on the byte-identical SRG jar:
  classes=35 totalFields=166 totalMethods=182  (all field_*/func_* references remapped)
  verified at ASM instruction level: `getstatic mtn/minecraft_layer/net/minecraft/init/Blocks.dirt`
    (field_150346_d -> dirt), func_70302_i_ -> getSizeInventory, etc.
  leftover live SRG refs (7, all client-render SRG-PRESERVED):
    TileEntitySpecialRenderer.field_147501_a, TileEntityRendererDispatcher.field_147560_j/147561_k/147558_l
    -> the LAYER declares the SAME SRG names (MCP never deobfuscated these private client render fields),
    so they RESOLVE; never executed in the headless shadow (MTN 1.21.1 renders its own proxies).
  TRULY-UNRESOLVED = []  -> RESULT: PASS

## Item 3/4 full-load harness (dry, real staging + discovery) — DONE
`Diag2 --stagemods --regs` mirrors the production staging leg on the SRG jar:
  staged 1 relocated mod jar(s) into <gamedir>/relocated-mods
  [phantom-relocate] cpw/mods/ironchest/* fields=0 methods=0 (idempotent; pre-remap already done) — NO
    unmapped on ItemChestChanger/TileEntityIronChest/BlockIronChest/IronChestType after the union fix
  FML discovery: "Attempting connection with missing mods [mcp, FML, Forge, IronChest]" -> mod found
  loadMods done -> preinit done -> init/AVAILABLE done -> Loader state = AVAILABLE
  REGISTRY: itemRegistry=325 blockRegistry=172
    ironchest-items=[IronChest:BlockIronChest, IronChest:ironGoldUpgrade, IronChest:woodCopperUpgrade,
      IronChest:diamondCrystalUpgrade, IronChest:diamondObsidianUpgrade, IronChest:goldDiamondUpgrade,
      IronChest:copperIronUpgrade, IronChest:copperSilverUpgrade, IronChest:silverGoldUpgrade,
      IronChest:woodIronUpgrade]
    ironchest-blocks=[IronChest:BlockIronChest]
  NO NoSuchFieldError / NoSuchMethodError / LinkageError anywhere.
  (The real jar has MORE upgrade types than the dev fixture — copper/silver tiers included; generic
   discovery auto-adapts; zero IronChest hardcoding in prod.)

## Item 1 + 5 (need the HUMAN, in-game, in this session where game launch hangs on GLFW/XWayland)
See the checklist at the bottom of RUNNING_SETUP.md / below.
