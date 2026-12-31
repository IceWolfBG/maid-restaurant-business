package com.icewolf.maidrestaurant.business.core;

/** 饭店菜单背景图：跨端共享的常量与文件/PNG 校验。 */
public final class MenuBgConstants {

    /** 服务端公用图库子目录（位于 config/maid_restaurant_business/ 下）。 */
    public static final String SERVER_SUBDIR = "menu_bg_server";

    /** 单次分片大小（字节），用于上传/下发，避免撞自定义包体积上限。 */
    public static final int CHUNK_SIZE = 32768;

    /** 图片最长边上限（像素）。 */
    public static final int MAX_EDGE = 1024;

    /** 单个图片文件体积上限（字节）。 */
    public static final int MAX_FILE_BYTES = 512 * 1024;

    /** 背景文件名最大长度（含 .png 后缀）。 */
    public static final int MAX_NAME_LENGTH = 64;

    /** 服务器公用图库最多保留的背景图数量。 */
    public static final int MAX_LIBRARY_FILES = 64;

    /** 服务器公用图库总容量上限（字节，16 MB）。 */
    public static final long MAX_LIBRARY_BYTES = 16L * 1024L * 1024L;

    /** 单次分片上传的会话超时（毫秒）：超过后未继续上传的暂存分片会被清理。 */
    public static final long UPLOAD_SESSION_TIMEOUT_MS = 30_000L;

    /** 模组 jar 内置背景图的引用名。 */
    public static final String BUILTIN_NAME = "builtin_default_cover.png";

    /** 模组 jar 内置背景图的资源路径（相对 assets/maid_restaurant_business/）。 */
    public static final String BUILTIN_RES_PATH = "textures/menu_bg/menu_bg_builtin.png";

    private MenuBgConstants() {}

    /** 该背景名是否为 jar 内置图（不从服务器图库拉取，客户端本地直接加载）。 */
    public static boolean isBuiltin(String name) {
        return BUILTIN_NAME.equals(name);
    }

    /** 保留名：不允许玩家上传/覆盖，避免与内置图重名。 */
    public static boolean isReservedName(String name) {
        return name != null && BUILTIN_NAME.equalsIgnoreCase(name);
    }

    /** 仅允许长度不超过 64 的纯文件名，禁止路径穿越、以点开头与非法字符。 */
    public static boolean isSafeName(String name) {
        if (name == null || name.isEmpty() || name.length() > MAX_NAME_LENGTH) return false;
        if (name.startsWith(".")) return false;
        if (name.contains("/") || name.contains("\\") || name.contains("..")) return false;
        return name.matches("[A-Za-z0-9_\\-\\.]+\\.png");
    }

    /**
     * 服务端 PNG 内容校验：校验 8 字节签名与 IHDR 中的宽高。
     *
     * <p>只读头部即可挡住非图片数据与超大尺寸声明；完整解码仍由客户端选图时的
     * {@code NativeImage} 与服务端写入后的正常读取兜底。</p>
     */
    public static boolean isValidPng(byte[] data) {
        if (data == null || data.length < 24) return false;
        if ((data[0] & 0xFF) != 0x89 || data[1] != 0x50 || data[2] != 0x4E || data[3] != 0x47
                || data[4] != 0x0D || data[5] != 0x0A || data[6] != 0x1A || data[7] != 0x0A) {
            return false;
        }
        // 第一个块必须是长度为 13 的 IHDR
        if (data[8] != 0 || data[9] != 0 || data[10] != 0 || data[11] != 13) return false;
        if (data[12] != 'I' || data[13] != 'H' || data[14] != 'D' || data[15] != 'R') return false;
        long width = ((long) (data[16] & 0xFF) << 24) | ((long) (data[17] & 0xFF) << 16)
                | ((long) (data[18] & 0xFF) << 8) | (long) (data[19] & 0xFF);
        long height = ((long) (data[20] & 0xFF) << 24) | ((long) (data[21] & 0xFF) << 16)
                | ((long) (data[22] & 0xFF) << 8) | (long) (data[23] & 0xFF);
        return width >= 1 && height >= 1 && width <= MAX_EDGE && height <= MAX_EDGE;
    }
}
