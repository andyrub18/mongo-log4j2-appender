package io.github.andyrub18;

/** Package-private, as Java classes often are: its public getter can't be invoked without setAccessible. */
class HiddenBean {
    private final String code;

    HiddenBean(String code) {
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
