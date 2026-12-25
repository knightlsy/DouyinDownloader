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

    /** 执行流水保留条数。一次一轮，一天最多几十轮，200 条足够回看几天。 */
    private static final int MAX_RESULT_LINES = 200;

    /** 单条快照上限。几十个会话约 5KB，128KB 是防御性上限。 */
    private static final int MAX_SNAPSHOT_BYTES = 128 * 1024;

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
        // 空快照绝不覆盖上一份好快照：冷启动读不到会话时发来的空数组
        // 会把用户列表清空，看起来像「火花全没了」
        String trimmed = json.trim();
        if (trimmed.isEmpty() || "[]".equals(trimmed)) {
            Log.i(TAG, "空快照，拒绝覆盖已有快照");
            return false;
        }
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_SNAPSHOT_BYTES) {
            Log.i(TAG, "快照过大，拒绝写入（保留上一份好快照）");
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
        // 先写临时文件再原子改名：读的一方永远不会读到写了一半的 JSON。
        // 改名前把当前好快照轮转成 .bak，新快照万一是坏数据还有一份可回退。
        File target = snapshotFile(context);
        File bak = new File(dir(context), SNAPSHOT_FILE + ".bak");
        boolean rotated = false;
        if (target.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            bak.delete();
            rotated = target.renameTo(bak);
            if (!rotated) {
                Log.w(TAG, "旧快照轮转 .bak 失败，继续覆盖");
            }
        }
        if (!tmp.renameTo(target)) {
            Log.w(TAG, "快照改名失败");
            // 写失败把 .bak 改回正式文件（审查条目 20）：以前轮转完改名失败，
            // 正式文件没了、列表直接变空，明明有 .bak 却不用。
            if (rotated && !target.isFile() && bak.isFile()) {
                if (!bak.renameTo(target)) {
                    Log.w(TAG, ".bak 恢复失败，读取时将回退 .bak");
                }
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
        return true;
    }

    /**
     * 读快照。没有时返回空字符串。
     *
     * 正式文件缺失/为空/解析不出 JSON 数组时回退 .bak（审查条目 20）：
     * 写入中途失败或文件损坏时，用户看到的是上一份好快照而不是空列表。
     */
    public static String readSnapshot(Context context) {
        String main = readSnapshotFile(snapshotFile(context));
        if (isUsableSnapshot(main)) {
            return main;
        }
        String bak = readSnapshotFile(new File(dir(context), SNAPSHOT_FILE + ".bak"));
        if (isUsableSnapshot(bak)) {
            Log.w(TAG, "正式快照不可用，回退 .bak");
            return bak;
        }
        return main == null ? "" : main;
    }

    private static String readSnapshotFile(File f) {
        if (!f.isFile()) {
            return null;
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
            Log.w(TAG, "快照读取失败: " + f.getName(), t);
            return null;
        }
    }

    /** 快照内容是否可用：非空且能解析成 JSON 数组。 */
    private static boolean isUsableSnapshot(String json) {
        if (json == null || json.trim().isEmpty()) {
            return false;
        }
        try {
            new org.json.JSONArray(json);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 单条执行流水上限。detail 再大也只是明细，超限先剥 detail 再存。 */
    private static final int MAX_RESULT_BYTES = 64 * 1024;

    /**
     * 追加一条执行流水。最新在前，超过上限时裁掉尾部旧记录。
     */
    public static void appendResult(Context context, String json) {
        if (context == null || json == null || json.trim().isEmpty()) {
            return;
        }
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_RESULT_BYTES) {
            // 防伪造/异常大包把流水文件撑爆：剥掉 detail 只留摘要，
            // 剥完还超限就整条拒绝
            try {
                org.json.JSONObject object = new org.json.JSONObject(json);
                object.remove("detail");
                json = object.toString();
            } catch (Throwable ignored) {
            }
            if (json.getBytes(StandardCharsets.UTF_8).length > MAX_RESULT_BYTES) {
                Log.i(TAG, "执行流水单条过大，拒绝写入");
                return;
            }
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
}
