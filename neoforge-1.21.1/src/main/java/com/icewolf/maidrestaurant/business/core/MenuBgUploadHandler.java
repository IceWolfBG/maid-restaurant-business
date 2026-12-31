package com.icewolf.maidrestaurant.business.core;

import com.icewolf.maidrestaurant.business.config.MenuConfig;
import java.io.ByteArrayOutputStream;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ServerPlayer;

/**
 * 服务端菜单背景上传会话管理。
 *
 * <p>安全边界：
 * <ul>
 *   <li>每个玩家同一时间只能有一个上传会话，最多暂存 {@link MenuBgConstants#MAX_FILE_BYTES} 字节；</li>
 *   <li>分片必须严格按 index 递增，单块不超过 {@link MenuBgConstants#CHUNK_SIZE}；</li>
 *   <li>会话超过 {@link MenuBgConstants#UPLOAD_SESSION_TIMEOUT_MS} 未继续自动清理；</li>
 *   <li>收齐后校验 PNG 签名与 IHDR 尺寸，再交给 {@link MenuBgManager#saveBytes} 校验配额落盘；</li>
 *   <li>前置权限读取 {@code MenuConfig.menuBgUploadMode}（默认所有玩家，服主可改为仅 OP 或关闭）。</li>
 * </ul>
 */
public final class MenuBgUploadHandler {
    private MenuBgUploadHandler() {}

    private static final class Session {
        final String name;
        final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int nextIndex;
        long lastActivity;

        Session(String name, long now) {
            this.name = name;
            this.nextIndex = 0;
            this.lastActivity = now;
        }
    }

    private static final Map<UUID, Session> SESSIONS = new ConcurrentHashMap<>();

    /** 是否允许该玩家上传菜单背景图。 */
    public static boolean canUpload(ServerPlayer sender) {
        if (sender == null) return false;
        MenuConfig.UploadMode mode = MenuConfig.menuBgUploadMode;
        if (mode == null) return false;
        switch (mode) {
            case DISABLED:
                return false;
            case OP_ONLY:
                try {
                    if (sender.hasPermissions(2)) return true;
                    return sender.getServer() != null
                            && sender.getServer().isSingleplayerOwner(sender.getGameProfile());
                } catch (Throwable ignored) {
                    return false;
                }
            case EVERYONE:
            default:
                return true;
        }
    }

    private static void cleanup(long now) {
        SESSIONS.entrySet().removeIf(e ->
                now - e.getValue().lastActivity > MenuBgConstants.UPLOAD_SESSION_TIMEOUT_MS);
    }

    /**
     * 处理一片上传数据。
     *
     * @return 仅当本片是最后一片、且通过 PNG 与图库校验并成功落盘时返回 true
     */
    public static synchronized boolean handle(ServerPlayer sender, String name, int index, boolean isLast, byte[] data) {
        long now = System.currentTimeMillis();
        cleanup(now);
        if (sender == null || data == null || index < 0 || data.length == 0
                || data.length > MenuBgConstants.CHUNK_SIZE) {
            if (sender != null) SESSIONS.remove(sender.getUUID());
            return false;
        }
        if (!MenuBgConstants.isSafeName(name) || MenuBgConstants.isReservedName(name)) {
            SESSIONS.remove(sender.getUUID());
            return false;
        }
        if (!canUpload(sender)) {
            SESSIONS.remove(sender.getUUID());
            return false;
        }
        UUID id = sender.getUUID();
        Session session = SESSIONS.get(id);
        if (index == 0) {
            // 新的上传（或重试）：丢弃旧会话，保证每玩家同时只有一个上传
            session = new Session(name, now);
            SESSIONS.put(id, session);
        } else if (session == null || !session.name.equals(name) || index != session.nextIndex) {
            SESSIONS.remove(id);
            return false;
        }
        if ((long) session.buffer.size() + data.length > MenuBgConstants.MAX_FILE_BYTES) {
            SESSIONS.remove(id);
            return false;
        }
        session.buffer.write(data, 0, data.length);
        session.nextIndex++;
        session.lastActivity = now;
        if (!isLast) return false;

        SESSIONS.remove(id);
        byte[] all = session.buffer.toByteArray();
        if (!MenuBgConstants.isValidPng(all)) return false;
        return MenuBgManager.saveBytes(name, all);
    }
}
