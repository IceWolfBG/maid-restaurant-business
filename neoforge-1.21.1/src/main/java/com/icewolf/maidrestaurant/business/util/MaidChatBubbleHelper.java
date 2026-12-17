package com.icewolf.maidrestaurant.business.util;

import com.github.tartaricacid.touhoulittlemaid.entity.chatbubble.IChatBubbleData;
import com.github.tartaricacid.touhoulittlemaid.entity.chatbubble.implement.TextChatBubbleData;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.icewolf.maidrestaurant.business.util.Diag;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.network.chat.Component;

/**
 * 女仆对话气泡工具类
 * 用于在女仆工作的关键节点显示可爱的对话气泡
 */
public class MaidChatBubbleHelper {
    private static final Random RANDOM = new Random();
    /** 每个气泡类型的候选条数（文案全部走语言键 bubble.business.<type>.<0..3>）。 */
    private static final int BUBBLE_VARIANTS = 4;
    
    // 记录每个女仆的气泡状态（使用ConcurrentHashMap确保多人模式线程安全）
    private static final Map<UUID, Long> lastBubbleTime = new ConcurrentHashMap<>();
    private static final Map<UUID, String> lastBubbleType = new ConcurrentHashMap<>();
    
    // ==================== 厨师女仆气泡 ====================
    
    /** 按气泡类型随机取一条翻译键文案：{@code bubble.business.<type>.<0..3>}。 */
    private static Component bubbleText(String type) {
        return Component.translatable("bubble.business." + type + "." + RANDOM.nextInt(BUBBLE_VARIANTS));
    }

    // ==================== 侍者女仆气泡 ====================
    
    /**
     * 侍者开始送餐
     */
    public static void waiterStartDelivery(EntityMaid maid) {
        showBubble(maid, "waiter_delivery", 60);
    }
    
    /**
     * 侍者送餐完成
     */
    public static void waiterDeliveryDone(EntityMaid maid) {
        showBubble(maid, "waiter_delivery_done", 60);
    }
    
    /**
     * 侍者打包食物
     */
    public static void waiterPacking(EntityMaid maid) {
        showBubble(maid, "waiter_packing", 40);
    }
    
    /**
     * 侍者收盘子
     */
    public static void waiterCollectPlate(EntityMaid maid) {
        showBubble(maid, "waiter_collect", 40);
    }
    
    /**
     * 侍者洗碗
     */
    public static void waiterWashing(EntityMaid maid) {
        showBubble(maid, "waiter_washing", 60);
    }
    
    /**
     * 侍者开始迎接到店（walk-in）顾客
     */
    public static void waiterGreetCustomer(EntityMaid maid) {
        showBubble(maid, "waiter_greet", 60);
    }

    // ==================== 错误提示气泡 ====================
    
    /**
     * 找不到顾客
     */
    public static void waiterCustomerNotFound(EntityMaid maid) {
        forceShowBubble(maid, "waiter_customer_not_found", 60);
    }
    
    /**
     * 找不到盘子架
     */
    public static void waiterPlateRackNotFound(EntityMaid maid) {
        forceShowBubble(maid, "waiter_plate_rack_not_found", 60);
    }
    
    /**
     * 速递站已满
     */
    public static void waiterStationFull(EntityMaid maid) {
        forceShowBubble(maid, "waiter_station_full", 60);
    }
    
    public static void waiterRestocking(EntityMaid maid) {
        showBubble(maid, "waiter_restocking", 60);
    }

    public static void waiterRestockNoLeather(EntityMaid maid) {
        forceShowBubble(maid, "waiter_restock_no_leather", 60);
    }

    // ==================== 核心方法 ====================
    
