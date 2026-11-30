package com.icewolf.maidrestaurant.business.menu;

import com.icewolf.maidrestaurant.business.block.entity.ScheduleBoardBlockEntity;
import com.icewolf.maidrestaurant.business.core.RecipeBooks;
import com.icewolf.maidrestaurant.business.registry.ModMenuTypes;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

/** 排班表的 27 格食谱管理菜单。槽位直接代理排班表 BE，不注册 item capability。 */
public class RecipeManageMenu extends AbstractContainerMenu {

    // 1.21.1 的 MenuType 只有两参工厂，客户端另开一页要靠这个静态传坐标（与 ScheduleBoardMenu 同做法）
    private static BlockPos pendingBlockPos = null;

    public static void setPendingBlockPos(BlockPos pos) {
        pendingBlockPos = pos;
    }

    public static RecipeManageMenu create(int id, Inventory inventory) {
        return new RecipeManageMenu(id, inventory);
    }

    private final ScheduleBoardBlockEntity board;
    private final BlockPos pos;
    private final Player player;

    public RecipeManageMenu(int id, Inventory inventory, ScheduleBoardBlockEntity board) {
        super(ModMenuTypes.RECIPE_MANAGE.get(), id);
        this.board = board;
        this.pos = board.getBlockPos();
        this.player = inventory.player;
        addSlots(inventory);
    }

    private RecipeManageMenu(int id, Inventory inventory) {
        super(ModMenuTypes.RECIPE_MANAGE.get(), id);
        this.pos = pendingBlockPos;
        pendingBlockPos = null;
        BlockEntity be = this.pos == null ? null : inventory.player.level().getBlockEntity(this.pos);
        this.board = be instanceof ScheduleBoardBlockEntity ? (ScheduleBoardBlockEntity) be : null;
        this.player = inventory.player;
        addSlots(inventory);
    }

    public BlockPos getBlockPos() {
        return this.pos;
    }

    public ScheduleBoardBlockEntity getBlockEntity() {
        return this.board;
    }

    @Override
    public boolean stillValid(Player p) {
        if (this.board == null) {
            return false;
        }
        return this.board.getLevel() != null
                && this.board.getLevel().getBlockEntity(this.board.getBlockPos()) == this.board;
    }

