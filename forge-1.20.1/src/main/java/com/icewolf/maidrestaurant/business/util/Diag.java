package com.icewolf.maidrestaurant.business.util;

import com.icewolf.maidrestaurant.business.MaidRestaurantBusiness;
import com.icewolf.maidrestaurant.business.config.PerformanceConfig;
import com.icewolf.maidrestaurant.business.util.Diag;

/**
 * 统一日志门面：把「正常业务事件」与「真异常」分开，避免正常游玩时日志刷屏。
 *
 * <p>本项目有三类日志，写代码时必须按类别选方法：
 * <ol>
 *   <li>{@link #flow} —— <b>正常业务事件</b>：一次任务因为游戏内合理原因结束（顾客走了、速递站满了、
 *       女仆背包满了、订单被玩家取走……）。这些在正常运行中<b>每分钟都会发生几十次</b>，默认完全不输出；
 *       打开 {@code performance.toml -> debugPerformance} 后才以 DEBUG 级别输出，并且同一个 key 5 秒内只出一条。</li>
 *   <li>{@link #warn} —— <b>不该发生但可恢复</b>：反射方法找不到、存档写失败、API 版本变了。
 *       正常游玩也会输出，但按 key 节流（默认 10 秒一条），不会因为每 tick 重试而刷屏。</li>
 *   <li>{@link #error} —— <b>异常</b>：直接带堆栈输出，必须能被玩家/我们一眼看到，不做节流。</li>
 * </ol>
 *
 *
 * <p><b>热路径约定</b>（每 tick / 每单都会走到的位置）：
 * <ul>
 *   <li>每 tick 的兜底 {@code catch}：{@link #warnEvery} + 1200 tick，例如
 *       {@code Diag.warnEvery("tick.delivery", 1200L, "...", t)}。一个持久异常只写一份堆栈，不再每 tick 一行。</li>
 *   <li>每单/每次交付都可能重复失败的节点（发薪、反射交付、塞速递站）：{@link #warnEvery} + 600 tick。</li>
 *   <li>{@link #error} 只给「一次性初始化、存档读写、注册」这类不会重复触发的异常；放在热路径上等于刷屏。</li>
 *   <li>节流键一律用语义名（{@code deliver.no_owner}），不要写 {@code 文件名:行号}——行号会随重构漂移，
 *       等于每次都换一个新桶，历史节流状态失效。</li>
 * </ul>
 * <p>为什么不直接用 {@code LOGGER.warn}：SLF4J 的 WARN 不归 {@code debugPerformance} 管，
 * 一旦某条 warn 落在每 tick/每轮派发路径上，正常玩就会把日志刷满，而真正的报错被淹没。
 */
public final class Diag {

    private Diag() {
    }

    /** 业务事件（flow）的默认节流间隔：100 tick = 5 秒。 */
    private static final long FLOW_INTERVAL = 100L;
    /** 可恢复异常（warn）的默认节流间隔：200 tick = 10 秒。 */
    private static final long WARN_INTERVAL = 200L;

    /**
     * 全局游戏时间，由 {@code BusinessManager#tick} 每 tick 推进一次。
     *
     * <p>节流需要一个单调时间源，但调用点遍布各个桥（手里不一定有 {@code ServerLevel}）。
     * 与其把 gameTime 一路透传，不如在这里存一份：它只用于「日志要不要打」，不参与任何业务判定。
     */
    private static volatile long clock;

    /** 推进全局时间（只增不减，跨维度取最大值）。 */
    public static void setTick(long gameTime) {
        if (gameTime > clock) {
            clock = gameTime;
        }
    }

    /** {@code debugPerformance} 是否打开（等价于「现在要不要输出诊断」）。 */
    public static boolean on() {
        return PerformanceConfig.debugPerformance;
    }

    /** 诊断明细：只在 {@code debugPerformance} 打开时输出，不做节流（调用点自行保证频率）。 */
    public static void debug(String pattern, Object... args) {
        if (PerformanceConfig.debugPerformance) {
            MaidRestaurantBusiness.LOGGER.debug(pattern, args);
        }
    }

    /**
     * 正常业务事件：默认静默，{@code debugPerformance} 打开后 5 秒最多一条。
     *
     * @param key 事件分类键（同一类事件共用一个键，例如 {@code "deliver.no_customer"}）
     */
    public static void flow(String key, String pattern, Object... args) {
        if (!PerformanceConfig.debugPerformance) {
            return;
        }
        if (LogThrottle.allow("flow:" + key, clock, FLOW_INTERVAL)) {
            MaidRestaurantBusiness.LOGGER.debug(pattern, args);
        }
    }

    /**
     * 关键业务事件：<b>始终输出</b>（INFO 级），按 key 5 秒节流。
     *
     * <p>只给「必须能在正式日志里查到」的少数低频事件用——自愈恢复、兼容层降级这类
     * 「事后想复盘，但玩家不会去开 debugPerformance」的节点。不要用在每轮派发的路径上，
     * 也不要用在每次建树/展开的路径上（一单能刷十几行）。
     *
     * @param key 事件分类键（同一类事件共用一个键）
     */
    public static void info(String key, String pattern, Object... args) {
        if (LogThrottle.allow("info:" + key, clock, FLOW_INTERVAL)) {
            MaidRestaurantBusiness.LOGGER.info(pattern, args);
        }
    }

    /** 可恢复异常：始终输出，按 key 10 秒节流。 */
    public static void warn(String key, String pattern, Object... args) {
        if (LogThrottle.allow("warn:" + key, clock, WARN_INTERVAL)) {
            MaidRestaurantBusiness.LOGGER.warn(pattern, args);
        }
    }

    /** 可恢复异常（自定义节流间隔）。 */
    public static void warnEvery(String key, long intervalTicks, String pattern, Object... args) {
        if (LogThrottle.allow("warn:" + key, clock, intervalTicks)) {
            MaidRestaurantBusiness.LOGGER.warn(pattern, args);
        }
    }

    /** 异常：不节流、带堆栈。 */
    public static void error(String pattern, Object... args) {
        MaidRestaurantBusiness.LOGGER.error(pattern, args);
    }
}
