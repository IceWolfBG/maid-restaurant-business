import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

/**
 * 把 GUI 贴图按整数倍折半降采样（逐级 0.5 平均，质量接近面积平均），并重编码为 PNG。
 *
 * <p>这些贴图在游戏里都是「整张拉伸到面板矩形」用的，分辨率翻倍并不会让玩家多看到细节，
 * 只会让 jar 里多几百 KB 不可压缩的像素。用法：
 * {@code java PngDownscale in.png out.png <factor>}
 */
public final class PngDownscale {
    public static void main(String[] args) throws Exception {
        File in = new File(args[0]);
        File out = new File(args[1]);
        String mode = args.length > 2 ? args[2] : "2";
        BufferedImage src = ImageIO.read(in);
        if (src == null) {
            throw new IllegalStateException("not an image: " + in);
        }
        BufferedImage cur = toRgb(src);
        if (mode.startsWith("w=")) {
            // 目标宽度：先逐级折半降到 2 倍以内，再一次双线性缩到目标（避免一次大比例缩放糊掉）
            int targetW = Integer.parseInt(mode.substring(2));
            while (cur.getWidth() / 2 >= targetW) {
                cur = half(cur);
            }
            cur = scaleTo(cur, targetW);
        } else {
            int factor = Integer.parseInt(mode);
            for (int i = 0; i < factor; i++) {
                cur = half(cur);
            }
        }
        ImageIO.write(cur, "png", out);
        System.out.printf("%s %dx%d -> %s %dx%d  %,d -> %,d bytes%n",
                in.getName(), src.getWidth(), src.getHeight(),
                out.getName(), cur.getWidth(), cur.getHeight(),
                in.length(), out.length());
    }

    private static BufferedImage toRgb(BufferedImage src) {
        if (src.getType() == BufferedImage.TYPE_INT_RGB) {
            return src;
        }
        BufferedImage rgb = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(src, 0, 0, null);
        g.dispose();
        return rgb;
    }


    private static BufferedImage scaleTo(BufferedImage src, int targetW) {
        int targetH = Math.max(1, Math.round((float) src.getHeight() * targetW / src.getWidth()));
        BufferedImage dst = new BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.drawImage(src, 0, 0, targetW, targetH, null);
        g.dispose();
        return dst;
    }

    private static BufferedImage half(BufferedImage src) {
        int w = Math.max(1, src.getWidth() / 2);
        int h = Math.max(1, src.getHeight() / 2);
        BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.drawImage(src, 0, 0, w, h, null);
        g.dispose();
        return dst;
    }
}
