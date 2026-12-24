package com.development.ticket_sales;

import static org.junit.jupiter.api.Assertions.assertEquals;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
class TicketSalesApplicationTests {

	@Test
	void contextLoads() {
	}

	@Test
	void testFailedToValidate() {
		// This test is intentionally designed to fail validation
		// Add your validation logic here and assert the expected failure
		assertEquals(false, true, "Validation failed as expected");
	}

}
