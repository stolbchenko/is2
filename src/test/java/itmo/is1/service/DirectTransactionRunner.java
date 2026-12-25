package itmo.is1.service;

import java.util.function.IntFunction;
import java.util.function.Supplier;

class DirectTransactionRunner extends TransactionRunner {

    int calls;
    int readCommittedCalls;

    @Override
    public <T> T serializable(Supplier<T> work) {
        calls++;
        return work.get();
    }

    @Override
    public <T> T serializableImport(ImportTrace trace, IntFunction<T> work) {
        return serializable(() -> work.apply(1));
    }

    @Override
    public <T> T readCommitted(Supplier<T> work) {
        readCommittedCalls++;
        return work.get();
    }
}
