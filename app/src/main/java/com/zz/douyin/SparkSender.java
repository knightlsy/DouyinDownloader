package com.zz.douyin;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 在抖音进程里发一条私信。
 *
 * ## 为什么这么绕
 *
 * 抖音没有「公开的发消息 API」，只能用它的 IM SDK，而这条链每一步都要过
 * 六层反射 + 若干私有字段直写：
 *
 * ```
 * 1. TextContent()                    → setText(文案)
 * 2. GsonUtil.INSTANCE.toJson(content) → JSON 字符串
 * 3. BeanCreateService.createMessageBuilder()
 *      .conversation(conv).msgType(7).content(json).build()
 * 4. 直写 message.contentObj / contentUpdateFrom
 * 5. message.getExt() 里补三个时间戳键
 * 6. IMessageUtils.sendMessage(msg, emptyMap, IRequestListener)
 * ```
 *
 * 第 4 步是必须的：`content(json)` 只把内容存成字符串，宿主真正读的是
 * `contentObj` 字段。少了它消息能发出去但内容为空（这是踩过的坑）。
 *
 * ## 为什么没有内部重试
 *
 * 单条发送只看一次结果。重试放在调度层（{@link SparkRunner}），因为重试要
 * 考虑间隔、连续失败熔断、以及「今天已经发过就别再发」的账本 —— 这些信息
 * 发送层没有。发送层只回答「这一次成功了没有」。
 *
 * ## 版本风险
 *
 * `sendMessage` 按「方法名 + 参数个数 == 3」匹配，**不校验参数类型**。
 * 如果哪天抖音出现同名的三参方法，这里会调到错的那个。真要发生，症状是
 * 报错而不是静默发错 —— 可以接受。
 */
public final class SparkSender {

    private static final String TAG = "DouyinSpark";

    private static final String CLS_TEXT_CONTENT =
            "com.ss.android.ugc.aweme.im.sdk.chat.model.TextContent";
    private static final String CLS_GSON_UTIL =
            "com.bytedance.ies.im.core.api.utils.GsonUtil";
    private static final String CLS_MESSAGE_UTILS =
            "com.bytedance.im.core.internal.utils.IMessageUtils";
    private static final String CLS_REQUEST_LISTENER =
            "com.bytedance.im.core.client.callback.IRequestListener";

    /** 抖音的文本消息类型。 */
    private static final int MSG_TYPE_TEXT = 7;

    /** 单条发送的最长等待。IM 正常情况下 1-2 秒回，等太久会把整轮拖死。 */
    private static final long DEFAULT_TIMEOUT_SEC = 15L;

    private SparkSender() {
    }

    /**
     * 发送结果。
     */
    /** 发送终态：明确失败可重试；已派出但无回调为 UNKNOWN，绝不自动重发。 */
    public enum Outcome {SENT, FAILED, UNKNOWN}

    public static final class Result {
        public final boolean ok;
        public final String error;
        public final Outcome outcome;

        private Result(boolean ok, String error, Outcome outcome) {
            this.ok = ok;
            this.error = error;
            this.outcome = outcome;
        }

        public static Result success() {
            return new Result(true, "", Outcome.SENT);
        }

        public static Result failure(String reason) {
            return new Result(false, reason, Outcome.FAILED);
        }

        public static Result unknown(String reason) {
            return new Result(false, reason, Outcome.UNKNOWN);
        }
    }

    /**
     * 给指定会话发一条纯文本。
     *
     * @param loader         宿主 ClassLoader
     * @param conversationId 会话 ID（快照里的 id）
     * @param text           文案，调用方已渲染好
     */
    public static Result sendText(ClassLoader loader, String conversationId, String text) {
        return sendText(loader, conversationId, text, DEFAULT_TIMEOUT_SEC);
    }

