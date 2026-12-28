package vn.haido.mo;

/**
 * Làm êm tốc độ quay trở (ROT, °/phút) lấy từ con quay của điện thoại.
 *
 * Nhiễu 0,05 °/giây của con quay đã thành 3 °/phút, nên máy để yên vẫn thấy số nhảy. Ba lớp xử lý:
 * (1) học độ trôi của con quay khi máy thật sự đứng yên, (2) lọc chậm, tự nhanh lên khi tàu quay thật,
 * (3) chỉ đổi con số trên màn hình khi thay đổi đủ lớn.
 */
final class RotFilter {
    static final double ZERO_IN = 3, ZERO_OUT = 4, STEP = 1.2;        // °/phút
    private static final double BIAS_MAX = 12, STILL_STD = 15, STILL_TURN = 0.7, TURNED = 1.2;
    private static final int HIST = 15;

    private boolean have;
    private double slow, fast, mean, var, bias, shown, calm, learnt = HIST;
    private final double[] hdg = new double[HIST], past = new double[HIST]; private int hn; private double ht;
    private double sinceShow;

    /** @param r tốc độ quay đo được (°/phút) @param shake biến động con quay trên cả ba trục (°/phút) @param heading hướng la bàn, NaN nếu không có @param dt giây */
    void add(double r, double shake, double heading, double dt) {
        dt = Math.max(0.001, Math.min(0.5, dt));
        if (!have) { have = true; slow = fast = 0; mean = r; }
        double k = 1 - Math.exp(-dt / 2);
        mean += (r - mean) * k; var += ((r - mean) * (r - mean) + shake * shake - var) * k;

        // hướng la bàn 15 giây gần nhất: tàu quay chậm đều thì hướng đổi, máy để yên thì không
        ht += dt;
        if (ht >= 1) { ht = 0; past[hn % HIST] = bias; hdg[hn++ % HIST] = heading; }
        double turned = Double.NaN;
        if (hn >= HIST && !Double.isNaN(heading)) turned = Math.abs(((heading - hdg[hn % HIST]) % 360 + 540) % 360 - 180);
        calm = turned < STILL_TURN && Math.sqrt(var) < STILL_STD && Math.abs(mean) < BIAS_MAX ? calm + dt : 0;
        learnt += dt;
        if (learnt < HIST && (turned > TURNED || Math.abs(mean) >= BIAS_MAX)) {      // hóa ra tàu đang quay: bỏ phần vừa học nhầm trong 15 giây qua
            bias = past[hn % HIST]; java.util.Arrays.fill(past, bias); learnt = HIST;
        }
        if (calm > 2) { learnt = 0; bias += (Math.max(-BIAS_MAX, Math.min(BIAS_MAX, mean)) - bias) * (1 - Math.exp(-dt / (calm < 20 ? 4 : 30))); }     // học nhanh lúc đầu, sau đó chỉ bám rất chậm

        double v = r - bias;
        fast += (v - fast) * (1 - Math.exp(-dt / 1.2));
        double gap = Math.abs(fast - slow), tau = gap > 25 ? 0.6 : gap > 12 ? 1.2 : gap > 6 ? 2.5 : 5;
        slow += (fast - slow) * (1 - Math.exp(-dt / tau));

        sinceShow += dt;
        if (sinceShow < 0.5) return;
        double a = Math.abs(slow);
        if (a < (shown == 0 ? ZERO_OUT : ZERO_IN)) { shown = 0; sinceShow = 0; }
        else if (Math.abs(slow - shown) >= Math.max(STEP, a * 0.06)) { shown = Math.rint(slow); sinceShow = 0; }
    }
    double value() { return shown; }
    double bias() { return bias; }
    void reset() { have = false; slow = fast = mean = var = calm = shown = ht = sinceShow = 0; hn = 0; learnt = HIST; java.util.Arrays.fill(past, bias); }     // giữ lại bias đã học
}
