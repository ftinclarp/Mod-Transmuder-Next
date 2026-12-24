# MTN-GUI-001 — windowed container GUI on BOTH sides (1.21.1 GenericContainerScreen + 1.7.10 GuiChest)

Goal: prove the proxy/tile-entity bridge renders a REAL container GUI on **both runtimes**, using
screenshots as evidence, with red-first (non-tautology) proofs on each side. Everything runs on the
Xvfb display started by `run-headless.sh` (`:99`) — never on `:0`.

## Side A — 1.21.1 host: GenericContainerScreen render / transfer / persist

The prior TE-bridge opened the container **server-side** only. MTN-GUI-001 carries the right-click
path to the **rendered client screen**: `MtnGuiChecks` (new, `example/phantom`) is a multi-tick
state machine driven from `PhantomSelftest` phase 3 (after the 44 sync checks the phase hands off
to ticks so the client really renders the packet-opened screen). Sequence: on server → place the
IronChest proxy block + stage 5 iron ingots in slot 0 + `MtnProxyBlock.onUse`; on later client ticks
→ assert `mc.currentScreen instanceof GenericContainerScreen` with rows=6 and slot 0 = 5 iron;
`ScreenshotRecorder.takeScreenshot` (synchronous `NativeImage` → ImageIO PNG); `quickMove` transfer
BE-slot0 → player and back; close + reopen → assert the 5 iron persisted; final screenshot; cleanup;
`finish()` reports the RESULT + exit code.

**GREEN (plain fabric selftest):** `RESULT: 52 checks, 0 FAILURES` → overall PASS → exit 0.
New checks (8): `gui1211.open_handler`, `screen_opens`, `screen_slot_visible`, `transfer_out`,
`transfer_roundtrip`, `persist_reopen`, `reopen_screen`, `cleanup`.
Evidence: `client currentScreen=GenericContainerScreen rows=6 clientSlot0=minecraft:iron_ingot x5
(waited 10 ticks)`; `transfer OUT slot0 -> player slot 89`; `transfer BACK ... -> BE0
minecraft:iron_ingot x5`; both PASS.

**RED (reuses `-Dphantom.breakTeOpen=true`):** `onUse` is a no-op → server handler stays
PlayerScreenHandler →
`RESULT: 52 checks, 8 FAILURES` (te.open.on_use_handler + all 7 GUI checks except cleanup) →
overall FAIL → exit 1. Reverted → GREEN.

**Screenshots (saved as evidence):**
- `reports/GUI-1211-open.png` — 854×480 RGBA PNG, 13,921 colours, 4.8% black (rendered screen, not blank).
- `reports/GUI-1211-reopen.png` — 854×480, 14,056 colours (same screen re-opened after close).

Underside this is why the old selftest always `scheduleStop()`d: under the Xvfb GL surface the
GLFW swap would stall ~10 s into continuous rendering (thread dump: `Render thread ... glfwSwapBuffers`).
The selftest now calls `org.lwjgl.glfw.GLFW.glfwSwapInterval(0)` once on the first tick; after that
the host window renders indefinitely (verified by the full windowed world-run below).

## Side B — 1.7.10 client: windowed GuiChest on the real IronChest TileEntity

`exerciseGuiChestBridge` (PhantomBridge) runs in the **windowed** 1.7.10 client
(`-Dphantom.showWindow=true` → real LWJGL2 window on the Xvfb DISPLAY), gated by
`-Dphantom.gui1710=true`. It reuses the established Unsafe `EntityClientPlayerMP` stub
(`buildGuiPlayerStub`), opens `new GuiChest(playerInv, ironChestTE)` where **the chest inventory is a
REAL IInventory — the driven-world 54-slot `TileEntityIronChest`** (staged with 5 iron ingots in
slot 0):

- **Path used (stated honestly):** the explicitly-allowed fallback `Minecraft.displayGuiScreen(new
  GuiChest(...))` via reflection. The preferred `Block.onBlockActivated` path is not reachable here:
  the IntegratedServer is driven directly from the host, so there is no client-side player
  interaction that would fire onBlockActivated. The inventory behind the GUI is a REAL mod TE
  (not a synthetic InventoryBasic).
- **Windowed facts:** `phantom.window: showWindow=true (hideMap=false)`, `invoking Main.main via
  reflection (windowed 1.7.10 client)`; both the 1.21.1 host and the 1.7.10 client render on the
  same Xvfb `:99` (no `:0` anywhere — run-headless only ever starts its own Xvfb).

**GREEN (world-driven windowed):**
`gui1710.assert[t=0ms]: currentScreen=...GuiChest instanceof GuiChest=true guiContainerSlots=90`;
`found 5-iron stack in player slot 8`; `transfer OUT slot0 -> playerIdx=89 chest0empty=true`;
`transfer: roundtrip_back restored=true (5 iron)`; `closed (currentScreen=...GuiMainMenu)` →
`gui1710: PASS` → idle stop → `BUILD SUCCESSFUL` (exit 0).

**RED (`-Dphantom.breakGui1710=true`):** `displayGuiScreen(GuiChest)` is skipped →
`gui1710: BREAK-PROOF GATE OFF ... overall FAIL (result=break-skipped)` → exit 1.

**Screenshots:**
- `reports/GUI-1710-chest.png` (copied from the 1.7.10 `ScreenShotHelper` shot `GuiChestWindowed`,
  854×480, 25 colours — the relocated 1.7.10 chest GUI, captured from the 1.7.10 LWJGL2 framebuffer).
- `reports/GUI-both-windows.png` — 1280×720 ffmpeg x11grab of the full Xvfb root at the moment the
  chest was open: **16,739 colours** over both the 1.21.1 host window and the 1.7.10 chest window.

## Host alive alongside check

The both-windows grab is taken while the 1.21.1 host is still running; the host window renders on
the same Xvfb throughout (`glfwSwapInterval(0)`), and both windows are captured in one frame
(`reports/GUI-both-windows.png`). Windowed run also carried the side-A selftest earlier:
`RESULT: 56 checks, 0 FAILURES` (52 + 4 real-import from the world-driven run).

## New code

- `src/main/java/example/phantom/MtnGuiChecks.java` — 1.21.1 GUI multi-tick state machine + screenshots.
- `src/main/java/example/phantom/PhantomSelftest.java` — phase 2→3 hand-off, `finish()`, `glfwSwapInterval(0)`.
- `src/main/java/example/phantom/PhantomBridge.java` — `exerciseGuiChestBridge` + `grabWholeDisplay` (ffmpeg x11grab), gui1710/breakGui1710 gates, headless-coverage skip when windowed GUI is armed.
- `build.gradle` — forward `phantom.gui1710` / `phantom.breakGui1710` to the client JVM.
- `scripts/run-headless.sh` — unchanged (Xvfb :99, isolated gamedir, kill-on-exit).

## Remaining gaps (unchanged)

- IronChest tiered GUI + double/trapped variants: only the plain IronChest (54-slot TE) was windowed.
- `Block.onBlockActivated` real-path on 1.7.10 still requires a full client-side player join
  (out of scope for the directly-driven server); the displayGuiScreen fallback with a real TE is the
  documented execution path.
- Manual test on the real `:0` display (this automation is Xvfb-only by design).
- GuiInventory remains excluded (needs heavy crafting-grid + player-model stubbing — MIGRATION-ISSUES #14).
