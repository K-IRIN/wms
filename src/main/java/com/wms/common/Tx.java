package com.wms.common;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 事务辅助：把“推送/广播”这类副作用推迟到事务提交之后执行。
 *
 * <p>调度引擎每个任务一个短事务（任务状态 + 日志），若在事务内直接推送，
 * 前端可能先收到消息、后读到旧数据；因此统一在 afterCommit 里推送。</p>
 */
public final class Tx {

    private Tx() {
    }

    /**
     * 当前线程存在事务时注册提交后回调，否则立即执行。
     */
    public static void afterCommit(Runnable action) {
        if (action == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
