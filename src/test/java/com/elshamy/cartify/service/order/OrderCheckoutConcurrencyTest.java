package com.elshamy.cartify.service.order;

import com.elshamy.cartify.dtos.OrderDTO;
import com.elshamy.cartify.exception.InsufficientStockException;
import com.elshamy.cartify.model.Address;
import com.elshamy.cartify.model.Cart;
import com.elshamy.cartify.model.CartItem;
import com.elshamy.cartify.model.Product;
import com.elshamy.cartify.model.User;
import com.elshamy.cartify.model.UserRole;
import com.elshamy.cartify.repository.AddressRepository;
import com.elshamy.cartify.repository.CartRepository;
import com.elshamy.cartify.repository.ProductRepository;
import com.elshamy.cartify.repository.UserRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves that concurrent checkouts cannot oversell stock.
 *
 * <p>Eight independent buyers, each with their own cart holding the last single
 * unit of the same product, call {@link IOrderService#checkout} at the same
 * moment. They are released together with a {@link CountDownLatch} (no sleeps),
 * so the calls really overlap. Exactly one must win, the other seven must fail
 * through {@link InsufficientStockException}, and the product's inventory must
 * end at zero, never negative.</p>
 *
 * <p>This runs against the real PostgreSQL instance configured for the test
 * context, so it exercises the actual {@code SELECT ... FOR UPDATE} row lock in
 * {@code OrderServiceImpl} rather than a mock.</p>
 */
@SpringBootTest
class OrderCheckoutConcurrencyTest {

    private static final int BUYERS = 8;
    private static final long AWAIT_SECONDS = 60;

    @Autowired
    private IOrderService orderService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private AddressRepository addressRepository;

    @Autowired
    private CartRepository cartRepository;

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @PersistenceContext
    private EntityManager entityManager;

    private final List<Long> buyerIds = new ArrayList<>();
    private Long productId;

    @Test
    @Timeout(180)
    @DisplayName("8 concurrent buyers race for the last unit: one order wins, stock ends at 0")
    void onlyOneBuyerCanCheckOutTheLastUnit() throws Exception {
        Product product = saveLastUnitProduct();
        productId = product.getId();

        for (int i = 0; i < BUYERS; i++) {
            User buyer = saveBuyer(i);
            buyerIds.add(buyer.getId());
            saveAddress(buyer, i);
            saveCartWithOneUnit(buyer, product);
        }

        CountDownLatch allReady = new CountDownLatch(BUYERS);
        CountDownLatch startSignal = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(BUYERS);
        List<Future<CheckoutAttempt>> futures = new ArrayList<>(BUYERS);

        try {
            for (int i = 0; i < BUYERS; i++) {
                Long userId = buyerIds.get(i);
                Long addressId = addressRepository.findByUserId(userId).get(0).getId();

                futures.add(pool.submit(() -> {
                    allReady.countDown();
                    startSignal.await();
                    try {
                        OrderDTO.OrderResponse order = orderService.checkout(
                                userId, new OrderDTO.CheckoutRequest(addressId));
                        return new CheckoutAttempt(userId, order, null);
                    } catch (Throwable failure) {
                        return new CheckoutAttempt(userId, null, failure);
                    }
                }));
            }

            boolean everyThreadArrived = allReady.await(AWAIT_SECONDS, TimeUnit.SECONDS);
            startSignal.countDown();
            assertThat(everyThreadArrived)
                    .as("all %d buyer threads reached the barrier before the race started", BUYERS)
                    .isTrue();
        } finally {
            pool.shutdown();
        }

        assertThat(pool.awaitTermination(AWAIT_SECONDS, TimeUnit.SECONDS))
                .as("all buyer threads finished within %d seconds", AWAIT_SECONDS)
                .isTrue();

        List<CheckoutAttempt> attempts = new ArrayList<>(BUYERS);
        for (Future<CheckoutAttempt> future : futures) {
            attempts.add(future.get(AWAIT_SECONDS, TimeUnit.SECONDS));
        }

        List<CheckoutAttempt> winners = attempts.stream().filter(attempt -> attempt.order() != null).toList();
        List<CheckoutAttempt> rejected = attempts.stream().filter(attempt -> attempt.failure() != null).toList();
        List<CheckoutAttempt> failedDifferently = rejected.stream()
                .filter(attempt -> !(attempt.failure() instanceof InsufficientStockException))
                .toList();

        assertThat(failedDifferently)
                .as("a losing buyer may only be rejected through the insufficient-stock path, but these failed otherwise: %s",
                        failedDifferently.stream().map(attempt -> String.valueOf(attempt.failure())).toList())
                .isEmpty();

        assertThat(winners)
                .as("exactly one buyer must win the last unit, but %d succeeded", winners.size())
                .hasSize(1);

        assertThat(rejected)
                .as("every other buyer must be rejected, but only %d were", rejected.size())
                .hasSize(BUYERS - 1);

        assertThat(rejected)
                .as("every rejected buyer must fail with InsufficientStockException")
                .allSatisfy(attempt -> assertThat(attempt.failure())
                        .isInstanceOf(InsufficientStockException.class));

        Product afterRace = productRepository.findById(productId).orElseThrow();
        assertThat(afterRace.getInventory())
                .as("inventory left after the race (must be 0, never negative)")
                .isZero();
        assertThat(afterRace.getQuantity())
                .as("units sold from the last single unit")
                .isEqualTo(1);

        Long persistedOrderLines = entityManager.createQuery(
                        "SELECT COUNT(oi) FROM OrderItem oi WHERE oi.product.id = :productId", Long.class)
                .setParameter("productId", productId)
                .getSingleResult();
        assertThat(persistedOrderLines)
                .as("order lines persisted for this product")
                .isEqualTo(1L);

        Long ordersForWinner = entityManager.createQuery(
                        "SELECT COUNT(o) FROM Order o WHERE o.user.id = :userId", Long.class)
                .setParameter("userId", winners.get(0).userId())
                .getSingleResult();
        assertThat(ordersForWinner)
                .as("orders persisted for the winning buyer")
                .isEqualTo(1L);
    }

    // =========================================================================
    // Test data
    // =========================================================================

    private Product saveLastUnitProduct() {
        Product product = Product.builder()
                .name("Concurrency Race Product " + UUID.randomUUID())
                .description("Last unit in stock, contended by " + BUYERS + " buyers")
                .price(new BigDecimal("149.00"))
                .quantity(0)
                .inventory(1)
                .brand("Cartify Test")
                .build();
        return productRepository.saveAndFlush(product);
    }

    private User saveBuyer(int index) {
        User buyer = new User();
        buyer.setFirstName("Race");
        buyer.setLastName("Buyer" + index);
        buyer.setEmail("race-buyer-" + UUID.randomUUID() + "@cartify.test");
        buyer.setPassword("{noop}not-used-by-this-test");
        buyer.setRole(UserRole.USER);
        return userRepository.saveAndFlush(buyer);
    }

    private void saveAddress(User buyer, int index) {
        Address address = new Address();
        address.setStreet("1 Race Condition Street");
        address.setCity("Cairo");
        address.setState("Cairo");
        address.setPostalCode("11511");
        address.setCountry("Egypt");
        address.setPhoneNumber("010000000" + index);
        address.setDefault(true);
        address.setUser(buyer);
        addressRepository.saveAndFlush(address);
    }

    private void saveCartWithOneUnit(User buyer, Product product) {
        Cart cart = new Cart();
        cart.assignTo(buyer);

        CartItem item = new CartItem();
        item.setProduct(product);
        item.setUnitPrice(product.getPrice());
        item.setQuantity(1);
        cart.addItem(item);

        Cart saved = cartRepository.saveAndFlush(cart);
        assertThat(saved.getItems())
                .as("cart prepared for buyer %s", buyer.getId())
                .hasSize(1);
    }

    @AfterEach
    void deleteTestData() {
        try {
            if (!buyerIds.isEmpty()) {
                String placeholders = String.join(",", Collections.nCopies(buyerIds.size(), "?"));
                Object[] ids = buyerIds.toArray();

                jdbcTemplate.update("DELETE FROM order_items WHERE order_id IN "
                        + "(SELECT id FROM orders WHERE user_id IN (" + placeholders + "))", ids);
                jdbcTemplate.update("DELETE FROM orders WHERE user_id IN (" + placeholders + ")", ids);
                jdbcTemplate.update("DELETE FROM cart_items WHERE cart_id IN "
                        + "(SELECT id FROM carts WHERE user_id IN (" + placeholders + "))", ids);
                jdbcTemplate.update("DELETE FROM carts WHERE user_id IN (" + placeholders + ")", ids);
                jdbcTemplate.update("DELETE FROM addresses WHERE user_id IN (" + placeholders + ")", ids);
                jdbcTemplate.update("DELETE FROM user_wishlist WHERE user_id IN (" + placeholders + ")", ids);
                jdbcTemplate.update("DELETE FROM users WHERE id IN (" + placeholders + ")", ids);
            }

            if (productId != null) {
                jdbcTemplate.update("DELETE FROM image WHERE product_id = ?", productId);
                jdbcTemplate.update("DELETE FROM product WHERE id = ?", productId);
            }
        } finally {
            buyerIds.clear();
            productId = null;
        }
    }

    private record CheckoutAttempt(Long userId, OrderDTO.OrderResponse order, Throwable failure) {
    }
}
