package com.icewolf.maidrestaurant.business.client.screen;

import com.icewolf.maidrestaurant.business.config.GameplayConfig;
import com.icewolf.maidrestaurant.business.menu.RecipeManageMenu;
import com.icewolf.maidrestaurant.business.menu.ScheduleBoardMenu;
import com.icewolf.maidrestaurant.business.network.OpenRecipeMenuPacket;
import com.icewolf.maidrestaurant.business.network.ScheduleBoardUpdatePacket;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import com.icewolf.maidrestaurant.business.core.Dispatch;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static com.icewolf.maidrestaurant.business.client.screen.BusinessArt.*;
import static com.icewolf.maidrestaurant.business.network.ScheduleBoardUpdatePacket.*;

public class ScheduleBoardScreen extends AbstractContainerScreen<ScheduleBoardMenu> {
    private static final ResourceLocation BG = gui("schedule_board_bg");
    private static final String PREFIX = "screen.business.schedule_board.";
    private static final String[] TASK = {"auto_accept", "ring", "cooking", "pre_cooking", "packaging", "delivery", "collect", "wash"};
    private static final int[] TYPES = {TYPE_AUTO_ACCEPT, TYPE_BELL_ENABLED, TYPE_AUTO_COOKING, TYPE_AUTO_PRE_COOKING,
            TYPE_AUTO_PACKAGING, TYPE_AUTO_DELIVERY, TYPE_AUTO_COLLECT, TYPE_AUTO_WASH};
    private static final int[] LEVELS = {3, 0, 1, 4, 0, 0, 2, 2};
    private final BooleanSupplier[] states;
    private final java.util.List<Key> keys = new java.util.ArrayList<>();

    public ScheduleBoardScreen(ScheduleBoardMenu menu, Inventory inv, Component title) {
        super(menu, inv, title);
        imageWidth = 272;
        imageHeight = 218;
        states = new BooleanSupplier[]{menu::isAutoAccept, menu::isBellEnabled, menu::isAutoCooking, menu::isAutoPreCooking,
                menu::isAutoPackaging, menu::isAutoDelivery, menu::isAutoCollect, menu::isAutoWash};
    }

    private static Component label(String key, Object... values) {
        return Component.translatable(PREFIX + key, values);
    }
    private void send(ScheduleBoardUpdatePacket packet) {
        if (menu.getBlockPos() != null) net.neoforged.neoforge.network.PacketDistributor.sendToServer(packet);
    }
    private int mode() {
        return menu.getBlockEntity() == null ? 0 : menu.getBlockEntity().getDispatchMode();
    }
    private boolean unlocked(int level) {
        return !GameplayConfig.levelBasedProgression || menu.getRestaurantLevel() >= level;
    }

