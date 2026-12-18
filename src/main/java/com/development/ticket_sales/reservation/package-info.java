/**
 * Reservation module: creates and queries reservations, requests their payment,
 * and owns the state of reservations and tickets, including expiration.
 *
 * <p>Implements the interfaces declared by the {@code event} module to create the
 * tickets of an event and count the available ones.
 *
 * <p>It does not know how payment messages are stored: it declares the interface it
 * needs to save the outbox message of a payment request, and the {@code payment}
 * module implements it.
 *
 * <p>See {@link com.development.ticket_sales} for the dependency and layer rules.
 */
package com.development.ticket_sales.reservation;
