package com.icewolf.maidrestaurant.business.block.entity;

import com.icewolf.maidrestaurant.business.core.Dispatch;

import com.icewolf.maidrestaurant.business.core.ActivationCache;
import com.icewolf.maidrestaurant.business.core.ProgressionManager;
import com.icewolf.maidrestaurant.business.menu.ScheduleBoardMenu;
import com.icewolf.maidrestaurant.business.registry.ModBlockEntities;
import com.icewolf.maidrestaurant.business.registry.ModSounds;
import com.icewolf.maidrestaurant.business.util.Diag;
import javax.annotation.Nullable;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.NonNullList;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;

public class ScheduleBoardBlockEntity extends BlockEntity {
    public static final String TAG_MACHINE_X = "BoundMachineX";
    public static final String TAG_MACHINE_Y = "BoundMachineY";
    public static final String TAG_MACHINE_Z = "BoundMachineZ";
    public static final String TAG_HAS_MACHINE = "HasBoundMachine";
    /** 绑定打单机的等级，服务端刷新后同步给客户端排班表界面用；未绑定时恒为 0。 */
    public static final String TAG_BOUND_MACHINE_LEVEL = "BoundMachineLevel";

    /**
     * 存档时排班表自己的坐标。
     *
     * <p>sable / 航空学把船装配成物理结构时，会用 {@code LevelChunk#setBlockState(pos, air, true)}
     * 把方块整体搬进 plot（方块实体 NBT 先存后读），排班表的位置数值随之改变，而
     * {@link #TAG_MACHINE_X} 等记录的打单机坐标还是装配前的世界坐标——不跟着平移就会
     * 「船还在、排班表还在，但绑定丢了」。这里记下搬走前的自身坐标，装载时算位移把绑定一起挪过去。
     */
    public static final String TAG_SELF_X = "SelfX";
    public static final String TAG_SELF_Y = "SelfY";
    public static final String TAG_SELF_Z = "SelfZ";
    
    // 自动化配置
    public static final String TAG_AUTO_ENABLED = "AutoEnabled";
    public static final String TAG_AUTO_DELIVERY = "AutoDelivery";
    public static final String TAG_AUTO_PACKAGING = "AutoPackaging";
    public static final String TAG_AUTO_COOKING = "AutoCooking";
    public static final String TAG_AUTO_PRE_COOKING = "AutoPreCooking";
    public static final String TAG_AUTO_COLLECT = "AutoCollect";
    public static final String TAG_AUTO_WASH = "AutoWash";
    public static final String TAG_MIN_PLATES_TO_WASH = "MinPlatesToWash";
    public static final String TAG_WORK_SCHEDULE = "WorkSchedule"; // 0=白天, 1=黑天, 2=全天, 3=歇业
    public static final String TAG_BELL_ENABLED = "BellEnabled";
    public static final String TAG_AUTO_ACCEPT = "AutoAccept";

    // 配方管理：27 本烹饪指南（本体的食谱载体）
    public static final int RECIPE_SLOTS = 27;
    public static final String TAG_RECIPE_BOOKS = "RecipeBooks";
    /** 单调版本号不落盘，每次加载/改动都重新分配，避免破坏重放撞上旧缓存。 */
    private static final java.util.concurrent.atomic.AtomicLong RECIPE_VERSION_SEQ =
            new java.util.concurrent.atomic.AtomicLong(1L);

    // 营业时间常量
    public static final int SCHEDULE_DAY = 0;
    public static final int SCHEDULE_NIGHT = 1;
    public static final int SCHEDULE_ALL = 2;
    public static final int SCHEDULE_CLOSED = 3;
    
    // 时间节点（Minecraft dayTime）
    public static final int DAY_START = 1000;    // 日出
    public static final int DAY_END = 12000;     // 日落（白天休息时间）
    
    private boolean hasBoundMachine = false;
    @Nullable
    private BlockPos boundMachinePos = null;
    /** 只供 GUI 显示解锁状态；权威值在打单机里，这里由服务端定期同步。 */
    private int boundMachineLevel = 0;
    
