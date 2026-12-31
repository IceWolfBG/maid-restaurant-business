package com.icewolf.maidrestaurant.business.client;

import com.github.tartaricacid.touhoulittlemaid.api.ILittleMaid;
import com.github.tartaricacid.touhoulittlemaid.api.LittleMaidExtension;
import com.github.tartaricacid.touhoulittlemaid.client.animation.HardcodedAnimationManger;
import com.github.tartaricacid.touhoulittlemaid.client.renderer.entity.GeckoEntityMaidRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.world.entity.Mob;

/**
 * 车万女仆官方扩展入口：注册端盘姿势动画与餐盘渲染层。
 * TLM 自动扫描 {@link LittleMaidExtension} 注解并实例化（需要 public 无参构造）。
 *
 * <p>客户端实现放在 {@link MaidCarryClientHooks}，这里用反射转发：
 * 专用服务端也会实例化本扩展类，但不会调用两个渲染注册方法，避免服务端加载客户端渲染类。</p>
 */
@LittleMaidExtension
public class MaidCarryExtension implements ILittleMaid {

    public MaidCarryExtension() {}

    @Override
    public void addHardcodeAnimation(HardcodedAnimationManger manager) {
        try {
            Class.forName("com.icewolf.maidrestaurant.business.client.MaidCarryClientHooks")
                    .getMethod("registerAnimation", HardcodedAnimationManger.class)
                    .invoke(null, manager);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void addAdditionGeckoMaidLayer(GeckoEntityMaidRenderer<? extends Mob> renderer,
                                          EntityRendererProvider.Context context) {
        try {
            Class.forName("com.icewolf.maidrestaurant.business.client.MaidCarryClientHooks")
                    .getMethod("registerLayer", GeckoEntityMaidRenderer.class,
                            EntityRendererProvider.Context.class)
                    .invoke(null, renderer, context);
        } catch (Throwable ignored) {
        }
    }
}
