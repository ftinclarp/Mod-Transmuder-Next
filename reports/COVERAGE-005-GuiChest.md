# COVERAGE-005 — Headless GuiChest open (1.7.10 client in the 1.21.1 host)

Goal: open the relocated 1.7.10 `GuiChest` inside the already-booted 1.7.10 client — no window, no
user input — prove it executed (real assertion + per-class coverage), capture a real 1.7.10
framebuffer screenshot, and break the feature deliberately to show the assertion is not a tautology.

## Scenario (extends the existing world-driven touch driver; structure intact)

`PhantomBridge.exercisePhantomServerActions` now calls `exerciseGuiChest(cl, world)` after the
tile-entity / NBT round-trip. The driver:

1. Runs entirely through the **1.7.10 client thread** — never the 1.21.1 UI thread: it schedules
   work with `Minecraft.func_152344_a(Runnable)` (the client's addScheduledTask queue).
2. Because the client is at the main menu (`theWorld == null`, `thePlayer == null`) while the
   IntegratedServer is driven directly from the host, `GuiContainer` would NPE on
   `mc.thePlayer`. A minimal player is stubbed with `sun.misc.Unsafe.allocateInstance` of the
   relocated `EntityClientPlayerMP` (no constructor side effects) and only the fields the
   menu-adjacent tick loop + `GuiContainer` path read are set:
   * `capabilities = new PlayerCapabilities()` (MusicTicker reads `isCreativeMode` every tick);
   * `dataWatcher` with watchable ids 0 (byte) + 6 (float health) (`isEntityAlive()`/`getHealth()`);
   * `inventory = new InventoryPlayer(stub)` (`GuiContainer.drawScreen` reads it);
   * `openContainer` = the same `ContainerChest` the GuiChest builds;
   * `worldObj` = the live driven WorldServer (`runGameLoop`'s `isEntityInsideOpaqueBlock()`);
   * `posX/posY/posZ = 0`.
3. Builds a real 27-slot `InventoryBasic` chest + applies `displayGuiScreen(new GuiChest(playerInventory, chestInv))`
   on the client thread, and lets the client render it for `GUI_CHEST_OPEN_MS` (~6 s, >>20 ticks).
4. A second scheduled task asserts `mc.currentScreen instanceof` relocated `GuiChest`, takes a
   1.7.10 `ScreenShotHelper.saveScreenshot(File, String, int, int, Framebuffer)` (the GUI lives on
   the 1.7.10 LWJGL2 framebuffer, invisible to the host's `ScreenshotRecorder`), then the driver
   thread fails the build (`System.exit(1)`) iff the assertion failed — otherwise the normal idle
   driver cleanly saves + stops the world.

## Non-tautology proof (BREAK)

Set `GUI_CHEST_OPEN_ENABLED = false` so `displayGuiScreen(GuiChest)` is skipped (everything else
identical), rebuild, run:

```
gui.chest.assert: currentScreen=mtn.minecraft_layer.net.minecraft.client.gui.GuiMainMenu instanceof GuiChest=false (after ~6s client rendering)
gui.chest: overall FAIL (result=fail-notchest) -> System.exit(1) (runClient build FAILS; BREAK-PROOF)
BUILD FAILED
```

i.e. the assertion genuinely fails when the GUI open is disabled and passes otherwise — it depends
on `displayGuiScreen(new GuiChest(...))` actually running on the 1.7.10 client thread, it is not a
constant-true check. Reverted to `true`:

```
gui.chest: displayGuiScreen(GuiChest) invoked on 1.7.10 client thread; currentScreen=…GuiChest
gui.chest.assert: currentScreen=…GuiChest instanceof GuiChest=true (after ~6s client rendering)
gui.chest: PASS — GuiChest opened + rendered on the 1.7.10 client thread; result=pass
BUILD SUCCESSFUL
```

## Result

* GuiChest (relocated `mtn.minecraft_layer.net.minecraft.client.gui.inventory.GuiChest`):
  LINE 0/0 → **20/20 (100.0%)**, METHOD 0/0 → **4/4 (100.0%)**, BRANCH 0/0 → **2/4 (50.0%)**
  (the other two branches are the name-translation ternary in the foreground layer),
  CLASS → **1/1 (100.0%)**. Not loaded before (no prior scenario opened a GUI).
* Also now exercised: GuiScreen 22→44 lines, GuiContainer 28, ContainerChest 14, InventoryBasic 12,
  Slot 9 (all were 0).
* Screenshot `reports/GuiChest-1.7.10.png` (854×480, 25,352 bytes) captured by the 1.7.10
  `ScreenShotHelper` on the client thread while the GuiChest was the current screen.
* Overall: layer LINE 29.1% METHOD 33.7% BRANCH 17.2% CLASS 70.7%; glue LINE 61.7% METHOD 62.3%
  CLASS 41.2% (see COVERAGE.md).
* Selftest unchanged: 23/23 PASS.
