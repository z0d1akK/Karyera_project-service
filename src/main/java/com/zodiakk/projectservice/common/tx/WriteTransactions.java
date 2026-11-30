package com.zodiakk.projectservice.common.tx;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

public final class WriteTransactions {

    private WriteTransactions() {
    }

    public static <T> T execute(PlatformTransactionManager transactionManager, Supplier<T> action) {
        if (transactionManager == null) {
            return action.get();
        }
        return new TransactionTemplate(transactionManager).execute(status -> action.get());
    }
}
