package io.github.andyrub18;

import java.util.concurrent.atomic.AtomicInteger;

/** A typical Java domain object: private fields, public getters. */
public class JavaCustomer {
    /** How often getPassword() ran, so a test can check that an excluded property's getter is never called. */
    public static final AtomicInteger PASSWORD_READS = new AtomicInteger();

    private final String name;
    private final String password;

    public JavaCustomer(String name, String password) {
        this.name = name;
        this.password = password;
    }

    public String getName() {
        return name;
    }

    public String getPassword() {
        PASSWORD_READS.incrementAndGet();
        return password;
    }
}
