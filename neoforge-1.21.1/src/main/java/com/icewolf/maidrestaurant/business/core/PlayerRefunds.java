package com.icewolf.maidrestaurant.business.core;

import cn.breezeth.ordertocook.util.CoinUtils;
import net.minecraft.world.entity.player.Player;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.saveddata.SavedData;

/**
 * 离线待领台账：订单退款和速递收益按玩家 UUID 累计，下次登录时发放。
 * 绑定在主世界存储，随世界持久化。
 */
public class PlayerRefunds extends SavedData {
    private static final String NAME = "maid_restaurant_business_player_refunds";

    private final Map<UUID, Integer> pending = new HashMap<>();

    public static PlayerRefunds get(MinecraftServer server) {
        ServerLevel overworld = server.overworld();
        return overworld.getDataStorage()
                .computeIfAbsent(new SavedData.Factory<>(PlayerRefunds::new, PlayerRefunds::load, null), NAME);
    }

    /** Only called for the owner's temporary courier, with zero currency before this delivery. */
    static void collectOfflineCoins(MinecraftServer server, Player courier) {
        var inventory = courier.getInventory();
        int received = CoinUtils.countCoins(inventory);
        if (received <= 0) return;
        UUID id = courier.getUUID();
        PlayerRefunds ledger = get(server);
        // Inventory overloads only see physical coins or custom items. Never debit a wallet.
        if (ledger.canQueue(id, received) && CoinUtils.tryConsume(inventory, received)) {
            ledger.queueDelivery(id, received);
        }
    }

    private boolean canQueue(UUID owner, int profit) {
        int current = pending.getOrDefault(owner, 0);
        return owner != null && profit > 0 && current >= 0 && profit <= Integer.MAX_VALUE - current;
    }

    public boolean queueDelivery(UUID owner, int profit) {
        if (!canQueue(owner, profit)) return false;
        pending.merge(owner, profit, Integer::sum);
        setDirty();
        return true;
    }

    /** 退款：买家在线直接发放并提示；不在线则累计待领。 */
    public void refund(MinecraftServer server, UUID buyer, String buyerName, int amount) {
        if (amount <= 0 || buyer == null) return;
        ServerPlayer online = server.getPlayerList().getPlayer(buyer);
        if (online != null) {
            CoinUtils.giveCoins(online, amount);
            online.displayClientMessage(
                    Component.translatable("message.business.order.refunded", amount)
                            .withStyle(ChatFormatting.GOLD),
                    false);
        } else {
            pending.merge(buyer, amount, Integer::sum);
            setDirty();
        }
    }

    /** Grant offline refunds and courier proceeds to the real player on login. */
    public void grantOnLogin(ServerPlayer player) {
        UUID id = player.getUUID();
        Integer amount = pending.get(id);
        if (amount == null || amount <= 0) return;
        CoinUtils.giveCoins(player, amount);
        pending.remove(id);
        setDirty();
        player.displayClientMessage(Component.translatable("message.business.order.offline_balance", amount)
                .withStyle(ChatFormatting.GOLD), false);
    }

    // ===== 持久化 =====

    private static PlayerRefunds load(CompoundTag tag, HolderLookup.Provider provider) {
        PlayerRefunds data = new PlayerRefunds();
        CompoundTag p = tag.getCompound("pending");
        for (String k : p.getAllKeys()) {
            try {
                data.pending.put(UUID.fromString(k), p.getInt(k));
            } catch (IllegalArgumentException ignored) {}
        }
        return data;
    }

    @Override
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider provider) {
        CompoundTag p = new CompoundTag();
        for (Map.Entry<UUID, Integer> e : pending.entrySet()) {
            p.putInt(e.getKey().toString(), e.getValue());
        }
        tag.put("pending", p);
        return tag;
    }
}
