# MTN-GLOBAL-FIX-002 — Phase 2: ASM-tree manifest scanner (wiring only)

Companion to `ARCHITECTURE.md` + `MTN-GLOBAL-FIX-001-Phase1.md`. Phase 2 adds the bytecode
manifest that names the boundary facts the host needs — WIRING DATA ONLY, no behaviour, no
re-implementation, no mod-specific facts in the scanner itself.

## Scanner

`MTN-transformer-1.7.10/tools/ManifestScanner.java` (ASM tree over the real CurseForge SRG jar +
layer; no class loading, no execution). SRG member names are mapped to MCP via the same
candidate mechanism as `DiagSrg` (the TURN-51 Relocator).

Run:
```
javac -cp mtn-transformer-1.7.10.jar -d toolout tools/ManifestScanner.java
java -cp mtn-transformer-1.7.10.jar:toolout ManifestScanner <srg-jar> <mcpCsv-or-> \
     <layer-jar> <mod-jar> <out.json>
```

## What it extracts (generic vanilla-API patterns)

- **blocks**: `getRenderType()` return, `registerIcons` (registerBlockIcons), `getSubBlocks`
  (getSubItems), per-metadata `createTileEntity` NEW-sites.
- **TESR**: classes extending `TileEntitySpecialRenderer`; render method SRG+desc+MCP
  (`render` / `renderTileEntityAt`); TESR→TE binding derived from the render method's first
  parameter; per-class texture constants.
- **Guis**: subclasses of `GuiContainer`, ctor size constants, `drawGuiContainerBackgroundLayer`
  (MCP), background textures.
- **Containers**: subclasses of `Container`, slot-coordinate constants, `transferStackInSlot`,
  `onContainerClosed`.
- **IGuiHandler** (openGui wiring): handler class + `getServerGuiElement`/`getClientGuiElement`
  return types.
- **item render helper**: subclasses of `TileEntityRendererChestHelper`.
- **textures**: every `ResourceLocation` / texture-path constant in the mod.

The superclass chain resolver follows vanilla supers through the relocated layer
(`mtn/minecraft_layer/...`) so classification works for `BlockContainer → Block` etc.

## Output — `reports/MTN-mod-manifest.json`

Key facts for the loaded IronChest (the SRG jar, byte-identical `a300fcf2…`):

```jsonc
{
  "jar": ".../ironchest-1.7.10-6.0.62.742-universal.jar",
  "mods": [{
    "blocks": [{ "cls": "cpw.mods.ironchest.BlockIronChest",
                 "renderType": 22, "getSubBlocks(mcp)": "getSubBlocks" }],
    "tesr": [{ "cls": "cpw.mods.ironchest.client.TileEntityIronChestRenderer",
               "renderers": ["{srg='render' desc='(Lcpw/mods/ironchest/TileEntityIronChest;DDDF)V' mcp='render'}",
                             "{srg='func_147500_a' ... mcp='renderTileEntityAt'}"],
               "binds": ["cpw.mods.ironchest.TileEntityIronChest"] }],
    "guis": [{ "cls": "cpw.mods.ironchest.client.GUIChest",
               "super": "net.minecraft.client.gui.inventory.GuiContainer",
               "backgroundMethod": "drawGuiContainerBackgroundLayer" }],
    "containers": [{ "cls": "cpw.mods.ironchest.ContainerIronChest",
                     "transferStack(mcp)": "transferStackInSlot",
                     "onContainerClosed(mcp)": "onContainerClosed" }],
    "guiHandlers": [{ "cls": "cpw.mods.ironchest.CommonProxy" }],
    "itemRenderHelper": "cpw.mods.ironchest.client.IronChestRenderHelper",
    "textures": ["ironchest.png", "goldchest.png", "diamondchest.png", "copperchest.png",
                 "silverchest.png", "crystalchest.png", "obsidianchest.png", "dirtchest.png",
                 "textures/gui/ironcontainer.png", "textures/gui/goldcontainer.png", ...]
  }]
}
```

Notes (honest gaps in the manifest output — these constants are computed in the mod from enum/formula
logic, not plain LDC constants, so the scanner records the surrounding ones):
- `slotCoords` and per-metadata `tileEntities` are empty here; the slot layout comes from
  `ContainerIronChest.layoutContainer(IInventory,IInventory,IronChestType,int,int)` and the block's
  per-tier TE factory — both already named in the Phase-1 gap list and observable at runtime
  (turn-51 subtype + TESR-map probes).
- `registerIcons` is recorded as present via `registerBlockIcons`; the concrete icon names come from
  `IronChestType` texture strings (captured in `textures`).

## Deliverables / invariants (Phase 2)

- Scanner + manifest are WIRING ONLY (no rendering, no GUI, no bytecode patching beyond the existing
  remap). Nothing in the scanner recognises a specific mod.
- SRG jar byte-identical (`a300fcf2c43ab26e…`); remap fix + Phase-1 fail-fast intact.
- No prod code changed in this phase (purely a tool + report).

## Phase 3+ (next, per ARCHITECTURE.md)

Carry the manifest facts to the boundary and implement the client APIs the mod needs *inside the
layer* (Tessellator/GL11 subset, bindTexture, FontRenderer, Gui primitives) — still never touching
the mod classes; each unimplemented one keeps FAIL-FASTing.
