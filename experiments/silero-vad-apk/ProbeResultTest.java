package org.llmasr.vadexperiment;

/** Host-only checks of the exact text rendered by the Activity; no Android or native calls. */
public final class ProbeResultTest {
    private static void expect(String label, String expected, String actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError(label + ": expected <" + expected + "> but got <" + actual + ">");
        }
    }

    public static void main(String[] args) {
        String elapsed = "\n本次总耗时：12 ms（非基准）";
        String bothErrors = "静音：无判定（错误）\n固定三角波：无判定（错误）";
        expect("both verdicts", "静音：未检出\n固定三角波：检出" + elapsed,
                ProbeResult.bothRan(0, 1, 12));
        expect("no expected-result override", "静音：检出\n固定三角波：未检出" + elapsed,
                ProbeResult.bothRan(1, 0, 12));
        for (int invalid : new int[] {-1, 2, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            if (ProbeResult.isDecision(invalid)) throw new AssertionError("accepted invalid native code: " + invalid);
            expect("invalid second code " + invalid, "静音：未检出\n固定三角波：无判定（错误）" + elapsed,
                    ProbeResult.bothRan(0, invalid, 12));
        }
        if (!ProbeResult.isDecision(0) || !ProbeResult.isDecision(1)) throw new AssertionError("rejected valid native code");
        expect("short circuit", bothErrors + "\n静音用例调用失败，固定三角波未运行。" + elapsed,
                ProbeResult.silenceFailed(12));
        expect("start error", bothErrors + "\n未能启动探针。", ProbeResult.START_ERROR);
        expect("model error", bothErrors + "\n固定模型校验或私有文件操作失败。", ProbeResult.MODEL_ERROR);
        expect("load error", bothErrors + "\n实验原生库加载或链接失败。", ProbeResult.LOAD_ERROR);
        expect("run error", bothErrors + "\n探针运行失败。", ProbeResult.RUN_ERROR);
        expect("scope", "独立离线实验，年龄不限。仅运行内置合成样本，不录音、不联网。\n"
                + "每例 1537 个采样（16 kHz、单声道、16 位 PCM）。\n"
                + "诊断阈值 0.5，不是产品默认；本实验不验证真实语音。", ProbeResult.SCOPE);
        System.out.println("PASS fixed synthetic verdict text, invalid codes, error stages and scope");
    }
}
