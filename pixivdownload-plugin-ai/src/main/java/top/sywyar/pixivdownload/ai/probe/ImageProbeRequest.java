package top.sywyar.pixivdownload.ai.probe;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.random.RandomGenerator;
import java.util.regex.Pattern;

/**
 * 图片输入测试的探测请求：左右各一种随机颜色的小图与固定英文提示词。
 * 只收到回复不能证明模型看到了图片，因此按答案核对；颜色随机，避免固定猜测恰好通过。
 *
 * @param left  左半边颜色
 * @param right 右半边颜色，与左半边不同
 */
public record ImageProbeRequest(Swatch left, Swatch right) {

    public static final String CALL_TYPE = "probe.image";

    public enum Swatch {
        RED(0xDC1414), GREEN(0x14A01E), BLUE(0x1E3CDC), YELLOW(0xF0DC14);

        private final int rgb;

        Swatch(int rgb) {
            this.rgb = rgb;
        }

        private String word() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private static final int WIDTH = 256;
    private static final int HEIGHT = 128;
    private static final String COLOR = "(red|green|blue|yellow)";
    private static final String SIDE = "(left|right)";
    private static final String SIDE_COLOR = "(?:the\\s+)?" + SIDE
            + "(?:\\s+half|\\s+side)?(?:\\s+is\\s+|\\s*:\\s*)" + COLOR;
    private static final Pattern PAIR = Pattern.compile(COLOR + "(?:\\s*,\\s*|\\s+)" + COLOR
            + "(?:\\s*\\(" + COLOR + "\\s+on\\s+the\\s+" + SIDE + "\\))?\\.?");
    private static final Pattern DIRECTIONAL_PAIR = Pattern.compile(
            SIDE_COLOR + "(?:\\s*[,;.]\\s*|\\s+and\\s+)" + SIDE_COLOR + "\\.?");

    public static ImageProbeRequest random(RandomGenerator random) {
        List<Swatch> swatches = new ArrayList<>(Arrays.asList(Swatch.values()));
        Swatch left = swatches.remove(random.nextInt(swatches.size()));
        return new ImageProbeRequest(left, swatches.get(random.nextInt(swatches.size())));
    }

    public String prompt() {
        return "The image is split into a left half and a right half, each filled with one solid color. "
                + "Reply with only two English words separated by a comma: the left color, then the right color.";
    }

    public byte[] png() {
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(new Color(left.rgb));
            graphics.fillRect(0, 0, WIDTH / 2, HEIGHT);
            graphics.setColor(new Color(right.rgb));
            graphics.fillRect(WIDTH / 2, 0, WIDTH / 2, HEIGHT);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try {
            if (!ImageIO.write(image, "png", output)) {
                throw new IllegalStateException("PNG writer is unavailable");
            }
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
        return output.toByteArray();
    }

    /** 接受按左右顺序给出的两种颜色，也接受明确指明两侧颜色的英文回答。 */
    public boolean recognized(String reply) {
        if (reply == null) {
            return false;
        }
        String answer = reply.strip().toLowerCase(Locale.ROOT);
        var pair = PAIR.matcher(answer);
        if (pair.matches()) {
            return left.word().equals(pair.group(1)) && right.word().equals(pair.group(2))
                    && (pair.group(3) == null || colorAt(pair.group(4)).equals(pair.group(3)));
        }
        var directional = DIRECTIONAL_PAIR.matcher(answer);
        return directional.matches() && !directional.group(1).equals(directional.group(3))
                && colorAt(directional.group(1)).equals(directional.group(2))
                && colorAt(directional.group(3)).equals(directional.group(4));
    }

    private String colorAt(String side) {
        return ("left".equals(side) ? left : right).word();
    }
}
