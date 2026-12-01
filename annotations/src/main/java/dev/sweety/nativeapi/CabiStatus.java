package dev.sweety.nativeapi;

/**
 * Standard C-ABI status codes matching #[repr(i32)] CabiStatus in Rust.
 */
public enum CabiStatus {
    OK(0),
    NULL_PTR(-1),
    AUTH_OR_SIG_FAIL(-2),
    BUFFER_TOO_SMALL(-3),
    STATE_REVOKED_OR_REPLAY(-4),
    INTERNAL_PANIC(-5);

    private final int code;

    CabiStatus(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static CabiStatus fromCode(int code) {
        for (CabiStatus status : values()) {
            if (status.code == code) {
                return status;
            }
        }
        throw new IllegalArgumentException("Unknown CabiStatus code: " + code);
    }

    public void checkOk() {
        if (this != OK) {
            throw new IllegalStateException("C-ABI call failed with status: " + this + " (code " + code + ")");
        }
    }
}
