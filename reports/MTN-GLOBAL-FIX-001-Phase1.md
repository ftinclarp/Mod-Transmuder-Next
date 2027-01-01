# MTN-GLOBAL-FIX-001 — Phase 0 + Phase 1 (baseline, fail-fast, gap list)

Companion to `ARCHITECTURE.md` (the binding rule lives there). Baseline tag: `baseline/pre-shim`
(all four repos). This report captures Phase 1 — simulation removed, FAIL-FAST in place, the raw
FAIL log naming the mod's ACTUAL unsupported classes, and the gap list (no re-implementation).

## Phase 1 changes (commit)

- **Removed from the prod path**: `MtnChestRenderer`, `MtnProxyChestScreen`, `MtnProxyScreenHandler`
  (generic 9xN screen-handler behavior) — all three moved to the TESTMOD dev harness; the prod proxy
  block no longer opens any simulated 1.21.1 container screen.
- **Removed all `-Dphantom.breakChest*` / `breakTeOpen` / `breakContainerRows` hooks** from prod
  (breakChestLid, breakChestTexture, breakChestBounds, breakChestRenderer, ...). Dev hooks
  (selftest / smoke / touch / idle_secs / close_1211_secs) moved to TESTMOD `PhantomDevClientHooks`;
  prod keeps a single reflective arm (absent class = no-op in production).
- **FAIL-FAST instead of simulation**:
  - `MtnUnsupported.probeUnsupported(cl)` runs once on the loaded 1.7.10 runtime + mod jar
    (read-only: reflection over registries + constant-pool class scan; zero behaviour) and logs
    `FAIL: unsupported <api> <caller class>` + refuses to render/open.
  - The proxy BER is a FAIL-FAST renderer (draws nothing; logs the real TESR once).
  - `MtnProxyBlock.onUse` refuses to open a screen: `FAIL: unsupported GuiContainer ...`.

## Raw fail-fast log (SRG jar, fml init + this probe)

Run: `Diag2 <gamedir> run/mods <payload> srgmods <payload> --fml --mods --stagemods --unsupported`
(1.7.10 FML Loader reaches AVAILABLE with the real SRG IronChest loaded; the probe below is the same
read-only discovery the host `MtnUnsupported` runs).

```
[diag] init/AVAILABLE done
[diag] Loader state = AVAILABLE
[diag] FAIL: unsupported TileEntitySpecialRenderer cpw.mods.ironchest.client.TileEntityIronChestRenderer (bound to TE cpw.mods.ironchest.TileEntityIronChest) caller=cpw.mods.ironchest.TileEntityIronChest - refusing to render
[diag] FAIL: unsupported TileEntitySpecialRenderer cpw.mods.ironchest.client.TileEntityIronChestRenderer (bound to TE cpw.mods.ironchest.TileEntityGoldChest) caller=cpw.mods.ironchest.TileEntityGoldChest - refusing to render
[diag] FAIL: unsupported TileEntitySpecialRenderer cpw.mods.ironchest.client.TileEntityIronChestRenderer (bound to TE cpw.mods.ironchest.TileEntityDiamondChest) caller=cpw.mods.ironchest.TileEntityDiamondChest - refusing to render
[diag] FAIL: unsupported TileEntitySpecialRenderer cpw.mods.ironchest.client.TileEntityIronChestRenderer (bound to TE cpw.mods.ironchest.TileEntityCopperChest) caller=cpw.mods.ironchest.TileEntityCopperChest - refusing to render
[diag] FAIL: unsupported TileEntitySpecialRenderer cpw.mods.ironchest.client.TileEntityIronChestRenderer (bound to TE cpw.mods.ironchest.TileEntitySilverChest) caller=cpw.mods.ironchest.TileEntitySilverChest - refusing to render
[diag] FAIL: unsupported TileEntitySpecialRenderer cpw.mods.ironchest.client.TileEntityIronChestRenderer (bound to TE cpw.mods.ironchest.TileEntityCrystalChest) caller=cpw.mods.ironchest.TileEntityCrystalChest - refusing to render
[diag] FAIL: unsupported TileEntitySpecialRenderer cpw.mods.ironchest.client.TileEntityIronChestRenderer (bound to TE cpw.mods.ironchest.TileEntityObsidianChest) caller=cpw.mods.ironchest.TileEntityObsidianChest - refusing to render
[diag] FAIL: unsupported TileEntitySpecialRenderer cpw.mods.ironchest.client.TileEntityIronChestRenderer (bound to TE cpw.mods.ironchest.TileEntityDirtChest) caller=cpw.mods.ironchest.TileEntityDirtChest - refusing to render
[diag] UNSUPPORTED-TESR: 9 mod TESR binding(s)
[diag] FAIL: unsupported block renderType 22 for IronChest:BlockIronChest caller=cpw.mods.ironchest.BlockIronChest - refusing to render
[diag] UNSUPPORTED-RENDERTYPE: 1 mod block(s) with renderType != 0
[diag] FAIL: unsupported GuiContainer cpw.mods.ironchest.client.GUIChest (extends GuiContainer) caller=cpw.mods.ironchest.client.GUIChest - refusing to open
[diag] UNSUPPORTED-GUI: [cpw.mods.ironchest.client.GUIChest] ; containers=[cpw.mods.ironchest.ContainerIronChest]
```

