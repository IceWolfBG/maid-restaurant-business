package com.icewolf.maidrestaurant.business.core;

import com.icewolf.maidrestaurant.business.util.Diag;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.UUID;
import net.minecraft.server.level.ServerLevel;

/** Optional, read-only adapter for OtcPlus 1.2. No optional types in linkage signatures. */
final class ReviewAccess {
    private record Link(Method data, Field book, Method order, Method guest,
                        Field time, Field locked, Method percent) {}
    private static final Link LINK = resolve();
    private static boolean failed;

    private static Link resolve() {
        if (!net.minecraftforge.fml.ModList.get().isLoaded("otcplus")) return null;
        try {
            String root = "com.icewolf.otcplus.review.";
            ClassLoader loader = ReviewAccess.class.getClassLoader();
            Class<?> data = Class.forName(root + "ReviewData", false, loader);
            Class<?> book = Class.forName(root + "ReviewBook", false, loader);
            Class<?> visit = Class.forName(root + "ReviewBook$Visit", false, loader);
            Field time = visit.getDeclaredField("time");
            Link l = new Link(data.getDeclaredMethod("get", ServerLevel.class), data.getDeclaredField("book"),
                    book.getDeclaredMethod("order", String.class), book.getDeclaredMethod("guest", UUID.class),
                    time, visit.getDeclaredField("locked"), time.getType().getMethod("percent", long.class));
            for (var member : java.util.List.<java.lang.reflect.AccessibleObject>of(
                    l.data, l.book, l.order, l.guest, l.time, l.locked, l.percent)) member.setAccessible(true);
            return l;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Diag.warn("dispatch.compat", "OtcPlus 满意度接口不可用，沿用原调度 {}", e.toString());
            return null;
        }
    }

    static boolean available() { return LINK != null && !failed; }

    static double mood(ServerLevel level, Object id) {
        if (!available() || id == null) return Double.NaN;
        try {
            Object book = LINK.book.get(LINK.data.invoke(null, level));
            Object visit = (id instanceof UUID ? LINK.guest : LINK.order).invoke(book, id);
            if (visit == null || LINK.locked.getInt(visit) != 0) return Double.NaN;
            return (double)LINK.percent.invoke(LINK.time.get(visit), level.getGameTime());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            failed = true;
            Diag.warn("dispatch.read", "OtcPlus 满意度读取失败，沿用原调度 {}", e.toString());
            return Double.NaN;
        }
    }
}
