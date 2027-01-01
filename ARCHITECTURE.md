# MTN Architecture & Adaptation Boundary

Status: GLOBAL FIX — Phase 0 (baseline) / Phases 1–2+ in flight.
Baseline tag (all four repos): `baseline/pre-shim`.

## Repositories

| Repo | role |
|------|------|
| `Mod-Transmuder-Next` | 1.21.1 host Fabric mod (bridge logic, proxy blocks/items, fail-fast) |
| `MTN-transformer-1.7.10` | bytecode transformer (SRG->MCP remap + namespace relocation), bundles `/srgmcp` |
| `MTN-layer-1.7.10` | relocated, MCP-named 1.7.10 Minecraft API the transformer re-targets mods against |
| `MTN-fake-api-1.7.10` | 1.7.10 API shim used at compile time |

## The rule (binding)

- **Adaptation boundary is the client API 1.7.10** — `Tessellator`, the `GL11` subset,
  `bindTexture`, `FontRenderer`, `Gui` primitives. Mod logic runs **as-is**.
- **Only bytecode transformation is allowed**: SRG→MCP remap (equivalent to FML's
  `RuntimeDeobfuscationTransformer`) plus namespace relocation. No behavioral
  replacement/patching of mod classes.
- **No silent fallback**: an unsupported API must FAIL-FAST with a log
  `FAIL: unsupported <api> <caller class>` and refuse to render/open. Never imitate.
- **No mod-specific facts in prod logic**: no modid, no tier strings, no asset-path
  conventions, no pixel constants, no `meta == N`. The manifest produced from bytecode
  is the **only** wiring source.

## Phase plan

- **Phase 0 (done here)**: baseline tags + this document.
- **Phase 1 (committed)**: remove simulation (`MtnChestRenderer`, `MtnProxyChestScreen`,
  generic 9xN screen-handler behavior, `-Dphantom.breakChest*` hooks) from the prod
  path; fail-fast in the proxy BE renderer and screen registration; real-client FAIL log
  naming the actual unsupported classes; gap list (no re-implementation).
- **Phase 2 (committed)**: ASM-tree manifest scanner (wiring only) → `reports/MTN-mod-manifest.json`:
  TESR bindings (class + render methods + bound TE), GuiContainer/Container (+ MCP names for
  transferStackInSlot/onContainerClosed/drawGuiContainerBackgroundLayer), ResourceLocation/texture
  constants, `registerIcons`, `getSubBlocks`, `getRenderType`, IGuiHandler, item render helper.
  No behavior (`tools/ManifestScanner.java` in the transformer repo).
- **Phase 3**: client API shims at the boundary. Step 3.0 (done): the real render path is the
  TileEntitySpecialRenderer (`TileEntityIronChestRenderer.render` via
  `TileEntityRendererDispatcher.renderTileEntity`) for placed/animated blocks, and the
  TileEntityRendererChestHelper item path (`IronChestRenderHelper.renderChest`) for items/creative
  icons — the mod registers NO ISimpleBlockRenderingHandler (proven by load-time call counters,
  `reports/MTN-GLOBAL-FIX-003-Phase3-step30.md`). Steps 3.1+ implement the shim (Tessellator /
  GL11-subset / bindTexture / FontRenderer / Gui → host buffer + MatrixStack), 3.3 runtime slot
  capture, 3.4 icons — still never touching mod classes.

## Invariants that must hold

- The CurseForge SRG jar is deployed byte-identical everywhere (sha
  `a300fcf2c43ab26eb1eb380a13efdcc6c1c46f0a502da219a4b58337df52ef7b`).
- The SRG→MCP conflict fix (Relocator + layer-declared validation, e.g.
  `field_72995_K -> isRemote`) stays intact.
- Prod jar carries no dev harness (`worldDriven` / `interactBlock` / `setStackInHand` /
  `forceShadowStub` = 0).