    // 自动化开关配置（默认全部开启）
    private boolean autoEnabled = true;
    private boolean autoDelivery = true;
    private boolean autoPackaging = true;
    private boolean autoCooking = true;
    private boolean autoPreCooking = true;
    private boolean autoCollect = true;
    private boolean autoWash = true;
    private int minPlatesToWash = 3;
    
    // 营业时间配置（默认全天）
    private int workSchedule = SCHEDULE_ALL;
    private boolean bellEnabled = true;
    
    // 自动接单配置（默认关闭，需要玩家手动开启）
    private boolean autoAccept = false;
    // -1 means a board predating the setting. Preserve the owner's selection if OtcPlus is removed.
    private int dispatchMode = -1;

    public int getDispatchMode() {
        return dispatchMode < 0 ? (Dispatch.hasReviews() ? 4 : 0) : Dispatch.effective(dispatchMode);
    }

    public void setDispatchMode(int mode) {
        if (Dispatch.effective(mode) != mode) return;
        dispatchMode = mode;
        if (level instanceof net.minecraft.server.level.ServerLevel server && boundMachinePos != null) {
            com.icewolf.maidrestaurant.business.core.OrderFetchBridge.invalidate(server, boundMachinePos);
        }
        syncToClient();
    }
    
    // tick相关
    private long lastCheckTick = 0;
    private int lastDayPhase = -1; // 上一次的时间段：0=白天, 1=黑夜, -1=未初始化
    private boolean lastMachineActive = true; // 上一次设置的打单机状态，避免重复设置

    /**
     * 「结构移动」而不是「拆除」：由 {@code ScheduleBoardBlock#onRemove} 在 {@code moved=true} 时打标。
     *
     * <p>sable 装配/拆解会用 {@code setBlockState(pos, air, true)} 搬方块，原位置同样会走
     * {@code onRemove → setRemoved}。搬家时数据已经被整体带到新位置，这里既不能当成拆除去
     * 停用自动化、也不能播报「已停止」，否则玩家会以为船上的店被拆了。
     */
    private boolean movedSilently;
    
    /** 27 本食谱。只经 GUI 放取，不注册 item capability（防漏斗抽走）。 */
    private NonNullList<ItemStack> recipeBooks = NonNullList.withSize(RECIPE_SLOTS, ItemStack.EMPTY);
    /** 内容版本号：加载与任何格变化时重新分配正值，派单侧据此失效解析缓存。 */
    private long recipeVersion = RECIPE_VERSION_SEQ.getAndIncrement();

    // 反射缓存
    private static java.lang.reflect.Field activeField = null;
    private static boolean reflectionInitialized = false;

    public ScheduleBoardBlockEntity(BlockPos pos, BlockState state) {
        super((BlockEntityType)ModBlockEntities.SCHEDULE_BOARD.get(), pos, state);
    }

    public boolean hasBoundMachine() {
        return this.hasBoundMachine;
    }

    @Nullable
    public BlockPos getBoundMachinePos() {
        return this.boundMachinePos;
    }

    /** 给 GUI 用的等级；服务端由打单机刷新，未绑定或未同步到时按 0 级算。 */
    public int getBoundMachineLevel() {
        return this.boundMachineLevel;
    }

    /** 从打单机读当前等级并同步给客户端；只在服务端调用，级别没变就不发包。 */
    private void refreshBoundMachineLevel() {
        if (this.level == null || this.level.isClientSide) {
            return;
        }
        int level = 0;
        if (this.hasBoundMachine && this.boundMachinePos != null
                && this.level instanceof net.minecraft.server.level.ServerLevel serverLevel) {
            level = ProgressionManager.getRestaurantLevel(serverLevel, this.boundMachinePos);
        }
        if (level != this.boundMachineLevel) {
            this.boundMachineLevel = level;
            this.syncToClient();
        }
    }

