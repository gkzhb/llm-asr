package org.llmasr.vadexperiment;

/** Display contract for the two fixed synthetic cases; not a product VAD decision. */
final class ProbeResult {
    static final String SCOPE = "独立离线实验，年龄不限。仅运行内置合成样本，不录音、不联网。\n"
            + "每例 1537 个采样（16 kHz、单声道、16 位 PCM）。\n"
            + "诊断阈值 0.5，不是产品默认；本实验不验证真实语音。";
    private static final String NO_DECISION = "无判定（错误）";
    private static final String BOTH_ERRORS = "静音：" + NO_DECISION + "\n固定三角波：" + NO_DECISION;
    static final String START_ERROR = BOTH_ERRORS + "\n未能启动探针。";
    static final String MODEL_ERROR = BOTH_ERRORS + "\n固定模型校验或私有文件操作失败。";
    static final String LOAD_ERROR = BOTH_ERRORS + "\n实验原生库加载或链接失败。";
    static final String RUN_ERROR = BOTH_ERRORS + "\n探针运行失败。";

    private ProbeResult() {}

    static boolean isDecision(int code) {
        return code == 0 || code == 1;
    }

    static String silenceFailed(long elapsedMs) {
        return BOTH_ERRORS + "\n静音用例调用失败，固定三角波未运行。" + duration(elapsedMs);
    }

    static String bothRan(int silence, int triangle, long elapsedMs) {
        return "静音：" + decision(silence) + "\n固定三角波：" + decision(triangle) + duration(elapsedMs);
    }

    private static String decision(int code) {
        if (code == 1) return "检出";
        if (code == 0) return "未检出";
        return NO_DECISION;
    }

    private static String duration(long elapsedMs) {
        return "\n本次总耗时：" + elapsedMs + " ms（非基准）";
    }
}
