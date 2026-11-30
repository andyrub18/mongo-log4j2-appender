package io.github.andyrub18;

import java.time.Instant;
import java.util.List;

/** A Java bean with nested objects, a collection, a date, an is-getter, a null value and a getter that throws. */
public class JavaOrder {
    private final long id;
    private final JavaCustomer customer;
    private final List<String> items;
    private final Instant placedAt;
    private final boolean paid;

    public JavaOrder(long id, JavaCustomer customer, List<String> items, Instant placedAt, boolean paid) {
        this.id = id;
        this.customer = customer;
        this.items = items;
        this.placedAt = placedAt;
        this.paid = paid;
    }

    public long getId() {
        return id;
    }

    public JavaCustomer getCustomer() {
        return customer;
    }

    public List<String> getItems() {
        return items;
    }

    public Instant getPlacedAt() {
        return placedAt;
    }

    public boolean isPaid() {
        return paid;
    }

    /** Null values are left out of the stored document. */
    public String getNote() {
        return null;
    }

    /** A getter that fails is left out; the other properties are still stored. */
    public String getStatus() {
        throw new IllegalStateException("status not loaded");
    }
}
