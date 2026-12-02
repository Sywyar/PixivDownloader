package top.sywyar.pixivdownload.ai.probe;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import top.sywyar.pixivdownload.ai.probe.ImageProbeRequest.Swatch;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("图片输入测试的探测请求")
class ImageProbeRequestTest {

    private final ImageProbeRequest probe = new ImageProbeRequest(Swatch.RED, Swatch.BLUE);

    @Test
    @DisplayName("测试图左右两半分别是对应颜色")
    void drawsBothHalves() throws Exception {
        var image = ImageIO.read(new ByteArrayInputStream(probe.png()));
        int left = image.getRGB(10, 10);
        int right = image.getRGB(image.getWidth() - 10, image.getHeight() - 10);
        assertThat((left >> 16) & 0xFF).isGreaterThan(200);
        assertThat(left & 0xFF).isLessThan(60);
        assertThat(right & 0xFF).isGreaterThan(200);
        assertThat((right >> 16) & 0xFF).isLessThan(60);
    }

    @Test
    @DisplayName("随机题目左右颜色不同，且能产生多种组合")
    void randomizesColors() {
        var random = new Random(7);
        Set<ImageProbeRequest> probes = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            ImageProbeRequest next = ImageProbeRequest.random(random);
            assertThat(next.left()).isNotEqualTo(next.right());
            probes.add(next);
        }
        assertThat(probes).hasSize(Swatch.values().length * (Swatch.values().length - 1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"red, blue", "Red,Blue.", "The left half is RED and the right half is Blue.",
            "red\nblue", "red, blue (red on the left)", "Left: red, right: blue.",
            "The right half is blue and the left half is red."})
    @DisplayName("两词按左右给出，或用英文明确给出两侧颜色，均可通过")
    void acceptsCorrectAnswers(String reply) {
        assertThat(probe.recognized(reply)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"blue, red", "red", "red, green", "red, blue, green, yellow", "I cannot see images.",
            "reddish, blueish", "", "The right half is red and the left half is blue.",
            "The left half is blue and the right half is red.", "red, blue (red on the right)",
            "Left: red, left: blue", "The left half is not red and the right half is blue."})
    @DisplayName("顺序错误、缺色、猜测全部颜色或看不到图片均不通过")
    void rejectsOtherAnswers(String reply) {
        assertThat(probe.recognized(reply)).isFalse();
        assertThat(probe.recognized(null)).isFalse();
    }
}
