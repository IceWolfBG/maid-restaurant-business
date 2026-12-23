package cn.breezeth.ordertocook.api;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
public class PhysicalRestaurantCompatApi {
    public static BlockPos toWorldPosition(Level level, BlockPos pos) {
        if (pos.getX() < 16000000) return pos;
        return new BlockPos(100 - (pos.getZ()-21000000),64,-20+(pos.getX()-17000000));
    }
}