    public void bindMachine(BlockPos machinePos) {
        // 改绑到另一台机器：把旧机器的激活缓存摘掉，否则旧坐标会一直留在已激活集合里，
        // 按最近打单机选机器时会选中已经不存在的旧位置
        if (this.hasBoundMachine && this.boundMachinePos != null && !this.boundMachinePos.equals(machinePos)
                && this.autoEnabled && this.level instanceof net.minecraft.server.level.ServerLevel serverLevel) {
            ActivationCache.deactivate(serverLevel, this.boundMachinePos);
        }
        this.boundMachinePos = machinePos;
        this.hasBoundMachine = true;
        this.setChanged();
        this.refreshBoundMachineLevel();
        // 如果已启用自动化，立即激活打单机
        if (this.autoEnabled && this.level instanceof net.minecraft.server.level.ServerLevel serverLevel) {
            ActivationCache.activate(serverLevel, machinePos);
            // 即时触发激活通知，不需要等待10秒检测
            com.icewolf.maidrestaurant.business.core.OrderBridge.notifyActivation(serverLevel, machinePos, true);
        }
    }

    /**
     * 绑定的打单机现在是否真的就在那个位置。
     *
     * <p>结构被搬迁（sable 装配 / 拆解、活塞推）或打单机被单独拆掉后，存档里的坐标可能指着空气。
     * 交给右键入口判断：目标不在就允许重新绑定，避免卡在「显示已绑定、却永远找不到机器」。
     */
    public boolean isBoundMachinePresent(Level level) {
        if (!this.hasBoundMachine || this.boundMachinePos == null || level == null) {
            return false;
        }
        BlockEntity be = level.getBlockEntity(this.boundMachinePos);
        return be != null && be.getClass().getName().contains("OrderMachineBlockEntity");
    }

    /** 清掉绑定；当前在激活缓存里的打单机一并摘掉，避免旧机器坐标残留成“幽灵打单机”。 */
    public void clearBinding() {
        if (this.hasBoundMachine && this.boundMachinePos != null && this.autoEnabled
                && this.level instanceof net.minecraft.server.level.ServerLevel serverLevel) {
            ActivationCache.deactivate(serverLevel, this.boundMachinePos);
        }
        this.boundMachinePos = null;
        this.hasBoundMachine = false;
        this.boundMachineLevel = 0;
        this.setChanged();
    }