    public static Result sendText(ClassLoader loader, String conversationId, String text, long timeoutSec) {
        if (loader == null) {
            return fail("没有宿主 ClassLoader");
        }
        if (conversationId == null || conversationId.isEmpty()) {
            return fail("会话 ID 为空");
        }
        if (text == null || text.trim().isEmpty()) {
            return fail("文案为空");
        }

        Object conversation = findConversation(loader, conversationId);
        if (conversation == null) {
            return fail("会话不存在或未加载（会话列表里找不到 " + conversationId + "）");
        }
        HookLog.i(TAG, "发送开始 会话=" + conversationId + " 超时=" + timeoutSec + "秒");

        boolean dispatched = false;
        try {
            // ── 1. TextContent ──
            Class<?> contentClass = SparkReflect.findClass(CLS_TEXT_CONTENT, loader);
            if (contentClass == null) {
                return fail("TextContent 类找不到（" + CLS_TEXT_CONTENT + "）");
            }
            Object content = contentClass.getDeclaredConstructor().newInstance();
            Method setText = null;
            for (Method m : contentClass.getMethods()) {
                if ("setText".equals(m.getName()) && m.getParameterTypes().length == 1) {
                    setText = m;
                    break;
                }
            }
            if (setText == null) {
                return fail("TextContent.setText 找不到");
            }
            setText.invoke(content, text);

            // ── 2. 序列化 ──
            Class<?> gsonClass = SparkReflect.findClass(CLS_GSON_UTIL, loader);
            if (gsonClass == null) {
                return fail("GsonUtil 类找不到（" + CLS_GSON_UTIL + "）");
            }
            Object gson;
            try {
                java.lang.reflect.Field inst = gsonClass.getDeclaredField("INSTANCE");
                inst.setAccessible(true);
                gson = inst.get(null);
            } catch (Throwable t) {
                return fail("GsonUtil.INSTANCE 找不到: " + t);
            }
            Method toJson = null;
            for (Method m : gsonClass.getMethods()) {
                if ("toJson".equals(m.getName()) && m.getParameterTypes().length == 1) {
                    toJson = m;
                    break;
                }
            }
            if (toJson == null || gson == null) {
                return fail("GsonUtil.toJson 找不到");
            }
            Object contentJson;
            try {
                contentJson = toJson.invoke(gson, content);
            } catch (Throwable t) {
                return fail("内容序列化失败: " + t);
            }
            if (!(contentJson instanceof String)) {
                return fail("序列化结果不是字符串");
            }

            // ── 3. MessageBuilder ──
            Object builder = createMessageBuilder(loader);
            if (builder == null) {
                return fail("消息构造器拿不到（getBeanCreateService/createMessageBuilder）");
            }
            Method conversationM = null, msgTypeM = null, contentM = null, buildM = null;
            for (Method m : builder.getClass().getMethods()) {
                String n = m.getName();
                int c = m.getParameterTypes().length;
                if ("conversation".equals(n) && c == 1) {
                    conversationM = m;
                } else if ("msgType".equals(n) && c == 1) {
                    msgTypeM = m;
                } else if ("content".equals(n) && c == 1) {
                    contentM = m;
                } else if ("build".equals(n) && c == 0) {
                    buildM = m;
                }
            }
            if (conversationM == null || msgTypeM == null || contentM == null || buildM == null) {
                return fail("MessageBuilder 契约变了（conversation/msgType/content/build 有缺失）");
            }
            conversationM.invoke(builder, conversation);
            msgTypeM.invoke(builder, MSG_TYPE_TEXT);
            contentM.invoke(builder, contentJson);
            Object message = buildM.invoke(builder);
            if (message == null) {
                return fail("消息构造失败（build 返回 null）");
            }

            // ── 4. 直写私有字段（宿主真正读这里）──
            setField(message, "contentObj", content);
            setField(message, "contentUpdateFrom", "message_builder");

            // ── 5. ext 时间戳 ──
            Object extRaw = SparkReflect.call(message, "getExt");
            if (extRaw instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, String> ext = (Map<String, String>) extRaw;
                String now = String.valueOf(System.currentTimeMillis());
                ext.put("old_client_message_id", now);
                ext.put("im_client_send_msg_time", now);
                ext.put("a:ntp_ready", "0");
            } else {
                HookLog.w(TAG, "消息 getExt 不是 Map（" + (extRaw == null ? "null" : extRaw.getClass().getName())
                        + "），三个时间戳键没补上");
            }

            // ── 6. 发送 ──
            Object utils = messageUtils(loader);
            if (utils == null) {
                return fail("IMessageUtils 拿不到（" + CLS_MESSAGE_UTILS + "）");
            }
            Method sendMethod = null;
            for (Method m : utils.getClass().getMethods()) {
                if ("sendMessage".equals(m.getName()) && m.getParameterTypes().length == 3) {
                    sendMethod = m;
                    break;
                }
            }
            if (sendMethod == null) {
                return fail("sendMessage 找不到（没有三参重载）");
            }

            Class<?> listenerClass = SparkReflect.findClass(CLS_REQUEST_LISTENER, loader);
            if (listenerClass == null) {
                return fail("IRequestListener 找不到（" + CLS_REQUEST_LISTENER + "）");
            }

            SendCallback callback = new SendCallback();
            Object proxy = Proxy.newProxyInstance(
                    listenerClass.getClassLoader(),
                    new Class<?>[]{listenerClass},
                    callback);

            HookLog.i(TAG, "已调 sendMessage，等待回调");
            dispatched = true;
            sendMethod.invoke(utils, message, new HashMap<String, String>(), proxy);

            boolean finished = callback.latch.await(
                    Math.max(3L, Math.min(timeoutSec, 120L)), TimeUnit.SECONDS);
            if (!finished) {
                // 已派出但无回调：消息可能已发出，记 UNKNOWN 不自动重发
                HookLog.w(TAG, "发送无回调（UNKNOWN，不自动重发）: 超时 " + timeoutSec + " 秒");
                return Result.unknown("发送超时（" + timeoutSec + " 秒无回调，结果未知）");
            }
            if (callback.error != null) {
                return fail(callback.error);
            }
            HookLog.i(TAG, "发送回调 onSuccess 会话=" + conversationId);
            return Result.success();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (dispatched) {
                HookLog.w(TAG, "发送等待被中断（UNKNOWN，不自动重发）");
                return Result.unknown("发送被中断（结果未知）");
            }
            return fail("发送被中断");
        } catch (Throwable t) {
            if (dispatched) {
                HookLog.w(TAG, "发送派出后异常（UNKNOWN，不自动重发）: " + t);
                return Result.unknown("发送派出后异常（结果未知）: " + t);
            }
            return fail("发送异常: " + t);
        }
    }

