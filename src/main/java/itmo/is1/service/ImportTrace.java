package itmo.is1.service;

import java.util.UUID;

/** Контекст одного импорта. Ключ и номер операции появляются после соответствующих коммитов. */
public final class ImportTrace {
    private final UUID requestId;
    private String key;
    private Integer operationId;

    public ImportTrace(UUID requestId) {
        this.requestId = requestId;
    }

    public static ImportTrace forKey(String key) {
        ImportTrace trace = new ImportTrace(null);
        trace.key = key;
        return trace;
    }

    void reserved(String key) {
        this.key = key;
    }

    public void committed(Integer operationId) {
        this.operationId = operationId;
    }

    public String key() {
        return key;
    }

    public String fields() {
        String fields = key == null ? "" : " | ключ=" + key;
        if (requestId != null) {
            fields += " | requestId=" + requestId;
        }
        if (operationId != null) {
            fields += " | operationId=" + operationId;
        }
        return fields;
    }
}