    // Each control retains native keyboard navigation, narration and press sounds.
    private class Key extends Button {
        final Supplier<Component> title;
        final BooleanSupplier enabled, selected;
        final int task;
        String hint = "";
        Key(int x, int y, int w, int h, Supplier<Component> title, BooleanSupplier enabled, BooleanSupplier selected,
                int task, Runnable press) {
            super(ScheduleBoardScreen.this.leftPos+x, ScheduleBoardScreen.this.topPos+y,w,h,title.get(),b -> press.run(), DEFAULT_NARRATION);
            this.title = title;
            this.enabled = enabled;
            this.selected = selected;
            this.task = task;
        }
        void refresh() {
            active = enabled.getAsBoolean() && menu.getBlockEntity() != null;
            Component name = title.get();
            if (!name.equals(getMessage())) setMessage(name);
            String key = task == -2 ? "hint." + mode() : task >= 0 && !unlocked(LEVELS[task]) ? "locked" : "";
            if (!hint.equals(key)) {
                hint = key;
                setTooltip(key.isEmpty() ? null : Tooltip.create(key.equals("locked") ? label("requires",LEVELS[task]) : label(key)));
            }
        }
        @Override public void renderWidget(GuiGraphics g, int mx, int my, float dt) {
            int x=getX(), y=getY(), w=getWidth(), h=getHeight();
            boolean hover=active && isHoveredOrFocused(), on=selected.getAsBoolean();
            if (task >= 0) {
                if (hover) g.fill(x+1,y+1,x+w-1,y+h-1,0x60ffd06b);
                icon(g, task, x+3,y+2);
                text(g,font,getMessage().getString(),x+23,y+6,65,active ? INK : 0x99775b,false);
                if (active) g.blit(ICONS,x+w-28,y+4,on?24:0,18,23,13,256,64);
                else {
                    icon(g,10,x+w-30,y+2);
                    text(g,font,""+LEVELS[task],x+w-14,y+6,10,RED,true);
                }
            } else {
                key(g,x,y,w,h,on,hover);
                if (task == -3) icon(g,11,x+6,y+2);
                int inset=task == -3 ? 20 : 0;
                text(g,font,getMessage().getString(),x+inset+3,y+(h-9)/2,w-inset-6,
                        !active ? 0x97785f : on ? LIGHT : INK,true);
            }
        }
    }
    private void control(int x,int y,int w,int h,Supplier<Component> title,BooleanSupplier enabled,
                         BooleanSupplier selected,int task,Runnable press) {
        Key key = new Key(x,y,w,h,title,enabled,selected,task,press);
        key.refresh();
        keys.add(addRenderableWidget(key));
    }
    @Override protected void init() {
        super.init();
        keys.clear();
        control(178,10,64,18,()->label(menu.isAutoEnabled()?"running":"paused"),()->true,menu::isAutoEnabled,-1,
                ()->send(new ScheduleBoardUpdatePacket(menu.getBlockPos(),TYPE_AUTO_ENABLED,!menu.isAutoEnabled())));
        control(245,10,16,18,()->Component.literal("×"),()->true,()->false,-1,this::onClose);
        for(int i=0;i<4;i++){
            int day=i;
            control(76+46*i,35,44,20,()->label("schedule."+day),()->true,()->menu.getWorkSchedule()==day,-1,
                    ()->send(new ScheduleBoardUpdatePacket(menu.getBlockPos(),TYPE_WORK_SCHEDULE,day)));
        }
        control(76,62,183,19,()->label("policy."+mode()),()->true,()->true,-2,()->
                send(new ScheduleBoardUpdatePacket(menu.getBlockPos(),TYPE_DISPATCH,(mode()+1)%(Dispatch.hasReviews()?5:3))));
        for(int i=0;i<TASK.length;i++){
            int t=i;
            control(14+t%2*124,88+t/2*23,119,20,()->label("name."+TASK[t]),()->unlocked(LEVELS[t]),states[t],t,
                    ()->send(new ScheduleBoardUpdatePacket(menu.getBlockPos(),TYPES[t],!states[t].getAsBoolean())));
        }
        for(int delta : new int[]{-1,1}){
            control(delta<0?89:137,185,19,19,()->Component.literal(delta<0?"-":"+"),
                ()->delta<0?menu.getMinPlatesToWash()>1:menu.getMinPlatesToWash()<10,()->false,-1,
                ()->send(new ScheduleBoardUpdatePacket(menu.getBlockPos(),TYPE_MIN_PLATES,menu.getMinPlatesToWash()+delta)));
        }
        control(164,185,94,19,()->label("recipes"),()->true,()->true,-3,()->{
            RecipeManageMenu.setPendingBlockPos(menu.getBlockPos());
            net.neoforged.neoforge.network.PacketDistributor.sendToServer(new OpenRecipeMenuPacket(menu.getBlockPos()));
        });
    }
    @Override public void containerTick() {
        super.containerTick();
        for(Key k : keys) k.refresh();
    }
    @Override public void render(GuiGraphics g,int mx,int my,float dt) {

        super.render(g,mx,my,dt);
        renderTooltip(g,mx,my);
    }
    @Override protected void renderBg(GuiGraphics g,float dt,int mx,int my) {
        int x=leftPos,y=topPos;
        g.blit(BG,x,y,0,0,272,218,272,218);
        text(g,font,Component.translatable("block.maid_restaurant_business.schedule_board").getString(),x+37,y+15,88,LIGHT,false);
        text(g,font,"Lv. "+menu.getRestaurantLevel(),x+128,y+15,45,0xffd584,true);
        text(g,font,label("hours").getString(),x+16,y+41,57,INK,false);
        text(g,font,label("dispatch").getString(),x+16,y+67,57,INK,false);
        text(g,font,label("plates").getString(),x+19,y+190,68,INK,false);
        text(g,font,""+menu.getMinPlatesToWash(),x+109,y+190,27,RED,true);
    }
    @Override protected void renderLabels(GuiGraphics g,int mx,int my) {}
}
