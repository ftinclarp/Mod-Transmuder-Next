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
    }

    @Override
    protected void drawBackground(DrawContext context, float delta, int mouseX, int mouseY) {
        int x = (this.width - this.backgroundWidth) / 2;
        int y = (this.height - this.backgroundHeight) / 2;
        // dark panel so the un-textured area is not transparent garbage
        context.fill(x, y, x + this.backgroundWidth, y + this.backgroundHeight, 0xFF0B0B0B);
        MtnProxyScreenHandler handler = this.getScreenHandler();
        int rows = handler.getRows();
        // chest grid
        for (int r = 0; r < rows; ++r) {
            for (int c = 0; c < NUM_COLUMNS; ++c) {
                context.drawGuiTexture(SLOT_SPRITE, x + 7 + c * SLOT, y + 17 + r * SLOT, SLOT, SLOT);
            }
        }
        // player inventory (3 x 9) + hotbar (1 x 9), positioned below the chest grid like vanilla
        int py = y + 17 + rows * SLOT + 5;   // player slot grid top (below the chest separator)
        for (int r = 0; r < 3; ++r) {
            for (int c = 0; c < 9; ++c) {
                context.drawGuiTexture(SLOT_SPRITE, x + 7 + c * SLOT, py + r * SLOT, SLOT, SLOT);
            }
        }
        int hy = py + 3 * SLOT + 4;
        for (int c = 0; c < 9; ++c) {
            context.drawGuiTexture(SLOT_SPRITE, x + 7 + c * SLOT, hy, SLOT, SLOT);
        }
    }

    @Override
    protected void drawForeground(DrawContext context, int mouseX, int mouseY) {
        context.drawText(this.textRenderer, this.title, this.titleX, this.titleY, 0x404040, false);
        MtnProxyScreenHandler handler = this.getScreenHandler();
        int py = 6 + handler.getRows() * SLOT + 5;   // text baseline above the player slot grid
        context.drawText(this.textRenderer, this.playerInventoryTitle, this.playerInventoryTitleX, py, 0x404040, false);
    }
}
