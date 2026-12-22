/**
 * Ticket sales system: a modular monolith for reserving and selling event tickets.
 *
 * <p>The code is organized by business module, not by technical layer. Each module is
 * a sub-package of this one and groups everything that changes together:
 *
 * <ul>
 *   <li><b>event</b>: creates and queries events. Uses no other module.</li>
 *   <li><b>reservation</b>: creates and queries reservations, requests their payment,
 *       and owns the state of reservations and tickets, including expiration.
 *       Uses <i>event</i>.</li>
 *   <li><b>payment</b>: stores and publishes the outbox messages, processes payments
 *       asynchronously and sends the purchase notification. Uses <i>reservation</i>.</li>
 *   <li><b>shared</b>: cross-cutting concerns with no business logic (errors, security,
 *       common configuration). Uses no other module.</li>
 * </ul>
 *
 * <h2>Dependency rule</h2>
 *
 * <pre>{@code payment --> reservation --> event}</pre>
 *
 * <p>Any module may use {@code shared}; {@code shared} uses none. Cycles are not allowed.
 *
 * <h2>Interface rule</h2>
 *
 * <p>When a module needs something from a module that depends on it, it declares an
 * interface in its own application layer and the other module implements it. For
 * example, {@code event} declares what it needs to create and count tickets, and
 * {@code reservation} implements it. This keeps every dependency pointing the same way.
 *
 * <h2>Internal organization</h2>
 *
 * <p>Each module has three layers: {@code domain}, {@code application} and
 * {@code infrastructure}. Dependencies point toward the domain
 * ({@code infrastructure --> application --> domain}). Other modules may use a module
 * only through its {@code application} layer, never its entities or repositories.
 */
package com.development.ticket_sales;
