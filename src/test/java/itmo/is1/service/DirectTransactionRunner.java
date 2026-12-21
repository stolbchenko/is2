package itmo.is1.service;

import java.util.function.Supplier;

/** Без JTA: в юнит-тестах сервисов операция просто выполняется. */
class DirectTransactionRunner extends TransactionRunner {

    int calls;
    int readCommittedCalls;

    @Override
    public <T> T serializable(Supplier<T> work) {
        calls++;
        return work.get();
    }

    @Override
    public <T> T readCommitted(Supplier<T> work) {
        readCommittedCalls++;
        return work.get();
    }
}
