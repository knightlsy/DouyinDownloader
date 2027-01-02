package com.zz.douyin;

import java.util.List;

/**
 * 适配诊断的纯逻辑：锚点分级、版本档、脱敏。不依赖 Android，便于单测。
 *
 * <p>锚点状态只有三种可判定结果：唯一命中才允许挂钩；未找到与不唯一
 * 都 fail-closed（不挂、只上报），避免误 hook 到同形态的无关方法。
 * 版本档分实测档（档案内核对过）与兼容档（未核对、走兜底注入），
 * 设置页与日志必须用同一套说法，用户报障时一眼能分清。
 */
public final class DiagLogic {

    public enum Anchor {
        UNIQUE("锚点唯一"),
        NOT_FOUND("锚点未找到"),
        AMBIGUOUS("锚点不唯一"),
        NOT_PROBED("锚点未探测");

        public final String label;

        Anchor(String label) {
            this.label = label;
        }
    }

    public enum Tier {
        VERIFIED("实测档"),
        COMPAT("兼容档"),
        UNKNOWN("未知档");

        public final String label;

        Tier(String label) {
            this.label = label;
        }
    }

    private DiagLogic() {
    }

    /** 按候选个数分级：0 未找到、1 唯一、&gt;1 不唯一。负数按未探测。 */
    public static Anchor classifyAnchor(int candidateCount) {
        if (candidateCount < 0) {
            return Anchor.NOT_PROBED;
        }
        if (candidateCount == 0) {
            return Anchor.NOT_FOUND;
        }
        return candidateCount == 1 ? Anchor.UNIQUE : Anchor.AMBIGUOUS;
    }

    public static Anchor anchorOf(String name) {
        if (name != null) {
            for (Anchor anchor : Anchor.values()) {
                if (anchor.name().equals(name)) {
                    return anchor;
                }
            }
        }
        return Anchor.NOT_PROBED;
    }

    /** 档案命中=实测档；已知版本未命中=兼容档；版本读不到=未知档。 */
    public static Tier tierFor(long hostCode, boolean profileMatched) {
        if (hostCode <= 0) {
            return Tier.UNKNOWN;
        }
        return profileMatched ? Tier.VERIFIED : Tier.COMPAT;
    }

    public static Tier tierOf(String name) {
        if (name != null) {
            for (Tier tier : Tier.values()) {
                if (tier.name().equals(name)) {
                    return tier;
                }
            }
        }
        return Tier.UNKNOWN;
    }

    /** 版本档的人话解释，设置页/日志共用。 */
    public static String tierExplain(Tier tier) {
        switch (tier) {
            case VERIFIED:
                return "实测档（已核对档案）";
            case COMPAT:
                return "兼容档（未实测，兜底注入，可能不稳定）";
            default:
                return "未知档（抖音版本未读到）";
        }
    }

    /**
     * 脱敏：去掉链接、长数字串（会话/用户 ID）、长十六进制串与
     * key=value 形式的凭据值。诊断导出只保留版本、档位、功能与锚点状态。
     */
    public static String redact(String text) {
        if (text == null) {
            return "";
        }
        String out = text;
        out = out.replaceAll("https?://\\S+", "[链接已脱敏]");
        out = out.replaceAll("(?i)(token|key|secret|password|cookie|authorization)\\s*[:=]\\s*\\S+",
                "$1=[已脱敏]");
        out = out.replaceAll("\\b[0-9a-fA-F]{24,}\\b", "[长串已脱敏]");
        out = out.replaceAll("\\d{8,}", "[数字已脱敏]");
        return out;
    }

    /** 组装脱敏诊断文本（纯函数，调用方喂已落盘的健康数据）。 */
    public static String buildExport(String host, String module, Tier tier,
                                     String when, List<String> entryLines) {
        StringBuilder sb = new StringBuilder();
        sb.append("适配诊断（脱敏）\n");
        sb.append("抖音版本：").append(redact(host == null || host.isEmpty() ? "未知" : host)).append('\n');
        sb.append("模块版本：").append(redact(module == null || module.isEmpty() ? "未知" : module)).append('\n');
        sb.append("版本档：").append(tierExplain(tier == null ? Tier.UNKNOWN : tier)).append('\n');
        sb.append("检测时间：").append(when == null || when.isEmpty() ? "未知" : when).append('\n');
        sb.append("功能装载回执：\n");
        if (entryLines == null || entryLines.isEmpty()) {
            sb.append("暂无数据（打开一次抖音后生成）\n");
        } else {
            for (String line : entryLines) {
                sb.append(redact(line)).append('\n');
            }
        }
        sb.append("说明：本诊断不含账号、昵称、会话与链接信息。");
        return sb.toString();
    }
}
