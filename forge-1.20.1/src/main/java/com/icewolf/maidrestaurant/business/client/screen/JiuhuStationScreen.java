package com.icewolf.maidrestaurant.business.client.screen;

import com.icewolf.maidrestaurant.business.config.TakeoutConfig;
import com.icewolf.maidrestaurant.business.menu.JiuhuStationMenu;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Inventory;
import static com.icewolf.maidrestaurant.business.client.screen.BusinessArt.*;

public class JiuhuStationScreen extends AbstractContainerScreen<JiuhuStationMenu> {
    private static final ResourceLocation BG = gui("jiuhu_station_gui");

    public JiuhuStationScreen(JiuhuStationMenu menu, Inventory inventory, Component title) {
        super(menu, inventory, title);
        imageWidth = 272;
        imageHeight = 218;
    }

    private static String label(String key, Object... args) {
        return Component.translatable("screen.business.jiuhu."+key,args).getString();
    }
    @Override protected void init() {
        super.init();
        addRenderableWidget(new net.minecraft.client.gui.components.Button(leftPos+242,topPos+10,17,18,
                Component.literal("×"), b -> onClose(), message -> message.get()) {
            @Override public void renderWidget(GuiGraphics g,int mx,int my,float dt) {
                key(g,getX(),getY(),17,18,false,isHoveredOrFocused());
                text(g,font,"×",getX(),getY()+4,17,INK,true);
            }
        });
    }
    @Override public void render(GuiGraphics g,int mx,int my,float dt) {
        renderBackground(g);
        super.render(g,mx,my,dt);
        renderTooltip(g,mx,my);
    }
    @Override protected void renderBg(GuiGraphics g,float dt,int mx,int my) {
        int x=leftPos, y=topPos, count=0, level=menu.getUpgradeLevel();
        g.blit(BG,x,y,0,0,272,218,272,218);
        text(g,font,Component.translatable("block.maid_restaurant_business.jiuhu_station").getString(),x+37,y+15,94,LIGHT,false);
        text(g,font,"Lv. "+level,x+132,y+15,34,0xffd584,true);
        text(g,font,label("parcel"),x+15,y+39,39,INK,true);
        text(g,font,label("progress"),x+55,y+39,86,INK,true);
        text(g,font,label("left"),x+150,y+39,45,INK,true);
        text(g,font,label("net"),x+198,y+39,57,INK,true);
        for(int i=0;i<5;i++){
            int top=y+52+i*25;
            text(g,font,""+(i+1),x+15,top+8,12,0x935433,true);
            if(menu.getSlot(i).getItem().isEmpty()){
                text(g,font,label("idle"),x+150,top+8,45,0x997550,true);
                text(g,font,"-",x+198,top+8,57,0x997550,true);
                continue;
            }
            count++;
            int rem=Math.max(0,menu.getRemainingSeconds(i)),total=Math.max(1,menu.getTotalSeconds(i));
            int width=Math.max(0,Math.min(84,Math.round(84f*(1f-(float)rem/total))));
            if(width>0){
                g.fill(x+57,top+10,x+57+width,top+14,0xff40927b);
                g.fill(x+57,top+10,x+57+width,top+11,0xff98dd9c);
                g.fill(x+56+width,top+10,x+57+width,top+14,0xffffd278);
            }
            text(g,font,rem/60+":"+(rem%60<10?"0":"")+rem%60,x+151,top+8,43,TEAL,true);
            text(g,font,"+"+menu.getActualProfit(i),x+198,top+8,57,RED,true);
        }
        text(g,font,label("busy",count),x+169,y+15,70,LIGHT,true);
        int speed=TakeoutConfig.baseDeliverySpeed+level*TakeoutConfig.speedPerLevel;
        long fee=Math.round(100*Math.max(TakeoutConfig.minFee,TakeoutConfig.baseFee-level*TakeoutConfig.feePerLevel));
        text(g,font,label("speed",speed),x+19,y+187,111,LIGHT,true);
        text(g,font,label("fee",fee+"%"),x+141,y+187,110,LIGHT,true);
    }
    @Override protected void renderLabels(GuiGraphics g,int mx,int my) {}
}