    private void addSlots(Inventory inventory) {
        Container books = new RecipeContainer();
        for (int i = 0; i < ScheduleBoardBlockEntity.RECIPE_SLOTS; i++) {
            final int slot = i;
            addSlot(new Slot(books, i, 8 + (i % 9) * 18, 24 + (i / 9) * 18) {
                @Override
                public boolean mayPlace(ItemStack stack) {
                    Level lv = board == null ? null : board.getLevel();
                    if (lv instanceof ServerLevel server) {
                        return RecipeBooks.validate(stack, server) == null;
                    }
                    // 客户端做同一套 NBT 校验（服务端才有厨具/配方的权威判断）。
                    // 只放行“看起来合法”的：客户端乱放会被服务端拒绝，而槽位不会自动回正。
                    return RecipeBooks.quickValidate(stack) == null;
                }

                @Override
                public void set(ItemStack stack) {
                    Level lv = board == null ? null : board.getLevel();
                    if (!stack.isEmpty() && lv instanceof ServerLevel server) {
                        String reason = RecipeBooks.validate(stack, server);
                        if (reason != null) {
                            player.sendSystemMessage(Component.literal("§c" + reason));
                            return;
                        }
                    }
                    super.set(stack);
                }
            });
        }
        // 玩家背包贴图里排在分隔线后面：3 行 98/116/134，快捷栏 158（见 recipe_manage_bg.png）
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                addSlot(new Slot(inventory, col + row * 9 + 9, 8 + col * 18, 98 + row * 18));
            }
        }
        for (int col = 0; col < 9; col++) {
            addSlot(new Slot(inventory, col, 8 + col * 18, 158));
        }
    }

    /**
     * 拦在 {@code super.clicked} 之前把不合法的书挡掉，并把原因说给玩家听。
     *
     * <p>只靠 {@code Slot.mayPlace} 返回 false 是「点了没反应」，玩家不知道哪里错了；
     * 这里给出和 GUI 提示一致的文案，并且两端都直接取消（不会出现客户端显示已放入的错位）。
     */
    @Override
    public void clicked(int slotId, int button, net.minecraft.world.inventory.ClickType type, Player p) {
        if (slotId >= 0 && slotId < ScheduleBoardBlockEntity.RECIPE_SLOTS) {
            ItemStack carried = this.getCarried();
            if (!carried.isEmpty()) {
                Level lv = p.level();
                String reason = lv instanceof ServerLevel server
                        ? RecipeBooks.validate(carried, server)
                        : RecipeBooks.quickValidate(carried);
                if (reason != null) {
                    if (p instanceof net.minecraft.server.level.ServerPlayer sp) {
                        sp.sendSystemMessage(Component.literal("§c" + reason));
                    }
                    return;
                }
            }
        }
        super.clicked(slotId, button, type, p);
    }

    @Override
    public ItemStack quickMoveStack(Player p, int index) {
        ItemStack stack = ItemStack.EMPTY;
        Slot slot = this.slots.get(index);
        if (slot == null || !slot.hasItem()) {
            return stack;
        }
        ItemStack inSlot = slot.getItem();
        stack = inSlot.copy();
        int end = ScheduleBoardBlockEntity.RECIPE_SLOTS;
        if (index < end) {
            if (!this.moveItemStackTo(inSlot, end, this.slots.size(), true)) {
                return ItemStack.EMPTY;
            }
        } else if (!this.moveItemStackTo(inSlot, 0, end, false)) {
            Level lv = p.level();
            String reason = lv instanceof ServerLevel server
                    ? RecipeBooks.validate(inSlot, server)
                    : RecipeBooks.quickValidate(inSlot);
            if (reason != null && p instanceof net.minecraft.server.level.ServerPlayer sp) {
                sp.sendSystemMessage(Component.literal("§c" + reason));
            }
            return ItemStack.EMPTY;
        }
        if (inSlot.isEmpty()) {
            slot.set(ItemStack.EMPTY);
        } else {
            slot.setChanged();
        }
        return stack;
    }

    /** 把 BE 的 27 格包装成 Container；每次写格都走 BE，从而递增版本号。 */
    private final class RecipeContainer implements Container {
        @Override
        public int getContainerSize() {
            return ScheduleBoardBlockEntity.RECIPE_SLOTS;
        }

        /** 客户端在 BE 未同步到时 board 可能为 null，一律当空格子处理，避免开界面就崩。 */
        private ItemStack bookAt(int i) {
            return board == null ? ItemStack.EMPTY : board.getRecipeBook(i);
        }

        @Override
        public boolean isEmpty() {
            for (int i = 0; i < getContainerSize(); i++) {
                if (!bookAt(i).isEmpty()) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public ItemStack getItem(int i) {
            return bookAt(i);
        }

        @Override
        public ItemStack removeItem(int i, int count) {
            ItemStack cur = bookAt(i);
            if (cur.isEmpty()) {
                return ItemStack.EMPTY;
            }
            ItemStack taken = cur.split(count);
            board.setRecipeBook(i, cur);
            return taken;
        }

        @Override
        public ItemStack removeItemNoUpdate(int i) {
            ItemStack cur = bookAt(i);
            if (board != null) {
                board.setRecipeBook(i, ItemStack.EMPTY);
            }
            return cur;
        }

        @Override
        public void setItem(int i, ItemStack stack) {
            if (board != null) {
                board.setRecipeBook(i, stack);
            }
        }

        @Override
        public void setChanged() {
            if (board != null) {
                board.touchRecipes();
            }
        }

        @Override
        public boolean stillValid(Player p) {
            return RecipeManageMenu.this.stillValid(p);
        }

        @Override
        public void clearContent() {
            if (board == null) {
                return;
            }
            for (int i = 0; i < getContainerSize(); i++) {
                board.setRecipeBook(i, ItemStack.EMPTY);
            }
        }
    }
}