(The real client prints the same lines from the host probe at phantom-boot; on a chest right-click it
additionally logs the `failGui` line. The GUI class is `cpw.mods.ironchest.client.GUIChest` — the user
note said "GuiChest"; the actual class name is GUIChest.)

## Gap list — what the mod ACTUALLY needs (data, NOT re-implemented)

Extracted read-only from the SRG jar bytes / loaded runtime. This is the boundary API surface the
manifest (Phase 2) will wire.

| # | API | mod class(es) | evidence |
|---|-----|---------------|----------|
| 1 | tile-entity special renderer (TESR) | `cpw.mods.ironchest.client.TileEntityIronChestRenderer extends TileEntitySpecialRenderer` — `render(TileEntityIronChest, ...)`, static `locations: Map<IronChestType,ResourceLocation>` (per-tier textures), `func_147499_a` bindTexture | FAIL log; javap |
| 1b | item render helper | `IronChestRenderHelper extends TileEntityRendererChestHelper`, `func_147715_a(Block,int,float)` | javap |
| 2 | block render type | `BlockIronChest.func_149645_b() = 22` (chest path) | FAIL log; javap |
| 3 | icons / registerIcons | `BlockIronChest.func_149651_a(IIconRegister)` over `IronChestType.values()`, `func_149691_a(side,meta)` `IIcon[][]`; per-tier texture names from `IronChestType` (`goldchest`, `diamondchest`, ...) | javap + constant pool |
| 4 | GUI (GuiContainer) | `cpw.mods.ironchest.client.GUIChest extends GuiContainer` — `GUI` type enum, `getRowLength()`, `drawGuiContainerBackgroundLayer`, inner `ResourceList` (per-tier texture ResourceLocations) | FAIL log; javap |
| 5 | container + slot coordinates | `ContainerIronChest extends Container` — `layoutContainer(player,chest,type,x,y)`, `getNumColumns/getRowLength`, `func_82846_b` transferStackInSlot, `ValidatingSlot` inner | javap |
| 6 | item subtypes (getSubItems) | `BlockIronChest.func_149666_a(Item,CreativeTabs,List)` -> 8 metadata tiers | javap; turn-51 probe already threaded generically |
| 7 | openGui wiring | `IronChest.instance` (IGuiHandler): `EntityPlayer.openGui(IronChest.instance, 0, world,x,y,z)`; `CommonProxy.getClientGuiElement` -> GUIChest / `getServerGuiElement` -> ContainerIronChest | javap `func_149727_a` body |

Boundary APIs the mod needs (from the task rule): `Tessellator`, `GL11` subset, `bindTexture`,
`FontRenderer`, `Gui` primitives. Phase 2 extracts the exact constants (slot coords, ResourceLocations,
render-type, icon names) into `MTN-mod-manifest`; Phase 3+ implements them at the boundary inside the
layer — never by patching the mod classes.

## Delivery checks (Phase 1)

- Prod jar `d652ef3e339fec30` synced to run/mods + MTN-next instance + MTN-dist; transformer
  `2d859e809cec5b4f`; SINGLE IronChest byte-identical `a300fcf2...` everywhere.
- Prod hygiene: `worldDriven/interactBlock/setStackInHand/forceShadowStub = 0`; no
  `breakChest*/breakTeOpen/breakContainerRows` strings; sim classes absent.
- The TURN-51 SRG→MCP fix (Relocator + layer-declared validation) untouched.

## Human real-client checklist (Phase 1)

1. Boot with the SRG jar. Expected in the log (phantom probe at boot): the FAIL lines above naming
   `TileEntityIronChestRenderer`, renderType 22, `GUIChest`.
2. Right-click a chest: NO 1.21.1 chest GUI opens; log shows
   `FAIL: unsupported GuiContainer cpw.mods.ironchest.client.GUIChest ... - refusing to open`.
3. The chest block renders NOTHING (FAIL-FAST BER) — no imitation model.
4. Upgrades still work (1.7.10 logic runs as-is; only the GUI/render refuse).
