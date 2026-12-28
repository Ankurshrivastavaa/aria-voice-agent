package com.aura.aria;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The mock Aura Skincare order book, plus the three tools Aria can call.
 *
 * The important design point (Feature 4 of the brief): the business rules
 * live HERE, in code, not in a prompt. {@link #cancelOrder} itself refuses
 * any order that is not in Processing, and {@link #getOrderDetails} itself
 * refuses to reveal anything until the order ID and the last 4 phone digits
 * both match. No tone, custom instruction or clever phrasing can talk the
 * agent around these checks, because the agent never touches the data
 * except through these methods.
 */
final class OrderStore {

    enum Status {
        PROCESSING("Processing"),
        SHIPPED("Shipped"),
        OUT_FOR_DELIVERY("Out for Delivery"),
        DELIVERED("Delivered"),
        CANCELLED("Cancelled");

        final String label;

        Status(String label) {
            this.label = label;
        }
    }

    static final class Order {
        final String id;
        final String customer;
        final String phoneLast4;
        final String item;
        final int valueRupees;
        final String payment;          // "Prepaid" or "COD"
        Status status;
        final String notes;            // carrier / tracking / delivery note
        final int deliveredDaysAgo;    // -1 when not delivered yet

        Order(String id, String customer, String phoneLast4, String item, int valueRupees,
              String payment, Status status, String notes, int deliveredDaysAgo) {
            this.id = id;
            this.customer = customer;
            this.phoneLast4 = phoneLast4;
            this.item = item;
            this.valueRupees = valueRupees;
            this.payment = payment;
            this.status = status;
            this.notes = notes;
            this.deliveredDaysAgo = deliveredDaysAgo;
        }

        String toJson() {
            return "{"
                    + "\"order_id\":" + Json.quote(id)
                    + ",\"customer\":" + Json.quote(customer)
                    + ",\"phone_last4\":" + Json.quote(phoneLast4)
                    + ",\"item\":" + Json.quote(item)
                    + ",\"value_rupees\":" + valueRupees
                    + ",\"payment\":" + Json.quote(payment)
                    + ",\"status\":" + Json.quote(status.label)
                    + ",\"notes\":" + Json.quote(notes)
                    + ",\"delivered_days_ago\":" + deliveredDaysAgo
                    + "}";
        }
    }

    /** Result of the get_order_details tool. */
    enum Lookup {
        OK, ORDER_NOT_FOUND, PHONE_MISMATCH
    }

    record LookupResult(Lookup result, Order order) {
    }

    /** Result of the cancel_order tool. */
    enum Cancel {
        CANCELLED, NOT_PROCESSING, ORDER_NOT_FOUND, PHONE_MISMATCH, ALREADY_CANCELLED
    }

    record CancelResult(Cancel result, Order order) {
    }

    private final Map<String, Order> orders = new LinkedHashMap<>();

    OrderStore() {
        resetDemoData();
    }

    /** The exact mock data from Section 5 of the brief. */
    synchronized void resetDemoData() {
        orders.clear();
        add(new Order("ORD-101", "Priya Sharma", "4321", "Vitamin C Serum (30ml)", 699,
                "Prepaid", Status.OUT_FOR_DELIVERY,
                "BlueDart BD-982103. Expected by 6 PM today.", -1));
        add(new Order("ORD-102", "Rahul Verma", "8890", "Hydrating Sunscreen SPF 50", 499,
                "Prepaid", Status.DELIVERED,
                "Delhivery DL-441029. Delivered 14 days ago.", 14));
        add(new Order("ORD-103", "Ananya Patel", "1177", "Green Tea Face Wash + Toner", 850,
                "COD", Status.PROCESSING,
                "Ordered 3 hours ago.", -1));
        add(new Order("ORD-104", "Karan Mehta", "5602", "Night Repair Cream", 1250,
                "Prepaid", Status.DELIVERED,
                "BlueDart BD-982377. Delivered 3 days ago.", 3));
        add(new Order("ORD-105", "Sneha Iyer", "7345", "Skincare Gift Box", 2799,
                "Prepaid", Status.SHIPPED,
                "Delhivery DL-441506. Expected in 2 days.", -1));
        add(new Order("ORD-106", "Imran Khan", "2468", "Rose Toner (glass bottle)", 450,
                "COD", Status.DELIVERED,
                "BlueDart BD-982410. Delivered yesterday.", 1));
    }

    private void add(Order order) {
        orders.put(order.id, order);
    }

    synchronized List<Order> all() {
        return new ArrayList<>(orders.values());
    }

    synchronized boolean exists(String orderId) {
        return orderId != null && orders.containsKey(orderId);
    }

    /**
     * TOOL: get_order_details.
     * Verification is enforced here: a wrong phone suffix returns no order
     * data at all, so Aria physically has nothing to leak.
     */
    synchronized LookupResult getOrderDetails(String orderId, String phoneLast4) {
        Order order = orderId == null ? null : orders.get(orderId);
        if (order == null) {
            return new LookupResult(Lookup.ORDER_NOT_FOUND, null);
        }
        if (phoneLast4 == null || !order.phoneLast4.equals(phoneLast4)) {
            return new LookupResult(Lookup.PHONE_MISMATCH, null);
        }
        return new LookupResult(Lookup.OK, order);
    }

    /**
     * TOOL: cancel_order.
     * Re-verifies the caller AND re-checks the status at the moment of
     * cancellation. Even if the conversation layer were fooled into calling
     * this for a shipped order, this method refuses.
     */
    synchronized CancelResult cancelOrder(String orderId, String phoneLast4) {
        LookupResult lookup = getOrderDetails(orderId, phoneLast4);
        if (lookup.result() == Lookup.ORDER_NOT_FOUND) {
            return new CancelResult(Cancel.ORDER_NOT_FOUND, null);
        }
        if (lookup.result() == Lookup.PHONE_MISMATCH) {
            return new CancelResult(Cancel.PHONE_MISMATCH, null);
        }
        Order order = lookup.order();
        if (order.status == Status.CANCELLED) {
            return new CancelResult(Cancel.ALREADY_CANCELLED, order);
        }
        if (order.status != Status.PROCESSING) {
            return new CancelResult(Cancel.NOT_PROCESSING, order);
        }
        order.status = Status.CANCELLED;
        return new CancelResult(Cancel.CANCELLED, order);
    }
}
