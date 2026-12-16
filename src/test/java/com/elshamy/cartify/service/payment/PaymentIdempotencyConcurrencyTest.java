package com.elshamy.cartify.service.payment;

import com.elshamy.cartify.dtos.PaymentDTO;
import com.elshamy.cartify.model.Order;
import com.elshamy.cartify.model.OrderStatus;
import com.elshamy.cartify.model.Payment;
import com.elshamy.cartify.model.PaymentMethod;
import com.elshamy.cartify.model.PaymentStatus;
import com.elshamy.cartify.model.ShippingAddress;
import com.elshamy.cartify.model.User;
import com.elshamy.cartify.model.UserRole;
import com.elshamy.cartify.repository.OrderRepository;
import com.elshamy.cartify.repository.PaymentRepository;
import com.elshamy.cartify.repository.UserRepository;
import com.elshamy.cartify.service.payment.strategy.PaymentStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves that two requests carrying the same idempotency key cannot produce a
 * second payment or a 500.
 *
 * <p>Both callers are released together with a {@link CountDownLatch} (no sleeps),
 * and the payment strategy they share parks each of them until both have passed
 * the {@code findByIdempotencyKey} lookup, so both really do try to insert. The
 * database's unique index on {@code payments.idempotency_key} decides the race;
 * the loser must recover and answer with the payment the winner created.</p>
 *
 * <p>This runs against the real PostgreSQL instance configured for the test
 * context, so the unique constraint and its concurrency behaviour are the ones
 * the application meets in production, not mocks.</p>
 */
@SpringBootTest
class PaymentIdempotencyConcurrencyTest {

    private static final int CALLERS = 2;
    private static final long AWAIT_SECONDS = 60;

    @Autowired
    private IPaymentService paymentService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private GatedCardPaymentStrategy gatedStrategy;

    private Long userId;

    @Test
    @Timeout(180)
    @DisplayName("Two concurrent requests with the same idempotency key create one payment and both succeed")
    void duplicateIdempotencyKeyUnderConcurrencyReturnsTheWinningPayment() throws Exception {
        User buyer = saveBuyer();
        userId = buyer.getId();
        Order order = savePendingOrder(buyer);
        String idempotencyKey = "idem-race-" + UUID.randomUUID();

        gatedStrategy.reset();
        CountDownLatch allReady = new CountDownLatch(CALLERS);
        CountDownLatch startSignal = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(CALLERS);
        List<Future<PaymentAttempt>> futures = new ArrayList<>(CALLERS);

        try {
            for (int i = 0; i < CALLERS; i++) {
                futures.add(pool.submit(() -> {
                    allReady.countDown();
                    startSignal.await();
                    try {
                        PaymentDTO.PaymentResponse response = paymentService.initiatePayment(
                                userId,
                                new PaymentDTO.InitiatePaymentRequest(
                                        order.getId(), PaymentMethod.CARD, idempotencyKey));
                        return new PaymentAttempt(response, null);
                    } catch (Throwable failure) {
                        return new PaymentAttempt(null, failure);
                    }
                }));
            }

            boolean everyCallerArrived = allReady.await(AWAIT_SECONDS, TimeUnit.SECONDS);
            startSignal.countDown();
            assertThat(everyCallerArrived)
                    .as("both callers reached the start line before the race began")
                    .isTrue();

            boolean bothPassedTheLookup = gatedStrategy.awaitBothCallersInside(AWAIT_SECONDS);
            gatedStrategy.openGate();
            assertThat(bothPassedTheLookup)
                    .as("both callers passed the idempotency lookup before either one inserted")
                    .isTrue();
        } finally {
            gatedStrategy.openGate();
            pool.shutdown();
        }

        assertThat(pool.awaitTermination(AWAIT_SECONDS, TimeUnit.SECONDS))
                .as("both callers finished within %d seconds", AWAIT_SECONDS)
                .isTrue();

        List<PaymentAttempt> attempts = new ArrayList<>(CALLERS);
        for (Future<PaymentAttempt> future : futures) {
            attempts.add(future.get(AWAIT_SECONDS, TimeUnit.SECONDS));
        }

        List<PaymentAttempt> failed = attempts.stream().filter(attempt -> attempt.failure() != null).toList();
        assertThat(failed)
                .as("no caller may fail - the losing insert must be answered, not surfaced as a 500, but these threw: %s",
                        failed.stream().map(attempt -> String.valueOf(attempt.failure())).toList())
                .isEmpty();

        assertThat(attempts)
                .as("both callers must receive a payment")
                .allSatisfy(attempt -> assertThat(attempt.response()).isNotNull());

        PaymentDTO.PaymentResponse first = attempts.get(0).response();
        PaymentDTO.PaymentResponse second = attempts.get(1).response();

        assertThat(second.id())
                .as("both callers must be answered with the same payment row")
                .isEqualTo(first.id());
        assertThat(second.transactionReference())
                .as("both callers must see the same transaction reference")
                .isEqualTo(first.transactionReference());
        assertThat(second.amount())
                .as("both callers must see the same amount")
                .isEqualByComparingTo(first.amount());
        assertThat(first.status())
                .as("the winning payment is still awaiting its webhook")
                .isEqualTo(PaymentStatus.PENDING);
        assertThat(first.orderId())
                .as("the winning payment belongs to the requested order")
                .isEqualTo(order.getId());

        Integer persistedPayments = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE idempotency_key = ?",
                Integer.class,
                idempotencyKey);
        assertThat(persistedPayments)
                .as("payment rows persisted for the duplicated idempotency key")
                .isEqualTo(1);

