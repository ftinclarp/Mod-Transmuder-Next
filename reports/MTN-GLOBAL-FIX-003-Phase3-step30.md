# MTN-GLOBAL-FIX-003 — Phase 3, Step 3.0: the REAL render path (determined before shims)

Determined with the **instrumented phantom shadow CL** (`-Dphantom.instrument`, load-time entry
counters injected into mod + layer + lwjgl classes; no source changes, no behaviour change) on the
real CurseForge SRG jar (byte-identical `a300fcf2…`). Raw evidence:
[reports/MTN-GLOBAL-FIX-003-rptr-raw.log](</mnt/Storage/dev/projects/java/mtn/Mod-Transmuder-Next/reports/MTN-GLOBAL-FIX-003-rptr-raw.log>).

## Conclusion (what actually draws an IronChest)

**The mod does NOT use `ISimpleBlockRenderingHandler`.** Only ONE registration fires during the whole
boot: `ClientRegistry.bindTileEntitySpecialRenderer = 9` (first caller
`cpw.mods.ironchest.client.ClientProxy.registerTileEntitySpecialRenderer` — one per tier).
`RenderingRegistry.registerBlockHandler` / `MinecraftForgeClient.registerItemRenderer` =
**0 hits**. (`IronChestRenderHelper` is a `TileEntityRendererChestHelper` — the ITEM path, not a block
render handler.)

**Placed block / TE / open-close animation, per frame** (the drawn path):
```
TileEntityRendererDispatcher.cacheActiveRenderInfo = 1
TileEntityRendererDispatcher.renderTileEntity     = 1
TileEntityRendererDispatcher.getSpecialRenderer    = 5
cpw.mods.ironchest.client.TileEntityIronChestRenderer.render = 5     (mod per-tier render, as-is)
mtn.minecraft_layer...TextureManager.bindTexture   = 5
```
i.e. vanilla `RenderGlobal` → `TileEntityRendererDispatcher.renderTileEntity(te, pt)` →
`getSpecialRenderer(TE.class)` → the mod's **`TileEntityIronChestRenderer`** → binds the per-tier
texture and draws the chest (lid animation via partialTicks). The block `getRenderType() = 22` is the
standard chest special path routed to this TESR — no Forge custom renderer.

**Item / held / inventory / creative icon** (the other drawn path):
```
TileEntityRendererChestHelper.instance = cpw.mods.ironchest.client.IronChestRenderHelper
IronChestRenderHelper.renderChest(Block, meta, scale) -> per-meta TileEntityIronChest -> TileEntityIronChestRenderer.render -> bindTexture
RenderBlocks.renderBlockAsItem(Block, meta, scale)     = 1   (block-as-item entry, chest -> helper.renderChest)
```

## Shim surface (exactly what the confirmed path needs — minimal)

From the mod's `TileEntityIronChestRenderer` bytecode (the same class the TESR path reaches):

| API | identity |
|-----|----------|
| texture bind | `TextureManager.bindTexture(ResourceLocation)` (entered 5× in the probe) |
| matrix/state | `GL11.glPushMatrix, glPopMatrix, glTranslatef, glRotatef, glScalef, glColor4f, glEnable, glDisable` (exact subset from the TESR bytes) |
| immediate mode | `Tessellator.instance.startDrawingQuads / addVertexWithUV / addVertex / draw` (mod calls via the layer Tessellator) |
| model/item | `ModelChest.render` + `RenderItem`/`RenderBlocks.renderBlockAsItem` (used by the TESR) |
| text | `FontRenderer.drawString/getStringWidth` (only if a GUI string is drawn; instrumented, 0 hits in this probe) |

The probe's draw calls short-circuited only because the headless run has no display/GL context and the
fake texture manager has no real bind — the METHOD SEQUENCE into the renderer + bindTexture is
provably the instrumented TESR path. The real client must confirm the Tessellator/GL11 sub-calls
(step 3.5).

## What to shim / delegate (3.1–3.2 decision, per the rule: shim the confirmed path, not both)

1. `ShadowTesrRenderer` — instantiate `TileEntityIronChestRenderer` (shadow CL) and call its
   `render(TileEntityIronChest, x, y, z, partialTicks)` (mod code as-is) with our matrix/light state.
2. `TextureManager.bindTexture` → `RenderSystem.setShaderTexture` / RenderLayer selection.
3. `GL11` subset above → `MatrixStack` + `RenderSystem` state.
4. `Tessellator` immediate mode → `BufferBuilder`/`VertexConsumer` + `RenderLayer`.
5. `ShadowGuiScreen` — instantiate `GUIChest`, `initGui → drawGuiContainerBackgroundLayer →
   drawGuiContainerForegroundLayer`; Gui primitives → `DrawContext`.
6. **No** `ISimpleBlockRenderingHandler`/`renderWorldBlock` shim (the mod registers none).

There is no "both paths" ambiguity: placed/animated = the TESR; item/creative icon = the chest-helper
(`renderChest`) which funnels into the **same** TESR render. Each contributes as above.
