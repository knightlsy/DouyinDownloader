package com.zz.douyin;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.util.Log;

import com.knightlsy.douyin.data.LogStore;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * hook 日志的可靠送达通道：ContentProvider 直达入库。
 *
 * ## 为什么不用广播
 *
 * 此前 hook 日志走显式广播（HookLogReceiver）。事实是：用户真机下载后
 * 日志页一条下载/诊断记录都没有，而同通道的启动日志此前又能送达——
 * 广播在后台限制/进程状态下会静默丢弃且无回执，丢了哪一环无从判断。
 *
 * ContentResolver.insert 是同步 IPC：调用会拉起本应用进程，insert 返回
 * 非空 Uri 即证明已入库，抛异常/返回 null 即证明没送达，hook 侧据此
 * 退回广播兜底。送达与否第一次有了可验证的回执。
 *
 * ## 安全模型
 *
 * exported=true（hook 从抖音进程跨应用调用），不挂 signature permission
 * （抖音与本应用签名不同）。发送方校验用 Binder.getCallingUid 反查包名，
 * 只放行本应用与抖音包；伪造调用最多往本机日志灌垃圾，拿不到数据出去。
 */
public final class DiagLogProvider extends ContentProvider {

    private static final String TAG = "DiagLogProvider";

    /** 入库上限与 HookLogReceiver 一致。 */
    private static final int MAX_BATCH_CHARS = 256 * 1024;
    private static final int MAX_BATCH_ITEMS = 200;
    private static final int MAX_MSG_CHARS = 2_000;
    private static final int MAX_TAG_CHARS = 64;

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        Context context = getContext();
        if (context == null || values == null || !isTrustedCaller(context)) {
            return null;
        }
        String batch = values.getAsString(HookLog.EXTRA_BATCH);
        if (batch == null || batch.isEmpty() || batch.length() > MAX_BATCH_CHARS) {
            return null;
        }
        // Provider 可能在 Application.onCreate 之前被拉起，先确保 LogStore 就绪
        // （init 幂等，prefs 非空直接返回）。
        LogStore.INSTANCE.init(context);
        int ingested = ingest(batch);
        if (ingested <= 0) {
            return null;
        }
        return Uri.withAppendedPath(uri, String.valueOf(ingested));
    }

    private static int ingest(String batch) {
        JSONArray array;
        try {
            array = new JSONArray(batch);
        } catch (Throwable error) {
            Log.w(TAG, "hook 日志批次解析失败: " + error);
            return 0;
        }
        int count = Math.min(array.length(), MAX_BATCH_ITEMS);
        int ingested = 0;
        for (int i = 0; i < count; i++) {
            JSONObject object = array.optJSONObject(i);
            if (object == null) {
                continue;
            }
            String level = object.optString("l", "I");
            char levelChar = level.isEmpty() ? 'I' : level.charAt(0);
            String tag = clip(object.optString("t", "hook"), MAX_TAG_CHARS);
            String msg = clip(object.optString("m", ""), MAX_MSG_CHARS);
            if (tag.isEmpty()) {
                tag = "hook";
            }
            long at = object.optLong("at", 0L);
            if (at > 0L) {
                LogStore.logFromHook(at, levelChar, tag, msg);
            } else {
                LogStore.logFromHook(levelChar, tag, msg);
            }
            ingested++;
        }
        return ingested;
    }

    private boolean isTrustedCaller(Context context) {
        int uid = Binder.getCallingUid();
        if (uid == android.os.Process.myUid()) {
            return true;
        }
        try {
            String[] packages = context.getPackageManager().getPackagesForUid(uid);
            if (packages == null) {
                return false;
            }
            for (String pkg : packages) {
                if (context.getPackageName().equals(pkg)
                        || pkg.startsWith("com.ss.android.ugc.")) {
                    return true;
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "调用方校验失败: " + error);
        }
        return false;
    }

    private static String clip(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        return 0;
    }
}
