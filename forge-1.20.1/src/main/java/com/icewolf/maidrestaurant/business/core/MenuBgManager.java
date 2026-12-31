package com.icewolf.maidrestaurant.business.core;

import com.icewolf.maidrestaurant.business.util.Diag;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import net.minecraftforge.fml.loading.FMLPaths;

/** 服务端饭店菜单背景图库：读取/列举/写入位于 config 下的公用目录。 */
public final class MenuBgManager {
    private MenuBgManager() {}

    public static Path serverDir() {
        Path dir = FMLPaths.CONFIGDIR.get()
                .resolve("maid_restaurant_business")
                .resolve(MenuBgConstants.SERVER_SUBDIR);
        try {
            Files.createDirectories(dir);
            writeReadme(dir);
        } catch (IOException e) {
            Diag.warn("menu.bg.dir", "MenuBgManager: 无法创建服务端背景图目录", e);
        }
        return dir;
    }

    private static void writeReadme(Path dir) {
        Path readme = dir.resolve("README.txt");
        if (Files.exists(readme)) return;
        String text = """
                饭店菜单背景图库（服务器端公用）

                放置规则：
                - 仅支持 PNG 格式
                - 最长边不超过 1024 像素
                - 单个文件不超过 512 KB
                - 文件名仅限字母、数字、下划线、短横线、点，不超过 64 个字符
                - 玩家上传的图库上限：最多 64 张、总计 16 MB
                - 图片会被拉伸填满整个点单界面背景

                用法：
                - 管理员：把 PNG 直接放进本文件夹，所有玩家在游戏内“设置背景”时都能看到并选用。
                - 玩家：可在点单界面设置里用“上传图片”按钮自助上传（经过同样的格式/尺寸/大小校验）。
                  服务器可在 config/maid_restaurant_business/menu.toml 的 menuBgUploadMode 设置上传权限：
                  EVERYONE=所有玩家（默认）、OP_ONLY=仅 OP 与单人房主、DISABLED=关闭玩家上传。
                """;
        try {
            Files.writeString(readme, text);
        } catch (IOException ignored) {
            // 只读目录也无妨，仅作为提示
        }
    }

    /** 列举图库内所有合法 .png 文件名（按字典序），过滤非法文件名与保留名。 */
    public static List<String> listNames() {
        Path dir = serverDir();
        List<String> names = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> n.toLowerCase().endsWith(".png"))
                    .filter(n -> MenuBgConstants.isSafeName(n) && !MenuBgConstants.isReservedName(n))
                    .sorted()
                    .forEach(names::add);
        } catch (IOException e) {
            Diag.warn("menu.bg.list", "MenuBgManager: 列出背景图失败", e);
        }
        return names;
    }

    /** 读取某背景图字节（文件名不合法、保留名或不存在返回 null）。 */
    public static byte[] readBytes(String name) {
        if (!MenuBgConstants.isSafeName(name) || MenuBgConstants.isReservedName(name)) return null;
        Path f = serverDir().resolve(name);
        if (!Files.isRegularFile(f)) return null;
        try {
            return Files.readAllBytes(f);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 写入某背景图字节：校验文件名、PNG 头/尺寸、单文件大小与图库总量配额。
     * 同步执行，避免多人同时上传时绕过配额检查。
     */
    public static synchronized boolean saveBytes(String name, byte[] data) {
        if (!MenuBgConstants.isSafeName(name) || MenuBgConstants.isReservedName(name)) return false;
        if (data == null || data.length == 0 || data.length > MenuBgConstants.MAX_FILE_BYTES) return false;
        if (!MenuBgConstants.isValidPng(data)) return false;
        Path dir = serverDir();
        Path f = dir.resolve(name);
        boolean exists = Files.isRegularFile(f);
        int fileCount = 0;
        long usedBytes = 0L;
        try (Stream<Path> s = Files.list(dir)) {
            List<Path> entries = s.filter(Files::isRegularFile).toList();
            for (Path p : entries) {
                String n = p.getFileName().toString();
                if (!n.toLowerCase().endsWith(".png")) continue;
                fileCount++;
                try {
                    usedBytes += Files.size(p);
                } catch (IOException ignored) {
                }
            }
        } catch (IOException e) {
            Diag.warn("menu.bg.quota", "MenuBgManager: 统计图库容量失败", e);
            return false;
        }
        if (!exists && fileCount >= MenuBgConstants.MAX_LIBRARY_FILES) return false;
        long oldSize = 0L;
        if (exists) {
            try {
                oldSize = Files.size(f);
            } catch (IOException ignored) {
            }
        }
        long nextUsed = usedBytes - oldSize + data.length;
        if (nextUsed > MenuBgConstants.MAX_LIBRARY_BYTES) return false;
        try {
            Files.write(f, data);
            return true;
        } catch (IOException e) {
            Diag.warn("menu.bg.save", "MenuBgManager: 保存背景图失败 {}", name, e);
            return false;
        }
    }
}
