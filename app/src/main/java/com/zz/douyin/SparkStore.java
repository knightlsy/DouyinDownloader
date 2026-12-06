package com.zz.douyin;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 续火花数据的落盘层（App 侧）。
 *
 * ## 两类数据，两种写法
 *
 * - **快照**（{@code spark/snapshot.json}）：覆盖写。它代表「此刻抖音里的真实状态」，
 *   只保留最新一份，旧的没有任何价值。
 * - **执行流水**（{@code spark/results.jsonl}）：追加写，最新的在前。
 *   用户想知道「昨天到底给谁发了」，这个要留着。
 *
 * ## 为什么和下载历史分开目录
 *
 * 下载历史是长期资产（几千条），续火花的快照是随时被覆盖的易变状态。
 * 混在一起会让 {@link SharedHistoryStore} 的裁剪逻辑误伤。
 */
public final class SparkStore {

    private static final String TAG = "DouyinSpark";

    private static final String DIR = "spark";
    private static final String SNAPSHOT_FILE = "snapshot.json";
    private static final String RESULTS_FILE = "results.jsonl";
    /** 模块装载诊断（多行文本）。hook 侧远程偏好只读，只能靠广播送回来。 */
    private static final String BOOT_FILE = "hook_boot.txt";
    /** 续火花读取诊断（JSON）。 */
    private static final String DIAG_FILE = "diag.json";

    /** 执行流水保留条数。一次一轮，一天最多几十轮，200 条足够回看几天。 */
    private static final int MAX_RESULT_LINES = 200;

    /** 单条快照上限。几十个会话约 5KB，128KB 是防御性上限。 */
    private static final int MAX_SNAPSHOT_BYTES = 128 * 1024;

    /** 单段诊断上限。诊断是纯文本，正常几 KB。 */
    private static final int MAX_DIAG_BYTES = 64 * 1024;

    private SparkStore() {
    }

    private static File dir(Context context) {
        File d = new File(context.getFilesDir(), DIR);
        if (!d.isDirectory() && !d.mkdirs()) {
            Log.w(TAG, "无法创建续火花目录: " + d);
        }
        return d;
    }

    private static File snapshotFile(Context context) {
        return new File(dir(context), SNAPSHOT_FILE);
    }

    private static File resultsFile(Context context) {
        return new File(dir(context), RESULTS_FILE);
    }

    /**
     * 写入快照（覆盖）。
     *
     * @return 是否写入成功
     */
    public static boolean writeSnapshot(Context context, String json) {
        if (context == null || json == null) {
            return false;
        }
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_SNAPSHOT_BYTES) {
            Log.w(TAG, "快照过大，拒绝写入");
            return false;
        }
        File tmp = new File(dir(context), SNAPSHOT_FILE + ".tmp");
        try (OutputStreamWriter w = new OutputStreamWriter(
                new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            w.write(json);
            w.flush();
        } catch (Throwable t) {
            Log.w(TAG, "快照写入失败", t);
            return false;
        }
        // 先写临时文件再原子改名：读的一方永远不会读到写了一半的 JSON
        File target = snapshotFile(context);
        if (!tmp.renameTo(target)) {
            Log.w(TAG, "快照改名失败");
            return false;
        }
        return true;
    }

    /** 读快照。没有时返回空字符串。 */
    public static String readSnapshot(Context context) {
        File f = snapshotFile(context);
        if (!f.isFile()) {
            return "";
        }
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line);
            }
            return sb.toString();
        } catch (Throwable t) {
            Log.w(TAG, "快照读取失败", t);
            return "";
        }
    }

    /**
     * 追加一条执行流水。最新在前，超过上限时裁掉尾部旧记录。
     */
    public static void appendResult(Context context, String json) {
        if (context == null || json == null || json.trim().isEmpty()) {
            return;
        }
        List<String> kept = new ArrayList<>();
        kept.add(json);
        File f = resultsFile(context);
        if (f.isFile()) {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.trim().isEmpty()) {
                        continue;
                    }
                    if (kept.size() >= MAX_RESULT_LINES) {
                        break;
                    }
                    kept.add(line);
                }
            } catch (Throwable t) {
                Log.w(TAG, "执行流水读取失败", t);
            }
        }
        File tmp = new File(dir(context), RESULTS_FILE + ".tmp");
        try (OutputStreamWriter w = new OutputStreamWriter(
                new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            for (String line : kept) {
                w.write(line);
                w.write("\n");
            }
            w.flush();
        } catch (Throwable t) {
            Log.w(TAG, "执行流水写入失败", t);
            return;
        }
        if (!tmp.renameTo(f)) {
            Log.w(TAG, "执行流水改名失败");
        }
    }

    /** 读执行流水（最新在前）。 */
    public static List<String> readResults(Context context, int limit) {
        List<String> out = new ArrayList<>();
        File f = resultsFile(context);
        if (!f.isFile()) {
            return out;
        }
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.trim().isEmpty()) {
                    continue;
                }
                out.add(line);
                if (out.size() >= limit) {
                    break;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "执行流水读取失败", t);
        }
        return out;
    }

    /** 清空执行流水（保留快照）。 */
    public static void clearResults(Context context) {
        File f = resultsFile(context);
        if (f.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    /**
     * 写诊断。
     *
     * 两段独立：传 null 的那一段**不写**，保留盘上已有的内容。
     * 模块装载诊断和续火花读取诊断来自两条不同的广播路径，
     * 任何一方都不该把另一方刚写的内容清掉。
     *
     * @param boot 模块装载诊断（多行文本），null 表示不更新
     * @param json 续火花读取诊断（JSON），null 表示不更新
     * @return 两段都成功（或被跳过）时返回 true
     */
    public static boolean writeDiag(Context context, String boot, String json) {
        if (context == null) {
            return false;
        }
        boolean ok = true;
        if (boot != null) {
            ok &= writeText(new File(dir(context), BOOT_FILE), boot);
        }
        if (json != null) {
            ok &= writeText(new File(dir(context), DIAG_FILE), json);
        }
        return ok;
    }

    /** 读模块装载诊断。没有时返回空字符串。 */
    public static String readBoot(Context context) {
        if (context == null) {
            return "";
        }
        return readText(new File(dir(context), BOOT_FILE));
    }

    /** 读续火花读取诊断。没有时返回空字符串。 */
    public static String readDiag(Context context) {
        if (context == null) {
            return "";
        }
        return readText(new File(dir(context), DIAG_FILE));
    }

    /** 覆盖写一段文本：先写临时文件再原子改名，读的一方不会读到写了一半的内容。 */
    private static boolean writeText(File target, String text) {
        if (text == null) {
            return false;
        }
        if (text.getBytes(StandardCharsets.UTF_8).length > MAX_DIAG_BYTES) {
            Log.w(TAG, "诊断过大，拒绝写入: " + target.getName());
            return false;
        }
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (OutputStreamWriter w = new OutputStreamWriter(
                new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            w.write(text);
            w.flush();
        } catch (Throwable t) {
            Log.w(TAG, "诊断写入失败: " + target.getName(), t);
            return false;
        }
        if (!tmp.renameTo(target)) {
            Log.w(TAG, "诊断改名失败: " + target.getName());
            return false;
        }
        return true;
    }

    /** 读一段文本。没有时返回空字符串。 */
    private static String readText(File f) {
        if (!f.isFile()) {
            return "";
        }
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new FileInputStream(f), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line).append('\n');
            }
            return sb.toString();
        } catch (Throwable t) {
            Log.w(TAG, "诊断读取失败: " + f.getName(), t);
            return "";
        }
    }
}