        Payment winner = paymentRepository.findByIdempotencyKey(idempotencyKey).orElseThrow();
        assertThat(winner.getId())
                .as("the persisted row is the one both callers were answered with")
                .isEqualTo(first.id());
        assertThat(winner.getTransactionReference())
                .as("the persisted transaction reference is the one both callers saw")
                .isEqualTo(first.transactionReference());
    }

    // =========================================================================
    // Test data
    // =========================================================================

    private User saveBuyer() {
        User buyer = new User();
        buyer.setFirstName("Idempotency");
        buyer.setLastName("Caller");
        buyer.setEmail("idem-race-" + UUID.randomUUID() + "@cartify.test");
        buyer.setPassword("{noop}not-used-by-this-test");
        buyer.setRole(UserRole.USER);
        return userRepository.saveAndFlush(buyer);
    }

    private Order savePendingOrder(User buyer) {
        Order order = new Order();
        order.setUser(buyer);
        order.setStatus(OrderStatus.PENDING);
        order.setTotalAmount(new BigDecimal("149.00"));
        order.setShippingAddress(new ShippingAddress(
                "1 Race Condition Street",
                "Cairo",
                "Cairo",
                "11511",
                "Egypt",
                "01000000000"
        ));
        return orderRepository.saveAndFlush(order);
    }

    @AfterEach
    void deleteTestData() {
        try {
            if (userId != null) {
                jdbcTemplate.update(
                        "DELETE FROM payments WHERE order_id IN (SELECT id FROM orders WHERE user_id = ?)",
                        userId);
                jdbcTemplate.update("DELETE FROM orders WHERE user_id = ?", userId);
                jdbcTemplate.update("DELETE FROM users WHERE id = ?", userId);
            }
        } finally {
            userId = null;
        }
    }

    private record PaymentAttempt(PaymentDTO.PaymentResponse response, Throwable failure) {
    }

    // =========================================================================
    // Gate: keeps both callers inside the transaction until each has passed the
    // idempotency lookup, so the insert race is guaranteed rather than timing-lucky.
    // =========================================================================

    @TestConfiguration
    static class GatedPaymentStrategyConfig {

        @Bean
        @org.springframework.core.annotation.Order(Ordered.HIGHEST_PRECEDENCE)
        GatedCardPaymentStrategy gatedCardPaymentStrategy() {
            return new GatedCardPaymentStrategy();
        }
    }

    static class GatedCardPaymentStrategy implements PaymentStrategy {

        private volatile CountDownLatch bothCallersInside = new CountDownLatch(CALLERS);
        private volatile CountDownLatch gate = new CountDownLatch(1);

        void reset() {
            bothCallersInside = new CountDownLatch(CALLERS);
            gate = new CountDownLatch(1);
        }

        boolean awaitBothCallersInside(long seconds) throws InterruptedException {
            return bothCallersInside.await(seconds, TimeUnit.SECONDS);
        }

        void openGate() {
            gate.countDown();
        }

        @Override
        public boolean supports(PaymentMethod method) {
            return method == PaymentMethod.CARD;
        }

        @Override
        public void process(Payment payment) {
            payment.setStatus(PaymentStatus.PENDING);
            payment.setPaymentUrl("https://checkout.cartify-pay.local/pay/" + payment.getTransactionReference());

            bothCallersInside.countDown();
            try {
                if (!gate.await(AWAIT_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("the other caller never reached the insert");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while waiting to insert the payment", interrupted);
            }
        }
    }
}
