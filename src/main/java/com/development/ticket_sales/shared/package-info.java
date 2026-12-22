/**
 * Shared module: cross-cutting concerns with no business logic (errors, security,
 * common configuration).
 *
 * <p>Code belongs here only if two or more modules need it, and it names no business
 * concept. If it mentions an event, a reservation or a payment, it belongs in that
 * module.
 *
 * <p>See {@link com.development.ticket_sales} for the dependency and layer rules.
 */
package com.development.ticket_sales.shared;