    /**
     * 显示气泡
     * @param maid 女仆实体
     * @param type 气泡类型（用于去重）
     * @param messages 可选消息列表
     * @param duration 持续时间（tick）
     */
    private static void showBubble(EntityMaid maid, String type, int duration) {
        if (maid == null) {
            return;
        }
        if (maid.level().isClientSide) {
            return;
        }
        
        UUID uuid = maid.getUUID();
        long now = maid.level().getGameTime();
        String maidName = maid.getName().getString();
        
        // 获取冷却时间（从配置读取，默认200tick=10秒）
        long cooldown = getBubbleCooldown();
        
        // 检查全局冷却
        Long lastTime = lastBubbleTime.get(uuid);
        if (lastTime != null && now - lastTime < cooldown) {
            return;
        }
        
        // 同类气泡去重（状态没变就不显示）
        String lastType = lastBubbleType.get(uuid);
        if (type.equals(lastType)) {
            return;
        }
        
        // 随机选一条：文案走语言键，跟随客户端语言
        Component text = bubbleText(type);
        
        try {
            // 显示气泡（使用create方法自定义持续时间）
            TextChatBubbleData bubbleData = TextChatBubbleData.create(
                duration, 
                text, 
                IChatBubbleData.TYPE_2, 
                IChatBubbleData.DEFAULT_PRIORITY
            );
            
            // 检查ChatBubbleManager是否可用
            Object manager = maid.getChatBubbleManager();
            if (manager == null) {
                Diag.warnEvery("bubble.no_manager", 1200L, "[气泡] ChatBubbleManager为null maid={}", maidName);
                return;
            }
            
            long key = maid.getChatBubbleManager().addChatBubble(bubbleData);
            
            // 记录状态
            lastBubbleTime.put(uuid, now);
            lastBubbleType.put(uuid, type);
        } catch (Exception e) {
            Diag.warnEvery("bubble.add_force", 600L, "[气泡] 添加失败 maid={} type={} error={}", maidName, type, e.toString(), e);
        }
    }
    
        
    
    /**
     * 强制显示气泡（忽略全局冷却，用于错误提示）
     * @param maid 女仆实体
     * @param type 气泡类型（用于去重）
     * @param messages 可选消息列表
     * @param duration 持续时间（tick）
     */
    private static void forceShowBubble(EntityMaid maid, String type, int duration) {
        if (maid == null) {
            return;
        }
        if (maid.level().isClientSide) {
            return;
        }
        
        UUID uuid = maid.getUUID();
        long now = maid.level().getGameTime();
        String maidName = maid.getName().getString();
        
        // 同类气泡去重（状态没变就不显示）
        String lastType = lastBubbleType.get(uuid);
        if (type.equals(lastType)) {
            return;
        }
        
        // 随机选一条：文案走语言键，跟随客户端语言
        Component text = bubbleText(type);
        
        try {
            // 显示气泡（使用create方法自定义持续时间）
            TextChatBubbleData bubbleData = TextChatBubbleData.create(
                duration, 
                text, 
                IChatBubbleData.TYPE_2, 
                IChatBubbleData.DEFAULT_PRIORITY
            );
            
            // 检查ChatBubbleManager是否可用
            Object manager = maid.getChatBubbleManager();
            if (manager == null) {
                Diag.warnEvery("bubble.no_manager", 1200L, "[气泡] ChatBubbleManager为null maid={}", maidName);
                return;
            }
            
            long key = maid.getChatBubbleManager().addChatBubble(bubbleData);
            
            // 记录状态
            lastBubbleTime.put(uuid, now);
            lastBubbleType.put(uuid, type);
        } catch (Exception e) {
            Diag.warnEvery("bubble.add_force", 600L, "[气泡] 添加失败 maid={} type={} error={}", maidName, type, e.toString(), e);
        }
    }
    
    /**
     * 状态改变时调用，清除同类气泡去重标记
     * 这样女仆切换任务时可以重新显示气泡
     */
    public static void onStateChanged(EntityMaid maid) {
        if (maid != null) {
            lastBubbleType.remove(maid.getUUID());
        }
    }
    
    /**
     * 获取气泡冷却时间（tick）
     */
    private static long getBubbleCooldown() {
        try {
            // 从配置读取，默认200tick（10秒）
            return com.icewolf.maidrestaurant.business.config.GameplayConfig.getBubbleCooldown();
        } catch (Exception e) {
            return 200L;
        }
    }
    
    /**
     * 清理已卸载女仆的数据（避免内存泄漏）
     */
    public static void cleanup(UUID uuid) {
        lastBubbleTime.remove(uuid);
        lastBubbleType.remove(uuid);
    }
}
