/**
 * Event module: creates and queries events.
 *
 * <p>Owns the event data and its rules. It does not know how tickets are stored: it
 * declares the interfaces it needs to create the tickets of an event and to count the
 * available ones, and the {@code reservation} module implements them.
 *
 * <p>See {@link com.development.ticket_sales} for the dependency and layer rules.
 */
package com.development.ticket_sales.event;
