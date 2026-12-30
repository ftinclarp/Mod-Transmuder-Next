package example.phantom;

import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

/**
 * TURN-35: client screen for the >6-row bridged chest containers (gold 81 = 9 rows). Renders a
 * clean generic 9-wide grid of slot sprites for {@code handler.getRows()} chest rows plus the player
 * inventory + hotbar, using the vanilla per-slot gui sprite so it works for any row count without a
 * baked background texture. Registered in {@link PhantomBridgeClient#onInitializeClient()} for the
 * {@code mtnexample:generic_9x7/8/9} screen-handler types.
 */
public class MtnProxyChestScreen extends HandledScreen<MtnProxyScreenHandler> {
    private static final Identifier SLOT_SPRITE = Identifier.ofVanilla("container/slot");
    /** TURN-46 (#6): vanilla generic-container background (176x222) — the top border + chest slot rows are
     *  9-sliced so the panel is the real vanilla look for ANY row count (1..9), never a flat black box. */
    private static final Identifier PANEL = Identifier.ofVanilla("container/generic_54");
    private static final int SLOT = 18;
    private static final int NUM_COLUMNS = 9;

    public MtnProxyChestScreen(MtnProxyScreenHandler handler, PlayerInventory playerInventory, Text title) {
        super(handler, playerInventory, title);
        this.backgroundWidth = 176;
        this.backgroundHeight = 114 + handler.getRows() * SLOT;
    }

    @Override
    protected void init() {
        super.init();
        this.titleX = (this.backgroundWidth - this.textRenderer.getWidth(this.title)) / 2;
        this.playerInventoryTitleX = 8;
        this.titleY = 7;   // vanilla chest title offset; sits above the chest grid (y=18) for all rows
    }

    @Override
    protected void drawBackground(DrawContext context, float delta, int mouseX, int mouseY) {
        int x = (this.width - this.backgroundWidth) / 2;
        int y = (this.height - this.backgroundHeight) / 2;
        MtnProxyScreenHandler handler = this.getScreenHandler();
        int rows = handler.getRows();
        // ---- vanilla-style chest panel (9-sliced generic_54): top border + one 18px slot-band per row ----
        // The vanilla texture's chest slot rows live at v = 17 + r*18 (each 18px, full 176 width); the top
        // border/title zone is v 0..17. Repeating the identical slot-band yields the vanilla chest panel for
        // ANY row count (1..9); the player tray below is drawn as the vanilla container surface + sprites.
        context.drawTexture(PANEL, x, y, 0, 0, 176, 17);                       // top border + title zone
        for (int r = 0; r < rows; ++r) {
            context.drawTexture(PANEL, x, y + 17 + r * SLOT, 0, 17, 176, SLOT); // one chest slot row band
        }
        // ---- player tray: vanilla container surface (light grey, never a black panel) -------------------
        int offsetY = (rows - 4) * SLOT;                 // same formula as MtnProxyScreenHandler
        int dividerTop = y + 17 + rows * SLOT;
        int trayTop = y + 103 + offsetY;                 // first player-slot row (handler-accurate)
        if (trayTop - dividerTop > 0) {
            context.fill(x, dividerTop, x + 176, trayTop, 0xFFC6C6C6);         // separator/divider band
        }
        context.fill(x, trayTop, x + 176, y + this.backgroundHeight, 0xFFC6C6C6);
        // ---- slot sprites, positioned EXACTLY at the handler slot coordinates (correct clicks) ---------
        // chest grid: r0 at y+18 .., 9 columns at x+8 ..
        for (int r = 0; r < rows; ++r) {
            for (int c = 0; c < NUM_COLUMNS; ++c) {
                context.drawGuiTexture(SLOT_SPRITE, x + 8 + c * SLOT, y + 18 + r * SLOT, SLOT, SLOT);
            }
        }
        // player inventory (3 x 9) + hotbar (1 x 9) at the handler-accurate tray offsets
        for (int r = 0; r < 3; ++r) {
            for (int c = 0; c < 9; ++c) {
                context.drawGuiTexture(SLOT_SPRITE, x + 8 + c * SLOT, trayTop + r * SLOT, SLOT, SLOT);
            }
        }
        for (int c = 0; c < 9; ++c) {
            context.drawGuiTexture(SLOT_SPRITE, x + 8 + c * SLOT, y + 161 + offsetY, SLOT, SLOT);
        }
    }

    @Override
    protected void drawForeground(DrawContext context, int mouseX, int mouseY) {
        context.drawText(this.textRenderer, this.title, this.titleX, this.titleY, 0x404040, false);
        MtnProxyScreenHandler handler = this.getScreenHandler();
        // TURN-46 (#6): the "Inventory" label must sit BETWEEN the last chest row and the player grid —
        // never ON row 9 (the old 6+rows*18+5 baseline overlapped the 9th chest row for 9-row chests).
        int rows = handler.getRows();
        int offsetY = (rows - 4) * SLOT;
        int labelY = 18 + rows * SLOT + 6;   // chest grid ends at 18+rows*18; player grid starts at 103+offsetY
        context.drawText(this.textRenderer, this.playerInventoryTitle, this.playerInventoryTitleX, labelY, 0x404040, false);
    }
}