    public boolean tryBindNearestMachine(Level level) {
        if (this.hasBoundMachine) return true;        BlockPos nearest = null;
        double nearestDist = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.betweenClosed(this.worldPosition.offset(-16, -8, -16), this.worldPosition.offset(16, 8, 16))) {
            BlockEntity be = level.getBlockEntity(pos);
            if (be != null && be.getClass().getName().contains("OrderMachineBlockEntity")) {
                // 检查该打单机是否已经被其他排班表绑定
                if (isMachineBoundByOtherBoard(level, pos.immutable())) {
                    continue;
                }
                double dist = pos.distSqr(this.worldPosition);
                if (dist < nearestDist) {
                    nearestDist = dist;
                    nearest = pos.immutable();
                }
            }
        }
        if (nearest != null) {
            this.bindMachine(nearest);
            return true;
        }
        return false;
    }
    
    // 检查打单机是否已经被其他排班表绑定
    private boolean isMachineBoundByOtherBoard(Level level, BlockPos machinePos) {
        for (BlockPos pos : BlockPos.betweenClosed(machinePos.offset(-16, -8, -16), machinePos.offset(16, 8, 16))) {
            BlockEntity be = level.getBlockEntity(pos);
            if (be instanceof ScheduleBoardBlockEntity otherBoard && otherBoard != this) {
                if (otherBoard.hasBoundMachine() && otherBoard.getBoundMachinePos() != null 
                    && otherBoard.getBoundMachinePos().equals(machinePos)) {
                    return true;
                }
            }
        }
        return false;
    }

    // Getters and setters for config
    public boolean isAutoEnabled() { return autoEnabled; }
    public void setAutoEnabled(boolean v) {
        boolean oldValue = this.autoEnabled;
        this.autoEnabled = v;
        syncToClient();
        // 更新激活缓存
        if (this.hasBoundMachine && this.boundMachinePos != null && this.level instanceof net.minecraft.server.level.ServerLevel serverLevel) {
            if (v) {
                ActivationCache.activate(serverLevel, this.boundMachinePos);
            } else {
                ActivationCache.deactivate(serverLevel, this.boundMachinePos);
            }
            // 状态变化时即时触发通知
            if (oldValue != v) {
                com.icewolf.maidrestaurant.business.core.OrderBridge.notifyActivation(serverLevel, this.boundMachinePos, v);
            }
        }
    }

    public boolean isAutoDelivery() { return autoDelivery; }
    public void setAutoDelivery(boolean v) { this.autoDelivery = v; syncToClient(); }
    
    public boolean isAutoPackaging() { return autoPackaging; }
    public void setAutoPackaging(boolean v) { this.autoPackaging = v; syncToClient(); }
    
    public boolean isAutoCooking() { return autoCooking; }
    public void setAutoCooking(boolean v) { this.autoCooking = v; syncToClient(); }
    
    public boolean isAutoPreCooking() { return autoPreCooking; }
    public void setAutoPreCooking(boolean v) { this.autoPreCooking = v; syncToClient(); }
    
    public boolean isAutoCollect() { return autoCollect; }
    public void setAutoCollect(boolean v) { this.autoCollect = v; syncToClient(); }
    
    public boolean isAutoWash() { return autoWash; }
    public void setAutoWash(boolean v) { this.autoWash = v; syncToClient(); }
    
    public boolean isAutoAccept() { return autoAccept; }
    public void setAutoAccept(boolean v) { this.autoAccept = v; syncToClient(); }
    
    public int getMinPlatesToWash() { return minPlatesToWash; }
    public void setMinPlatesToWash(int v) { this.minPlatesToWash = Math.max(1, Math.min(10, v)); syncToClient(); }
    
    public int getWorkSchedule() { return workSchedule; }
    public void setWorkSchedule(int v) { 
        this.workSchedule = Math.max(0, Math.min(3, v)); 
        syncToClient();
        // 切换模式时立即检查并调整营业状态
        if (this.level != null && !this.level.isClientSide) {
            checkAndUpdateMachineState(true);
        }
    }
    public boolean isBellEnabled() { return bellEnabled; }
    public void setBellEnabled(boolean v) { this.bellEnabled = v; syncToClient(); }
    
    // 检查当前是否在工作时间内
    public boolean isInWorkTime(int dayTime) {
        int time = dayTime % 24000;
        boolean isDay = time >= DAY_START && time < DAY_END;
        return switch (this.workSchedule) {
            case SCHEDULE_DAY -> isDay;
            case SCHEDULE_NIGHT -> !isDay;
            case SCHEDULE_ALL -> true;
            case SCHEDULE_CLOSED -> false;
            default -> true;
        };
    }
    
    // 获取当前时间段：0=白天, 1=黑夜
    private int getDayPhase(int dayTime) {
        int time = dayTime % 24000;
        return (time >= DAY_START && time < DAY_END) ? 0 : 1;
    }
    
    // 安全设置打单机状态，额外包裹异常保护，避免任何异常扩散
    private void safeSetMachineActive(boolean active) {
        try {
            if (active == lastMachineActive) return; // 避免重复设置
            setMachineActive(active);
            lastMachineActive = active;
        } catch (Exception e) {
            // 静默失败，确保不会影响其他功能
        }
    }
    
    // 检查并更新打单机营业状态（全新时间段比较方案）
    // 全天模式：切换时设置为营业，平时不干预
    // 歇业模式：切换时设置为停业，平时不干预
    // 白天/黑天模式：只在时间段切换时（日出/日落）设置一次
    private void checkAndUpdateMachineState(boolean force) {
        if (this.level == null || this.level.isClientSide) return;
        if (!this.hasBoundMachine || this.boundMachinePos == null) return;
        
        // 全天模式：切换时设置为营业，平时不干预
        if (this.workSchedule == SCHEDULE_ALL) {
            if (force) {
                safeSetMachineActive(true);
            }
            lastDayPhase = -1; // 重置时间段缓存
            return;
        }
        
        // 歇业模式：切换时设置为停业，平时不干预
        if (this.workSchedule == SCHEDULE_CLOSED) {
            if (force) {
                safeSetMachineActive(false);
            }
            lastDayPhase = -1;
            return;
        }
        
        // 白天/黑天模式：使用时间段比较检测时间节点
        int dayTime = (int)(this.level.getDayTime() % 24000);
        int currentPhase = getDayPhase(dayTime);
        
        if (force) {
            // 切换模式时立即设置一次
            boolean inWorkTime = isInWorkTime(dayTime);
            safeSetMachineActive(inWorkTime);
        } else if (lastDayPhase >= 0 && lastDayPhase != currentPhase) {
            // 时间段发生变化（跨过了日出或日落），才设置打单机状态
            boolean inWorkTime = isInWorkTime(dayTime);
            safeSetMachineActive(inWorkTime);
            // 如果刚到休息时间（不在工作时间），响铃
            if (!inWorkTime) {
                playBellSound();
            }
        }
        
        lastDayPhase = currentPhase;
    }
    
    // 初始化反射
    private void initReflection() {
        if (reflectionInitialized) return;
        try {
            Class<?> machineClass = Class.forName("cn.breezeth.ordertocook.block.entity.OrderMachineBlockEntity");
            activeField = machineClass.getDeclaredField("active");
            activeField.setAccessible(true);
            reflectionInitialized = true;
        } catch (Exception e) {
            reflectionInitialized = true; // 标记为已尝试，避免重复尝试
        }
    }
    
    // 设置打单机营业状态
    private void setMachineActive(boolean active) {
        if (!this.hasBoundMachine || this.boundMachinePos == null) return;
        if (this.level == null || this.level.isClientSide) return;
        
        BlockEntity be = this.level.getBlockEntity(this.boundMachinePos);
        if (be == null) return;
        
        initReflection();
        if (activeField == null) return;
        
        try {
            boolean current = activeField.getBoolean(be);
            if (current != active) {
                activeField.setBoolean(be, active);
                be.setChanged();
                // 同步到客户端
                if (be instanceof net.minecraft.world.level.block.entity.BlockEntity) {
                    this.level.sendBlockUpdated(this.boundMachinePos, be.getBlockState(), be.getBlockState(), 3);
                }
                // 只播报，不写激活账本：这是「营业时间到点自动开关打单机」，不是排班表总开关变化，
                // 写账本会让 10 tick 轮询把 ActivationCache 误判成「刚变化」而补发一条反向提示
                if (this.level instanceof net.minecraft.server.level.ServerLevel serverLevel) {
                    com.icewolf.maidrestaurant.business.core.OrderBridge.broadcastActivation(serverLevel, this.boundMachinePos, active);
                }
            }
        } catch (Exception e) {
            // 静默失败
        }
    }
    
    // 播放下班铃声（仙女铃铛，柔和梦幻）
    private void playBellSound() {
        if (!this.bellEnabled) return;
        if (this.level == null || this.level.isClientSide) return;
        this.level.playSound(null, this.worldPosition, ModSounds.CLOSING_BELL.get(), SoundSource.BLOCKS, 0.8f, 1.0f);
    }
    
    // tick方法
    public static <T extends BlockEntity> void tick(Level level, BlockPos pos, BlockState state, T blockEntity) {
        if (!(blockEntity instanceof ScheduleBoardBlockEntity board)) return;
        if (level.isClientSide) return;
        
        try {
            long gameTime = level.getGameTime();
            // 每100tick（5秒）检查一次，日出/日落检测不需要秒级精度
            if (gameTime - board.lastCheckTick < 100) return;
            board.lastCheckTick = gameTime;

            // 等级只影响 GUI 显示（业务逻辑仍由 ProgressionManager 实时读打单机），不参与营业时间判定
            board.refreshBoundMachineLevel();

            // 全天模式或未绑定打单机时，完全不干预，直接返回
            if (board.workSchedule == SCHEDULE_ALL || !board.hasBoundMachine) {
                return;
            }
            
            // 检查并更新营业状态
            board.checkAndUpdateMachineState(false);
        } catch (Exception e) {
            // 最外层保护：任何异常都不扩散，避免影响女仆AI或其他模组
        }
    }

    // 同步配置到客户端
    private void syncToClient() {
        this.setChanged();
        if (this.level != null && !this.level.isClientSide) {
            this.level.sendBlockUpdated(this.worldPosition, this.getBlockState(), this.getBlockState(), 3);
        }
    }

    // 方块被移除时清理激活缓存
    @Override
    public void setRemoved() {
        super.setRemoved();
        if (!this.movedSilently && this.hasBoundMachine && this.boundMachinePos != null && this.autoEnabled
                && this.level instanceof net.minecraft.server.level.ServerLevel serverLevel) {
            ActivationCache.deactivate(serverLevel, this.boundMachinePos);
            // 即时触发停用通知
            com.icewolf.maidrestaurant.business.core.OrderBridge.notifyActivation(serverLevel, this.boundMachinePos, false);
        }
        if (this.level != null && !this.level.isClientSide) {
            com.icewolf.maidrestaurant.business.core.RecipeBooks.invalidate(this.worldPosition);
        }
    }

    /**
     * 结构移动前调用：本次卸载不算拆除，不停用自动化、不播报。
     *
     * <p>但旧坐标要从激活缓存里摘掉：方块实体连同数据会被搬到新位置（排班表会按位移重算
     * 打单机的新坐标并在新位置激活），旧的「世界坐标世界里的打单机」已经不存在了；不摘的话
     * 激活缓存会永远留着一个幽灵打单机，按最近打单机归属时会被它抢走。
     */
    public void markMovedSilently(Level level) {
        this.movedSilently = true;
        if (this.hasBoundMachine && this.boundMachinePos != null && this.autoEnabled
                && level instanceof net.minecraft.server.level.ServerLevel serverLevel) {
            ActivationCache.deactivate(serverLevel, this.boundMachinePos);
        }
    }

    // 方块加载时注册到缓存
    @Override
    public void onLoad() {
        super.onLoad();
        if (this.hasBoundMachine && this.boundMachinePos != null && this.autoEnabled
                && this.level instanceof net.minecraft.server.level.ServerLevel serverLevel) {
            ActivationCache.activate(serverLevel, this.boundMachinePos);
            // 这里只注册缓存、不播报：方块加载（跨维度往返 / 区块重载）不是玩家操作，
            // 每次都喊一句「自动化已启动」是噪音；状态变化由总开关与拆除路径负责播报。
            // (不播报)
        }
        this.refreshBoundMachineLevel();
    }

    // ========== 配方管理 ==========

    public NonNullList<ItemStack> getRecipeBooks() {
        return this.recipeBooks;
    }

    public ItemStack getRecipeBook(int slot) {
        return slot >= 0 && slot < RECIPE_SLOTS ? this.recipeBooks.get(slot) : ItemStack.EMPTY;
    }

    public long getRecipeVersion() {
        return this.recipeVersion;
    }

    /**
     * 写入一格食谱并递增版本号。GUI 的 Slot.set 与 BE 二次校验都走这里。
     *
     * <p><b>存 copy，不存调用方的引用</b>：1.21.1 的容器点击流程在「把手上物品放进格子」之后
     * 还会对同一个 {@code ItemStack} 调 {@code setCount(0)} 把手上清空。如果我们直接存引用，
     * 格子里的书会跟着被清零 —— 表现就是「放进去了、派单也能展开（缓存还热），退出重进就没了」。
     */
    public void setRecipeBook(int slot, ItemStack stack) {
        if (slot < 0 || slot >= RECIPE_SLOTS) {
            return;
        }
        this.recipeBooks.set(slot, stack == null || stack.isEmpty() ? ItemStack.EMPTY : stack.copy());
        this.touchRecipes();
    }

    /** 内容变化后调用：换一个新的版本号并落盘。 */
    public void touchRecipes() {
        this.recipeVersion = RECIPE_VERSION_SEQ.getAndIncrement();
        this.setChanged();
    }

    public MenuProvider getMenuProvider() {
        return new MenuProvider() {
            public Component getDisplayName() {
                return Component.translatable("block.maid_restaurant_business.schedule_board");
            }

            @Nullable
            public AbstractContainerMenu createMenu(int id, Inventory inventory, Player player) {
                // 打开界面时立刻取一次等级，避免刚升级还要等 5 秒轮询才显示解锁状态
                ScheduleBoardBlockEntity.this.refreshBoundMachineLevel();
                return new ScheduleBoardMenu(id, inventory, ScheduleBoardBlockEntity.this);
            }
        };
    }

    public void loadAdditional(CompoundTag tag, net.minecraft.core.HolderLookup.Provider provider) {
        super.loadAdditional(tag, provider);
        this.hasBoundMachine = tag.getBoolean(TAG_HAS_MACHINE);
        if (this.hasBoundMachine) {
            this.boundMachinePos = new BlockPos(tag.getInt(TAG_MACHINE_X), tag.getInt(TAG_MACHINE_Y), tag.getInt(TAG_MACHINE_Z));
            this.boundMachineLevel = tag.getInt(TAG_BOUND_MACHINE_LEVEL);
        } else {
            this.boundMachinePos = null;
            this.boundMachineLevel = 0;
        }
        // 结构移动（sable 装配/拆解、被活塞推）：自身坐标变了，绑定坐标按同一位移平移。
        // 普通重进存档时位移为 0，不改变任何东西；旧存档没有 SelfX 时直接跳过，等下一次保存补上。
        if (this.hasBoundMachine && this.boundMachinePos != null && tag.contains(TAG_SELF_X)) {
            BlockPos oldSelf = new BlockPos(tag.getInt(TAG_SELF_X), tag.getInt(TAG_SELF_Y), tag.getInt(TAG_SELF_Z));
            BlockPos delta = this.worldPosition.subtract(oldSelf);
            if (delta.getX() != 0 || delta.getY() != 0 || delta.getZ() != 0) {
                this.boundMachinePos = this.boundMachinePos.offset(delta);
            }
        }
        this.autoEnabled = tag.contains(TAG_AUTO_ENABLED) ? tag.getBoolean(TAG_AUTO_ENABLED) : true;
        this.autoDelivery = tag.contains(TAG_AUTO_DELIVERY) ? tag.getBoolean(TAG_AUTO_DELIVERY) : true;
        this.autoPackaging = tag.contains(TAG_AUTO_PACKAGING) ? tag.getBoolean(TAG_AUTO_PACKAGING) : true;
        this.autoCooking = tag.contains(TAG_AUTO_COOKING) ? tag.getBoolean(TAG_AUTO_COOKING) : true;
        this.autoPreCooking = tag.contains(TAG_AUTO_PRE_COOKING) ? tag.getBoolean(TAG_AUTO_PRE_COOKING) : true;
        this.autoCollect = tag.contains(TAG_AUTO_COLLECT) ? tag.getBoolean(TAG_AUTO_COLLECT) : true;
        this.autoWash = tag.contains(TAG_AUTO_WASH) ? tag.getBoolean(TAG_AUTO_WASH) : true;
        this.minPlatesToWash = tag.contains(TAG_MIN_PLATES_TO_WASH) ? tag.getInt(TAG_MIN_PLATES_TO_WASH) : 3;
        if (this.minPlatesToWash < 1) this.minPlatesToWash = 3;
        this.workSchedule = tag.contains(TAG_WORK_SCHEDULE) ? tag.getInt(TAG_WORK_SCHEDULE) : SCHEDULE_ALL;
        this.bellEnabled = tag.contains(TAG_BELL_ENABLED) ? tag.getBoolean(TAG_BELL_ENABLED) : true;
        dispatchMode = tag.contains("DispatchMode") ? tag.getInt("DispatchMode") : -1;
        this.autoAccept = tag.contains(TAG_AUTO_ACCEPT) ? tag.getBoolean(TAG_AUTO_ACCEPT) : false;

        // 食谱：读 NBT 后强制换一个新版本号（版本号本身不落盘），
        // 这样区块重载 / 破坏后原位置再放新表都不会复用旧的解析缓存。
        this.recipeBooks = NonNullList.withSize(RECIPE_SLOTS, ItemStack.EMPTY);
        int failed = 0;
        Tag rawBooks = tag.get(TAG_RECIPE_BOOKS);
        if (rawBooks instanceof CompoundTag booksTag && booksTag.contains(ContainerHelper.TAG_ITEMS, Tag.TAG_LIST)) {
            // 现行格式：照抄原版容器的存法（"Items" 子表 + 每格 "Slot" 字节）
            ContainerHelper.loadAllItems(booksTag, this.recipeBooks, provider);
        } else if (rawBooks instanceof ListTag legacy) {
            // 0.3.2 早期格式：ListTag 下标即槽位。那版把 ItemStack#save 的返回值丢了，
            // 写出来 27 个格子全是空 CompoundTag，所以这里只可能读到空（留着兼容旧存档）。
            for (int i = 0; i < Math.min(legacy.size(), RECIPE_SLOTS); i++) {
                CompoundTag entry = legacy.getCompound(i);
                if (entry.isEmpty()) {
                    continue; // 空格子，正常
                }
                ItemStack stack = ItemStack.parse(provider, entry).orElse(ItemStack.EMPTY);
                if (!stack.isEmpty()) {
                    this.recipeBooks.set(i, stack);
                } else {
                    failed++;
                }
            }
        }
        this.recipeVersion = RECIPE_VERSION_SEQ.getAndIncrement();
        // 只有「标签里有东西却解析不出物品」才值得报：那说明渲染/组件层面真的坏了。
        if (failed > 0) {
            com.icewolf.maidrestaurant.business.util.Diag.warn("recipebook.parse_fail",
                    "[配方书] {} 格食谱解析失败（旧格式存档），已按空格处理", failed);
        }
    }

    protected void saveAdditional(CompoundTag tag, net.minecraft.core.HolderLookup.Provider provider) {
        super.saveAdditional(tag, provider);
        tag.putInt(TAG_SELF_X, this.worldPosition.getX());
        tag.putInt(TAG_SELF_Y, this.worldPosition.getY());
        tag.putInt(TAG_SELF_Z, this.worldPosition.getZ());
        tag.putBoolean(TAG_HAS_MACHINE, this.hasBoundMachine);
        if (this.hasBoundMachine && this.boundMachinePos != null) {
            tag.putInt(TAG_MACHINE_X, this.boundMachinePos.getX());
            tag.putInt(TAG_MACHINE_Y, this.boundMachinePos.getY());
            tag.putInt(TAG_MACHINE_Z, this.boundMachinePos.getZ());
            tag.putInt(TAG_BOUND_MACHINE_LEVEL, this.boundMachineLevel);
        }
        tag.putBoolean(TAG_AUTO_ENABLED, this.autoEnabled);
        tag.putBoolean(TAG_AUTO_DELIVERY, this.autoDelivery);
        tag.putBoolean(TAG_AUTO_PACKAGING, this.autoPackaging);
        tag.putBoolean(TAG_AUTO_COOKING, this.autoCooking);
        tag.putBoolean(TAG_AUTO_PRE_COOKING, this.autoPreCooking);
        tag.putBoolean(TAG_AUTO_COLLECT, this.autoCollect);
        tag.putBoolean(TAG_AUTO_WASH, this.autoWash);
        tag.putInt(TAG_MIN_PLATES_TO_WASH, this.minPlatesToWash);
        tag.putInt(TAG_WORK_SCHEDULE, this.workSchedule);
        tag.putBoolean(TAG_BELL_ENABLED, this.bellEnabled);
        tag.putBoolean(TAG_AUTO_ACCEPT, this.autoAccept);
        if (dispatchMode >= 0) tag.putInt("DispatchMode", dispatchMode);

        // 照抄原版容器（箱子/桶）的存法：ContainerHelper 会建 "Items" 子表，每格写 "Slot" 字节，
        // 空槽直接跳过。
        //
        // 不要写回传进去的 tag：1.21.1 的 ItemStack#save(provider, tag) 返回的是**新对象**
        //（NbtOps 的记录构建器走 compoundtag.shallowCopy()，传入的 tag 只被读不被写），
        // 丢掉返回值就会存出 27 个空 CompoundTag —— 「退出重进书没了」就是它。
        CompoundTag booksTag = new CompoundTag();
        ContainerHelper.saveAllItems(booksTag, this.recipeBooks, true, provider);
        tag.put(TAG_RECIPE_BOOKS, booksTag);
    }

    // ========== 客户端同步方法 ==========
    @Override
    public ClientboundBlockEntityDataPacket getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }

    @Override
    public CompoundTag getUpdateTag(net.minecraft.core.HolderLookup.Provider provider) {
        CompoundTag tag = new CompoundTag();
        this.saveAdditional(tag, provider);
        return tag;
    }
}