    /** 失败一律写日志再返回：发送链路的每一步失败原因都必须在日志页看得见。 */
    private static Result fail(String reason) {
        HookLog.w(TAG, "发送失败: " + reason);
        return Result.failure(reason);
    }

    /** 按 conversationId 从会话列表里找。
     *
     * 注意不能只找「有火花的会话」：待重燃的会话可能已经不在活跃列表里，
     * 但用户就是想给它发一条把它救回来。
     */
    @SuppressWarnings("unchecked")
    private static Object findConversation(ClassLoader loader, String conversationId) {
        Object sdk = SparkReflect.singleton("com.bytedance.ies.im.core.sdk.SDKManager", loader);
        if (sdk == null) {
            HookLog.w(TAG, "找会话失败：SDKManager 单例拿不到");
            return null;
        }
        Object client = SparkReflect.call(sdk, "getImSdkClient");
        Object service = SparkReflect.call(client, "getIIMSdkModelService");
        Object model = SparkReflect.call(service, "getConversationListModel");
        if (model == null) {
            HookLog.w(TAG, "找会话失败：会话列表模型拿不到（client/service/model 有一层是 null）");
            return null;
        }
        Object raw = SparkReflect.call(model, "getAllConversationSync");
        if (!(raw instanceof List)) {
            HookLog.w(TAG, "找会话失败：getAllConversationSync 返回的不是 List");
            return null;
        }
        for (Object conv : (List<Object>) raw) {
            if (conv == null) {
                continue;
            }
            Object id = SparkReflect.call(conv, "getConversationId");
            if (id != null && conversationId.equals(id.toString())) {
                return conv;
            }
        }
        HookLog.w(TAG, "找会话失败：列表里共 " + ((List<?>) raw).size()
                + " 个会话，没有 " + conversationId);
        return null;
    }

    private static Object createMessageBuilder(ClassLoader loader) {
        Object sdk = SparkReflect.singleton("com.bytedance.ies.im.core.sdk.SDKManager", loader);
        Object client = SparkReflect.call(sdk, "getImSdkClient");
        Object beanService = SparkReflect.call(client, "getBeanCreateService");
        if (beanService == null) {
            return null;
        }
        return SparkReflect.call(beanService, "createMessageBuilder");
    }

    private static Object messageUtils(ClassLoader loader) {
        Class<?> c = SparkReflect.findClass(CLS_MESSAGE_UTILS, loader);
        if (c == null) {
            return null;
        }
        // 优先 INSTANCE（Kotlin object），退回静态方法形态
        try {
            java.lang.reflect.Field inst = c.getDeclaredField("INSTANCE");
            inst.setAccessible(true);
            return inst.get(null);
        } catch (Throwable ignored) {
        }
        try {
            return c.getDeclaredConstructor().newInstance();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void setField(Object target, String name, Object value) {
        try {
            Class<?> cursor = target.getClass();
            while (cursor != null) {
                try {
                    java.lang.reflect.Field f = cursor.getDeclaredField(name);
                    f.setAccessible(true);
                    f.set(target, value);
                    return;
                } catch (NoSuchFieldException ignored) {
                    cursor = cursor.getSuperclass();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * IRequestListener 的动态代理。
     *
     * 接口里可能有多个方法（onSuccess / onFailure / 进度回调等），
     * 我们只关心两个终态。其余方法必须返回 null 并且**不** countDown，
     * 否则会在第一个进度回调时就把 latch 放行，误判为发送完成。
     */
    private static final class SendCallback implements java.lang.reflect.InvocationHandler {

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean done = new AtomicBoolean(false);
        volatile String error;

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method == null ? "" : method.getName();
            if ("onSuccess".equals(name)) {
                if (done.compareAndSet(false, true)) {
                    latch.countDown();
                }
                return null;
            }
            if ("onFailure".equals(name) || "onError".equals(name)) {
                if (done.compareAndSet(false, true)) {
                    String detail = "";
                    if (args != null && args.length > 0 && args[0] != null) {
                        detail = String.valueOf(args[0]);
                    }
                    error = "IM 返回失败" + (detail.isEmpty() ? "" : ": " + detail);
                    latch.countDown();
                }
                return null;
            }
            // 其它回调（进度等）不参与完成判定
            return null;
        }
    }
}
