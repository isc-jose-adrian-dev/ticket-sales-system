/**
 * Payment module: stores and publishes the outbox messages, processes payments
 * asynchronously and sends the purchase notification.
 *
 * <p>Implements the interface declared by the {@code reservation} module to save the
 * outbox message of a payment request.
 *
 * <p>Its consumer charges the (simulated) payment provider. When the provider
 * responds, it asks the {@code reservation} application layer to record the result,
 * because {@code reservation} owns the state of reservations and tickets. After a
 * successful payment, it logs the purchase notification.
 *
 * <p>See {@link com.development.ticket_sales} for the dependency and layer rules.
 */
package com.development.ticket_sales.payment;
