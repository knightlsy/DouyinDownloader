package com.zz.douyin.hook;

import java.util.ArrayList;
import java.util.List;

/**
 * Hook 事务：多点 hook 的功能任一子项失败时，按逆序回滚已装的子项，
 * 防半装状态（入口出现但点击无效、或只装了一半拦截）。
 *
 * <p>回滚动作由调用方登记（通常是 HookHandle.unhook 的引用），本类
 * 不依赖框架类型，便于单测。回滚本身失败不中断其余回滚，逐个记录。
 */
final class HookTransaction {

    interface Undo {
        void undo() throws Throwable;
    }

    private final String feature;
    private final List<String> labels = new ArrayList<>();
    private final List<Undo> undos = new ArrayList<>();
    private boolean rolledBack;

    HookTransaction(String feature) {
        this.feature = feature == null ? "" : feature;
    }

    /** 登记一个已装子项的回滚动作。 */
    synchronized void add(String label, Undo undo) {
        if (undo == null || rolledBack) {
            return;
        }
        labels.add(label == null ? "" : label);
        undos.add(undo);
    }

    synchronized int size() {
        return undos.size();
    }

    /**
     * 逆序回滚全部已装子项。
     *
     * @return 回滚日志行（成功/失败逐条），调用方写统一日志
     */
    synchronized List<String> rollback() {
        List<String> lines = new ArrayList<>();
        if (rolledBack) {
            return lines;
        }
        rolledBack = true;
        for (int i = undos.size() - 1; i >= 0; i--) {
            String label = labels.get(i);
            try {
                undos.get(i).undo();
                lines.add("回滚 " + feature + " 子项[" + label + "] 已卸载");
            } catch (Throwable error) {
                lines.add("回滚 " + feature + " 子项[" + label + "] 卸载失败: " + error);
            }
        }
        undos.clear();
        labels.clear();
        return lines;
    }
}
